import CoreGraphics
import CoreImage
import CoreMedia
import CoreVideo
import Darwin
import Foundation
import VideoToolbox

private struct BroadcastVideoError: LocalizedError {
    let text: String
    init(_ text: String) { self.text = text }
    var errorDescription: String? { text }
}

/// The only full-size output owned by the extension. Never retain ReplayKit's input.
final class BroadcastCanvas {
    static let width = 800
    static let height = 400
    let buffer: CVPixelBuffer
    private let bounds = CGRect(x: 0, y: 0, width: width, height: height)
    private let space = CGColorSpace(name: CGColorSpace.sRGB)!
    private let context = CIContext(options: [.cacheIntermediates: false])

    init() throws {
        let attributes: [CFString: Any] = [
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
            kCVPixelBufferMetalCompatibilityKey: true
        ]
        var output: CVPixelBuffer?
        let status = CVPixelBufferCreate(nil, Self.width, Self.height, kCVPixelFormatType_32BGRA,
                                         attributes as CFDictionary, &output)
        guard status == kCVReturnSuccess, let output else {
            throw BroadcastVideoError("无法分配 800×400 画布（\(status)）")
        }
        buffer = output
    }

    func render(_ source: CVPixelBuffer, orientation: Int32) {
        let image = CIImage(cvPixelBuffer: source).oriented(forExifOrientation: orientation)
        let extent = image.extent
        let scale = min(bounds.width / extent.width, bounds.height / extent.height)
        let normalized = image.transformed(by: CGAffineTransform(translationX: -extent.minX, y: -extent.minY))
        let scaled = normalized.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        let centered = scaled.transformed(by: CGAffineTransform(
            translationX: bounds.midX - scaled.extent.midX, y: bounds.midY - scaled.extent.midY))
        let background = CIImage(color: .black).cropped(to: bounds)
        context.render(centered.composited(over: background), to: buffer, bounds: bounds, colorSpace: space)
    }

    /// Read a 40×20 luminance grid. No screen pixels are persisted or logged.
    func luminance() throws -> [UInt8] {
        guard CVPixelBufferLockBaseAddress(buffer, .readOnly) == kCVReturnSuccess else {
            throw BroadcastVideoError("无法读取缩放后的画布")
        }
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(buffer)?.assumingMemoryBound(to: UInt8.self) else {
            throw BroadcastVideoError("缩放后的画布缺少像素")
        }
        let rowBytes = CVPixelBufferGetBytesPerRow(buffer)
        var values = [UInt8]()
        values.reserveCapacity(800)
        for y in stride(from: 10, to: Self.height, by: 20) {
            for x in stride(from: 10, to: Self.width, by: 20) {
                let p = base + y * rowBytes + x * 4
                values.append(UInt8((19 * Int(p[0]) + 183 * Int(p[1]) + 54 * Int(p[2])) >> 8))
            }
        }
        return values
    }
}

struct BroadcastVideoMetrics {
    var frames = 0
    var keyframes = 0
    var changedFrames = 0
    var nearBlackFrames = 0
    var nearBlack = false
    var lastPresentationTime = CMTime.invalid
    var restartPictures = 0
    var message: String {
        guard frames > 0 else { return "尚无已编码画面" }
        let signal = nearBlack ? "当前抽样近黑" : "当前有可见画面"
        return "800×400 · \(frames) 帧 · \(changedFrames) 次画面变化 · \(signal)"
    }
}

private final class EncoderOutputSlot {
    private let lock = NSLock()
    private var result: Result<H264EncodedFrame, Error>?
    func store(_ output: Result<H264EncodedFrame, Error>) {
        lock.lock(); defer { lock.unlock() }
        result = output
    }
    func take() -> Result<H264EncodedFrame, Error>? {
        lock.lock(); defer { lock.unlock() }
        let value = result
        result = nil
        return value
    }
}

final class BroadcastVideoPipeline {
    private let target: String?
    private let report: (String) -> Void
    private let failed: (Error) -> Void
    private let connection: EryaConnection?
    private let slot = DispatchSemaphore(value: 1)
    private let worker = DispatchQueue(label: "ScreenCast500RR.video", qos: .userInitiated)
    private let lock = NSLock()
    private var epoch = 0
    private var paused = false
    private var ended = false
    private var failure: String?
    private var initialWiFi: String?

