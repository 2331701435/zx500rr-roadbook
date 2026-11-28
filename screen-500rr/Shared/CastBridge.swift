import Foundation
import Darwin

struct CastLaunch {
    /// An absent target selects the offline encoder test.
    let target: String?
}

struct CastBridgeError: LocalizedError {
    let errorDescription: String?
    init(_ description: String) { errorDescription = description }
}

// Only configuration and bounded diagnostic text travel over loopback.
private let hostPort: UInt16 = 45831
private let extensionPort: UInt16 = 45832
private let datagramLimit = 16_384

private struct Message: Codable {
    enum Kind: String, Codable { case request, launch, rejected, report, refresh, received }
    let kind: Kind
    let bundle: String
    let session: UUID
    var mode: String?
    var target: String?
    var sequence: Int?
    var lines: [String]?
    var terminal: Bool?
}

private func loopback(_ port: UInt16) -> sockaddr_in {
    var result = sockaddr_in()
    result.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
    result.sin_family = sa_family_t(AF_INET)
    result.sin_port = port.bigEndian
    result.sin_addr.s_addr = UInt32(0x7f000001).bigEndian
    return result
}

private final class LoopSocket {
    let fd: Int32

    init(port: UInt16) throws {
        let descriptor = Darwin.socket(AF_INET, SOCK_DGRAM, 0)
        guard descriptor >= 0 else { throw CastBridgeError("无法创建本机通信套接字。") }
        var address = loopback(port)
        let bound = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(descriptor, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if bound != 0 {
            let code = errno
            Darwin.close(descriptor)
            throw CastBridgeError("无法使用本机通信端口 \(port)（errno \(code)）。")
        }
        fd = descriptor
        var capacity: Int32 = 256 * 1024
        _ = setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &capacity, socklen_t(MemoryLayout<Int32>.size))
    }

    deinit { Darwin.close(fd) }

    func send(_ message: Message, port: UInt16) -> Bool {
        guard let data = try? JSONEncoder().encode(message), data.count <= datagramLimit else { return false }
        var address = loopback(port)
        return withUnsafePointer(to: &address) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { addr in
                data.withUnsafeBytes {
                    Darwin.sendto(fd, $0.baseAddress, $0.count, MSG_DONTWAIT, addr,
                                  socklen_t(MemoryLayout<sockaddr_in>.size)) == $0.count
                }
            }
        }
    }

    func receive() -> (Message?, UInt16)? {
        var address = sockaddr_in()
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        var bytes = [UInt8](repeating: 0, count: datagramLimit + 1)
        let count = withUnsafeMutablePointer(to: &address) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { addr in
                bytes.withUnsafeMutableBytes {
                    Darwin.recvfrom(fd, $0.baseAddress, $0.count, MSG_DONTWAIT, addr, &length)
                }
            }
        }
        guard count >= 0 else { return nil }
        let port = UInt16(bigEndian: address.sin_port)
        guard address.sin_addr.s_addr == UInt32(0x7f000001).bigEndian, count <= datagramLimit else {
            return (nil, port)
        }
        return (try? JSONDecoder().decode(Message.self, from: Data(bytes.prefix(count))), port)
    }

    func listen(_ handler: @escaping (Message, UInt16) -> Void) -> DispatchSourceRead {
        let source = DispatchSource.makeReadSource(fileDescriptor: fd,
                                                   queue: DispatchQueue(label: "ScreenCast500RR.loopback"))
        source.setEventHandler { [self] in
            while let (message, port) = receive() {
                if let message { handler(message, port) }
            }
        }
        source.resume()
        return source
    }
}

enum CastBridge {
    static func isTarget(_ value: String) -> Bool {
        var address = in_addr()
        guard !value.contains("\0"), inet_pton(AF_INET, value, &address) == 1 else { return false }
        let first = UInt32(bigEndian: address.s_addr) >> 24
        return first > 0 && first < 224 && first != 127
    }

    private static let lock = NSLock()
    private static var mailbox: ExtensionMailbox?

    static func readLaunch() throws -> CastLaunch {
        guard let bundle = Bundle.main.bundleIdentifier else { throw CastBridgeError("缺少广播扩展标识。") }
        return try readLaunch(forExtension: bundle)
    }

    static func readLaunch(forExtension bundle: String) throws -> CastLaunch {
        let client = try LoopSocket(port: 0)
        let session = UUID()
        let request = Message(kind: .request, bundle: bundle, session: session)
        let deadline = ProcessInfo.processInfo.systemUptime + 4
        while ProcessInfo.processInfo.systemUptime < deadline {
            guard client.send(request, port: hostPort) else { break }
            var item = pollfd(fd: client.fd, events: Int16(POLLIN), revents: 0)
            guard Darwin.poll(&item, 1, 250) > 0, let (value, port) = client.receive(),
                  port == hostPort, let value, value.bundle == bundle, value.session == session else { continue }
            if value.kind == .rejected { throw CastBridgeError("请返回主程序选择模式、准备广播，再使用系统录屏按钮。") }
            guard value.kind == .launch else { continue }

            let launch: CastLaunch
            switch (value.mode, value.target) {
            case ("offline", nil): launch = CastLaunch(target: nil)
            case ("vehicle", let target?) where isTarget(target): launch = CastLaunch(target: target)
            default: throw CastBridgeError("主程序返回的投屏设置无效。")
            }
            lock.lock()
            defer { lock.unlock() }
            let box = try mailbox ?? ExtensionMailbox()
            mailbox = box
            box.begin(bundle: bundle, session: session)
            return launch
        }
        throw CastBridgeError("广播扩展未收到本次设置。请打开主程序，重新准备广播。")
    }

