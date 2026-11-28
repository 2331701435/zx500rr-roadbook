import Foundation

// Build for the Mac host, using the same Darwin sockets and Swift source as the iPhone targets.
// The child executable stands in for the ReplayKit upload process.
private struct SmokeError: Error, CustomStringConvertible {
    let description: String
    init(_ description: String) { self.description = description }
}

@main
private enum BridgeSmoke {
    static func main() throws {
        let args = CommandLine.arguments
        if args.count == 4 && args[1] == "--extension" {
            let bundle = args[2], expected = args[3]
            if expected == "reject" {
                do { _ = try CastBridge.readLaunch(forExtension: bundle) }
                catch is CastBridgeError { return }
                throw SmokeError("Extension accepted an unarmed or invalid launch")
            }
            let launch = try CastBridge.readLaunch(forExtension: bundle)
            guard launch.target == (expected == "offline" ? nil : expected) else {
                throw SmokeError("Wrong mode or target received")
            }
            for i in 0..<200 { CastBridge.report("sample \(i)") }
            CastBridge.reportTerminal("finished \(expected)")
            CastBridge.reportTerminal("late cleanup")
            return
        }

        let bundle = "test.screen.\(UUID().uuidString)"
        var launches = 0
        var lines: [String] = []
        var ended = false
        var reportCount = 0
        let host = try CastHostBridge(extensionID: bundle, onLaunch: { launches += 1 }, onReport: {
            lines = $0
            ended = $1
            reportCount += 1
        })
        func runChild(_ expected: String) throws {
            let child = Process()
            child.executableURL = URL(fileURLWithPath: args[0]).standardizedFileURL
            child.arguments = ["--extension", bundle, expected]
            try child.run()
            let deadline = Date().addingTimeInterval(8)
            while child.isRunning && Date() < deadline {
                RunLoop.current.run(until: Date().addingTimeInterval(0.02))
            }
            if child.isRunning {
                child.terminate()
                child.waitUntilExit()
                throw SmokeError("Timed out waiting for \(expected)")
            }
            guard child.terminationStatus == 0 else { throw SmokeError("Child failed for \(expected)") }
        }
        for bad in ["localhost", "192.168.13.1:11111", "224.0.0.1", "127.0.0.1", "0.0.0.0",
                    "255.255.255.255", "192.168.13.1\0extra"] {
            guard !CastBridge.isTarget(bad) else { throw SmokeError("Accepted an invalid target") }
        }
        try runChild("reject")
        for expected in ["offline", "192.168.13.1"] {
            let mark = launches
            let before = reportCount
            // The host's background policy withholds status credit. The final datagram must get through.
            host.setForeground(expected == "offline")
            host.prepare(CastLaunch(target: expected == "offline" ? nil : expected))
            try runChild(expected)
            let deadline = Date().addingTimeInterval(2)
            while !(lines.last?.hasSuffix("finished " + expected) ?? false) && Date() < deadline {
                RunLoop.current.run(until: Date().addingTimeInterval(0.02))
            }
            guard ended, lines.count == 12, lines.last?.hasSuffix("finished " + expected) == true,
                  launches == mark + 1 else { throw SmokeError("Missing or unbounded status report") }
            if expected != "offline" && reportCount - before != 2 {
                throw SmokeError("A background host received more than the first routine and final datagrams")
            }
            try runChild("reject") // Every arm authorizes only one new capture session.
        }
        host.prepare(CastLaunch(target: "192.168.999.1"))
        try runChild("reject")
        print("PASS two-process loopback launch, offline and IPv4 modes, bounded reports, malformed target and one-use preparation")
    }
}