    // Access to frame state is serialized by slot, from rendering through final socket write.
    private var canvas: BroadcastCanvas?
    private var encoder: H264Encoder?
    private let output = EncoderOutputSlot()
    private var fps = 30
    private var previousSubmission = CMTime.invalid
    private var previousEpoch: Int?
    private var previousShape: [Int] = []
    private var needsIDR = true
    private var previousLuminance: [UInt8] = []
    private var counters = BroadcastVideoMetrics()
    private var lastReport: TimeInterval?
    private var began: TimeInterval = 0
    private var healthTimer: DispatchSourceTimer?
    var metrics: BroadcastVideoMetrics { worker.sync { counters } }
    #if os(macOS)
    // The desktop smoke test decodes the same access units that passed offline packet validation.
    var inspectEncodedFrame: ((H264EncodedFrame) -> Void)?
    #endif

    init(target: String?, report: @escaping (String) -> Void, failed: @escaping (Error) -> Void) {
        self.target = target
        self.report = report
        self.failed = failed
        self.connection = target == nil ? nil : EryaConnection(log: { entry in
            switch entry {
            case "Erya control connected": report("控制端口 TCP 11113 已连接")
            case "Erya video connected": report("视频端口 TCP 11111 已连接，等待仪表 OK")
            default: break
            }
        })
    }

    private func activeEpoch() -> Int? {
        lock.lock(); defer { lock.unlock() }
        return ended || paused || failure != nil ? nil : epoch
    }

    func offer(_ source: CVPixelBuffer, orientation: Int32, presentationTime: CMTime) {
        guard slot.wait(timeout: .now()) == .success else { return }
        guard let epoch = activeEpoch() else { slot.signal(); return }
        let exif: Int32 = (1...8).contains(orientation) ? orientation : 1
        let shape = [CVPixelBufferGetWidth(source), CVPixelBufferGetHeight(source), Int(exif)]
        let restart = previousEpoch != epoch || shape != previousShape
        if !restart, presentationTime.isNumeric, previousSubmission.isNumeric {
            let delta = CMTimeSubtract(presentationTime, previousSubmission).seconds
            if delta >= 0 && delta < 0.99 / Double(fps) { slot.signal(); return }
        }
        do {
            let canvas = try self.canvas ?? BroadcastCanvas()
            self.canvas = canvas
            autoreleasepool { canvas.render(source, orientation: exif) }
            worker.async { [self] in
                defer { slot.signal() }
                guard activeEpoch() == epoch else { return }
                do {
                    try autoreleasepool {
                        try encode(canvas, shape: shape, presentationTime: presentationTime, epoch: epoch)
                    }
                } catch { fail(error) }
            }
        } catch { slot.signal(); fail(error) }
    }

    private func start(sourceWidth: Int, sourceHeight: Int) throws {
        began = ProcessInfo.processInfo.systemUptime
        var bitrate = 2_000_000
        if let connection, let target {
            let local = try Self.wifiAddress()
            lock.lock(); initialWiFi = local; lock.unlock()
            report("Wi-Fi en0 \(local) → 仪表 \(target)，正在连接 TCP 11113、11111")
            let p = try connection.startH264(local: local, target: target,
                                             videoPort: 11111, controlPort: 11113,
                                             sourceWidth: sourceWidth, sourceHeight: sourceHeight)
            guard p.width == BroadcastCanvas.width, p.height == BroadcastCanvas.height else {
                throw BroadcastVideoError("仪表返回不支持的参数：\(p.width)×\(p.height)，\(p.frameRate) fps，\(p.bitRateKbps) kbps")
            }
            fps = p.frameRate
            bitrate = p.bitRateKbps * 1000
            report("仪表 OK · \(p.width)×\(p.height) · \(fps) fps · \(p.bitRateKbps) kbps")
            // ReplayKit can stop producing frames on a static screen. Still surface a peer disconnect.
            let timer = DispatchSource.makeTimerSource(queue: worker)
            timer.schedule(deadline: .now() + .seconds(1), repeating: .seconds(1))
            timer.setEventHandler { [weak self] in
                guard let self, self.activeEpoch() != nil else { return }
                do { try connection.checkHealth() } catch { self.fail(error) }
            }
            healthTimer = timer
            timer.resume()
        }
        encoder = try H264Encoder(width: BroadcastCanvas.width, height: BroadcastCanvas.height,
                                  fps: fps, bitrate: bitrate,
                                  profileLevel: fps <= 30 && bitrate <= 12_500_000
                                    ? kVTProfileLevel_H264_High_3_0 : kVTProfileLevel_H264_High_AutoLevel,
                                  keyframeIntervalSeconds: 2, output: output.store)
    }