    static func report(_ text: String) {
        sendReport(text, terminal: false)
    }

    static func reportTerminal(_ text: String) {
        sendReport(text, terminal: true)
    }

    private static func sendReport(_ text: String, terminal: Bool) {
        lock.lock()
        let box = mailbox
        lock.unlock()
        box?.report(text, terminal: terminal)
    }
}

private final class ExtensionMailbox {
    private let socket: LoopSocket
    private var listener: DispatchSourceRead?
    private let lock = NSLock()
    private var snapshot: Message?
    private var outstanding: Int?
    private let clock: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "HH:mm:ss"
        return f
    }()

    init() throws {
        socket = try LoopSocket(port: extensionPort)
        listener = socket.listen { [weak self] query, port in
            guard port == hostPort, let self else { return }
            self.lock.lock()
            defer { self.lock.unlock() }
            guard let latest = self.snapshot, latest.bundle == query.bundle, latest.session == query.session else { return }
            switch query.kind {
            case .refresh:
                self.sendLocked(latest)
            case .received:
                guard let ack = query.sequence, self.outstanding == ack else { return }
                self.outstanding = nil
                if latest.sequence != ack { self.sendLocked(latest) }
            default:
                break
            }
        }
    }
    deinit { listener?.cancel() }

    func begin(bundle: String, session: UUID) {
        lock.lock()
        snapshot = Message(kind: .report, bundle: bundle, session: session, sequence: 0, lines: [])
        outstanding = nil
        lock.unlock()
    }

    private func sendLocked(_ message: Message) {
        if socket.send(message, port: hostPort) { outstanding = message.sequence }
    }

    func report(_ text: String, terminal: Bool) {
        lock.lock()
        defer { lock.unlock() }
        guard var latest = snapshot, latest.terminal != true else { return }
        let line = text.unicodeScalars.prefix(160).map { CharacterSet.controlCharacters.contains($0) ? " " : String($0) }.joined()
        var lines = latest.lines ?? []
        lines.append(clock.string(from: Date()) + "  " + line)
        latest.lines = Array(lines.suffix(12))
        latest.sequence = (latest.sequence ?? 0) + 1
        latest.terminal = terminal
        snapshot = latest
        // A suspended host can leave at most one routine datagram in its kernel queue.
        // The terminal snapshot bypasses that credit and carries the entire recent ring.
        if outstanding == nil || terminal { sendLocked(latest) }
    }
}

final class CastHostBridge {
    private let bundle: String
    private let socket: LoopSocket
    private var listener: DispatchSourceRead?
    private let lock = NSLock()
    private var prepared: CastLaunch?
    private var expires: TimeInterval = 0
    private var accepted: CastLaunch?
    private var session: UUID?
    private var sequence = -1
    private var foreground = true
    private let onLaunch: () -> Void
    private let onReport: ([String], Bool) -> Void

    init(extensionID: String, onLaunch: @escaping () -> Void, onReport: @escaping ([String], Bool) -> Void) throws {
        bundle = extensionID
        socket = try LoopSocket(port: hostPort)
        self.onLaunch = onLaunch
        self.onReport = onReport
        session = UserDefaults.standard.string(forKey: "CastRecentSession").flatMap(UUID.init(uuidString:))
        listener = socket.listen { [weak self] message, port in self?.receive(message, port: port) }
    }
    deinit { listener?.cancel() }

    // An explicit tap arms one new ReplayKit session for a short window.
    func prepare(_ launch: CastLaunch?) {
        lock.lock()
        prepared = launch
        if let target = launch?.target, !CastBridge.isTarget(target) { prepared = nil }
        expires = ProcessInfo.processInfo.systemUptime + 120
        lock.unlock()
    }

    func refresh() {
        lock.lock()
        let id = session
        lock.unlock()
        if let id { _ = socket.send(Message(kind: .refresh, bundle: bundle, session: id), port: extensionPort) }
    }

    func setForeground(_ active: Bool) {
        lock.lock()
        foreground = active
        lock.unlock()
        if active { refresh() }
    }

    private func receive(_ message: Message, port: UInt16) {
        guard message.bundle == bundle else { return }
        lock.lock()
        defer { lock.unlock() }
        switch message.kind {
        case .request:
            if message.session != session, let prepared, ProcessInfo.processInfo.systemUptime < expires {
                session = message.session
                accepted = prepared
                self.prepared = nil
                sequence = -1
                UserDefaults.standard.set(message.session.uuidString, forKey: "CastRecentSession")
                DispatchQueue.main.async(execute: onLaunch)
            }
            guard message.session == session, let accepted else {
                _ = socket.send(Message(kind: .rejected, bundle: bundle, session: message.session), port: port)
                return
            }
            let response = Message(kind: .launch, bundle: bundle, session: message.session,
                                   mode: accepted.target == nil ? "offline" : "vehicle", target: accepted.target)
            _ = socket.send(response, port: port)
        case .report:
            guard port == extensionPort, message.session == session, let seq = message.sequence,
                  let lines = message.lines, lines.count <= 12 else { return }
            if foreground {
                _ = socket.send(Message(kind: .received, bundle: bundle, session: message.session, sequence: seq),
                                port: extensionPort)
            }
            guard seq > sequence else { return }
            sequence = seq
            let ended = message.terminal == true
            if ended { accepted = nil }
            DispatchQueue.main.async { [onReport] in onReport(lines, ended) }
        default:
            break
        }
    }
}
