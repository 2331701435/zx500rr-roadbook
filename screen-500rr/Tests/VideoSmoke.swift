import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

private struct SmokeError: LocalizedError {
    let text: String
    init(_ text: String) { self.text = text }
    var errorDescription: String? { text }
}

private func check(_ condition: Bool, _ label: String) throws {
    if !condition { throw SmokeError(label) }
}

private func checked(_ status: OSStatus, _ operation: String) throws {
    try check(status == noErr, "\(operation) failed (\(status))")
}

private func testImage(black: Bool) throws -> CVPixelBuffer {
    var buffer: CVPixelBuffer?
    let width = 80, height = 160
    let options: [CFString: Any] = [kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary]
    try checked(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_32BGRA,
                                    options as CFDictionary, &buffer), "source allocation")
    guard let buffer else { throw SmokeError("missing source") }
    try checked(CVPixelBufferLockBaseAddress(buffer, []), "source lock")
    defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
    guard let base = CVPixelBufferGetBaseAddress(buffer)?.assumingMemoryBound(to: UInt8.self) else {
        throw SmokeError("missing source bytes")
    }
    for y in 0..<height {
        for x in 0..<width {
            let pixel = base + y * CVPixelBufferGetBytesPerRow(buffer) + 4 * x
            pixel[0] = !black && y >= height / 2 ? 255 : 0
            pixel[1] = 0
            pixel[2] = !black && y < height / 2 ? 255 : 0
            pixel[3] = 255
        }
    }
    return buffer
}

private enum Color { case black, red, blue, other }

private func color(_ buffer: CVPixelBuffer, x: Int, y: Int) throws -> Color {
    try checked(CVPixelBufferLockBaseAddress(buffer, .readOnly), "decoded lock")
    defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
    guard let base = CVPixelBufferGetBaseAddress(buffer)?.assumingMemoryBound(to: UInt8.self),
          CVPixelBufferGetPixelFormatType(buffer) == kCVPixelFormatType_32BGRA else {
        throw SmokeError("missing decoded BGRA")
    }
    let p = base + y * CVPixelBufferGetBytesPerRow(buffer) + 4 * x
    if max(p[0], p[1], p[2]) < 28 { return .black }
    if p[2] > 145 && p[0] < 75 && p[1] < 75 { return .red }
    if p[0] > 145 && p[2] < 75 && p[1] < 75 { return .blue }
    return .other
}

/// Decode an independently decodable picture and inspect actual output pixels.
private func decodeIDR(_ frame: H264EncodedFrame) throws -> CVPixelBuffer {
    let units = try AnnexB.units(in: frame.data)
    func nalType(_ data: Data) -> UInt8 { (data.first ?? 0) & 0x1f }
    guard let sps = units.first(where: { nalType($0) == 7 }),
          let pps = units.first(where: { nalType($0) == 8 }),
          units.contains(where: { nalType($0) == 5 }) else { throw SmokeError("expected SPS, PPS and IDR") }
    var format: CMFormatDescription?
    let status = sps.withUnsafeBytes { (s: UnsafeRawBufferPointer) in
        pps.withUnsafeBytes { (p: UnsafeRawBufferPointer) in
            let pointers = [s.bindMemory(to: UInt8.self).baseAddress!, p.bindMemory(to: UInt8.self).baseAddress!]
            return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                allocator: nil, parameterSetCount: 2, parameterSetPointers: pointers, parameterSetSizes: [s.count, p.count],
                nalUnitHeaderLength: 4, formatDescriptionOut: &format)
        }
    }
    try checked(status, "format description")
    guard let format else { throw SmokeError("missing format description") }
    let dimensions = CMVideoFormatDescriptionGetDimensions(format)
    try check(dimensions.width == 800 && dimensions.height == 400, "encoded SPS dimensions")
    let avcc = try AnnexB.lengthPrefixed(units.filter { ![7, 8].contains(nalType($0)) })
    var block: CMBlockBuffer?
    try checked(CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: avcc.count,
                                                   blockAllocator: nil, customBlockSource: nil, offsetToData: 0,
                                                   dataLength: avcc.count, flags: 0, blockBufferOut: &block), "allocate AVCC")
    guard let block else { throw SmokeError("missing AVCC block") }
    try avcc.withUnsafeBytes { bytes in
        try checked(CMBlockBufferReplaceDataBytes(with: bytes.baseAddress!, blockBuffer: block,
                                                  offsetIntoDestination: 0, dataLength: bytes.count), "copy AVCC")
    }
    var timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30),
                                    presentationTimeStamp: frame.presentationTime, decodeTimeStamp: .invalid)
    var size = avcc.count
    var sample: CMSampleBuffer?
    try checked(CMSampleBufferCreateReady(allocator: nil, dataBuffer: block, formatDescription: format, sampleCount: 1,
                                         sampleTimingEntryCount: 1, sampleTimingArray: &timing,
                                         sampleSizeEntryCount: 1, sampleSizeArray: &size, sampleBufferOut: &sample), "sample")
    guard let sample else { throw SmokeError("missing compressed sample") }
    let options: [CFString: Any] = [kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA]
    var decoder: VTDecompressionSession?
    try checked(VTDecompressionSessionCreate(allocator: nil, formatDescription: format, decoderSpecification: nil,
                                             imageBufferAttributes: options as CFDictionary, outputCallback: nil,
                                             decompressionSessionOut: &decoder), "create decoder")
    guard let decoder else { throw SmokeError("missing decoder") }
    defer { VTDecompressionSessionInvalidate(decoder) }
    var decoded: CVPixelBuffer?
    var outputStatus = noErr
    try checked(VTDecompressionSessionDecodeFrame(decoder, sampleBuffer: sample, flags: [], infoFlagsOut: nil,
                                                outputHandler: { status, _, image, _, _ in
        outputStatus = status
        decoded = image
    }), "decode")
    try checked(VTDecompressionSessionWaitForAsynchronousFrames(decoder), "drain decoder")
    try checked(outputStatus, "decoded callback")
    guard let decoded else { throw SmokeError("decoder produced no picture") }
    return decoded
}