    private func encode(_ canvas: BroadcastCanvas, shape: [Int], presentationTime: CMTime, epoch: Int) throws {
        if encoder == nil { try start(sourceWidth: shape[0], sourceHeight: shape[1]) }
        guard let encoder, activeEpoch() == epoch else { return }
        if previousEpoch != epoch || previousShape != shape { needsIDR = true }
        previousEpoch = epoch
        previousShape = shape
        var pts = presentationTime
        if !pts.isNumeric || (previousSubmission.isNumeric && CMTimeCompare(pts, previousSubmission) <= 0) {
            pts = previousSubmission.isNumeric
                ? CMTimeAdd(previousSubmission, CMTime(value: 1, timescale: Int32(fps))) : .zero
        }
        previousSubmission = pts
        try encoder.encode(canvas.buffer, presentationTime: pts, forceKeyframe: needsIDR)
        encoder.complete()
        guard let result = output.take(), activeEpoch() == epoch else { return }
        let frame: H264EncodedFrame
        do { frame = try result.get() }
        catch H264EncoderError.frameDropped { return }
        let parts = try EryaProtocol.splitEncoderOutput(frame.data)
        guard !parts.picture.isEmpty, !needsIDR || (frame.isKeyframe && !parts.parameterSets.isEmpty) else { return }
        if let connection {
            let sent = try connection.sendH264(parameterSets: parts.parameterSets, picture: parts.picture,
                                               isKeyFrame: frame.isKeyframe, resendParameterSets: needsIDR)
            if !sent { needsIDR = true; return }
        } else {
            // Exercise the same packet format offline. Discard each packet immediately.
            let elapsed = max(0, ProcessInfo.processInfo.systemUptime - began)
            let milliseconds = UInt32(truncatingIfNeeded: UInt64(elapsed * 1000))
            if needsIDR {
                for set in parts.parameterSets { _ = try EryaProtocol.h264(set, milliseconds: milliseconds) }
            }
            _ = try EryaProtocol.h264(parts.picture, milliseconds: milliseconds)
        }
        if needsIDR { counters.restartPictures += 1 }
        #if os(macOS)
        inspectEncodedFrame?(frame)
        #endif
        needsIDR = false
        counters.frames += 1
        if frame.isKeyframe { counters.keyframes += 1 }
        counters.lastPresentationTime = frame.presentationTime
        let luminance = try canvas.luminance()
        counters.nearBlack = luminance.filter { $0 > 14 }.count <= luminance.count / 100
        if counters.nearBlack { counters.nearBlackFrames += 1 }
        if zip(previousLuminance, luminance).contains(where: { abs(Int($0.0) - Int($0.1)) >= 10 }) {
            counters.changedFrames += 1
        }
        previousLuminance = luminance
        let now = ProcessInfo.processInfo.systemUptime
        if lastReport.map({ now - $0 >= 2 }) ?? true, activeEpoch() == epoch {
            lastReport = now
            report((connection == nil ? "离线编码 · " : "已发送 · ") + counters.message)
        }
    }

    func setPaused(_ value: Bool) {
        lock.lock()
        guard !ended, failure == nil, paused != value else { lock.unlock(); return }
        paused = value
        epoch += 1
        lock.unlock()
        report(value ? "广播已暂停" : "广播已恢复，等待关键帧")
    }

    private func fail(_ error: Error) {
        lock.lock()
        guard !ended, failure == nil else { lock.unlock(); return }
        var detail = error.localizedDescription
        if let initialWiFi {
            do {
                let current = try Self.wifiAddress()
                detail += current == initialWiFi ? " · Wi-Fi en0 仍为 \(current)" : " · Wi-Fi en0 由 \(initialWiFi) 变为 \(current)"
            } catch { detail += " · 复核 en0：\(error.localizedDescription)（先前为 \(initialWiFi)）" }
        }
        detail += " · " + counters.message
        failure = detail
        lock.unlock()
        connection?.close()
        failed(BroadcastVideoError(detail))
    }

    func finish() -> String {
        lock.lock()
        ended = true
        let failure = self.failure
        lock.unlock()
        connection?.close()
        slot.wait()
        defer { slot.signal() }
        return worker.sync {
            healthTimer?.cancel()
            healthTimer = nil
            encoder?.invalidate()
            encoder = nil
            canvas = nil
            return failure ?? counters.message
        }
    }

    private static func wifiAddress() throws -> String {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { throw BroadcastVideoError("无法读取 Wi-Fi 接口") }
        defer { freeifaddrs(first) }
        for item in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let interface = item.pointee
            guard String(cString: interface.ifa_name) == "en0", interface.ifa_flags & UInt32(IFF_UP) != 0,
                  let address = interface.ifa_addr, address.pointee.sa_family == AF_INET else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(address, socklen_t(address.pointee.sa_len), &host, socklen_t(host.count),
                           nil, 0, NI_NUMERICHOST) == 0 { return String(cString: host) }
        }
        throw BroadcastVideoError("Wi-Fi 没有 IPv4 地址，请先连接仪表热点")
    }
}