@main
enum VideoSmoke {
    static func main() throws {
        var frames = [H264EncodedFrame]()
        var failure: Error?
        let pipeline = BroadcastVideoPipeline(target: nil, report: { _ in }, failed: { failure = $0 })
        pipeline.inspectEncodedFrame = { frames.append($0) }
        defer { _ = pipeline.finish() }
        let black = try testImage(black: true)
        let pattern = try testImage(black: false)
        var index: Int64 = 0
        func submit(_ buffer: CVPixelBuffer, _ exif: Int32) throws -> BroadcastVideoMetrics {
            index += 1
            pipeline.offer(buffer, orientation: exif, presentationTime: CMTime(value: index, timescale: 30))
            let metrics = pipeline.metrics // Wait for the single-frame submission and VT callback.
            if let failure { throw failure }
            return metrics
        }
        let blank = try submit(black, 1)
        try check(blank.frames == 1 && blank.nearBlackFrames == 1 && blank.nearBlack, "near-black first frame")
        let decodedBlack = try decodeIDR(frames[0])
        try check(try color(decodedBlack, x: 400, y: 200) == .black, "encoded black picture")

        pipeline.setPaused(true)
        try check(try submit(pattern, 1).frames == blank.frames, "paused pipeline")
        pipeline.setPaused(false)
        let upright = try submit(pattern, 1)
        try check(!upright.nearBlack && upright.changedFrames == 1 && upright.restartPictures == 2, "resume IDR and changed image")
        let portrait = try decodeIDR(frames[1])
        try check(try color(portrait, x: 100, y: 100) == .black, "portrait pillarbox")
        try check(try color(portrait, x: 400, y: 60) == .red, "portrait top red")
        try check(try color(portrait, x: 400, y: 340) == .blue, "portrait bottom blue")

        let rotated = try submit(pattern, 6)
        try check(rotated.frames == 3 && rotated.changedFrames == 2 && rotated.restartPictures == 3, "orientation IDR")
        let landscape = try decodeIDR(frames[2])
        try check(try color(landscape, x: 65, y: 200) == .blue, "clockwise rotation left blue")
        try check(try color(landscape, x: 735, y: 200) == .red, "clockwise rotation right red")
        let steady = try submit(pattern, 6)
        try check(steady.frames == 4 && steady.changedFrames == 2, "steady frame")
        try check(CMTimeCompare(steady.lastPresentationTime, CMTime(value: index, timescale: 30)) == 0, "source PTS")
        print("VIDEO_SMOKE_OK frames=\(steady.frames) independentlyDecodedIDR=3 size=800x400 changes=2 nearBlack=1 rotation=EXIF6 pauseResume=true pts=true")
    }
}
