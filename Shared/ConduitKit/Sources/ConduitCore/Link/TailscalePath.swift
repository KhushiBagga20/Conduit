//
//  TailscalePath.swift
//  ConduitCore
//
//  Whether Tailscale reaches a phone directly or through one of its relays,
//  as Tailscale itself reports it.
//
//  It matters for mirroring: MEASURED between a Mac on a campus Wi-Fi and a
//  phone on mobile data, a relay carried 0.47 Mbit/s of plain TCP from the
//  phone, and adb half that — while a direct path is as fast as the
//  networks at either end. The answer comes from the Tailscale app's own
//  command-line tool, read off the main thread and kept until next time.
//

import Foundation

nonisolated enum TailscalePath {

    private static let lock = NSLock()
    nonisolated(unsafe) private static var direct: [String: Bool] = [:]

    /// True for a direct path, false through a relay, nil when unknown.
    static func isDirect(_ address: String) -> Bool? {
        lock.withLock { direct[address] }
    }

    /// Asks Tailscale again. Blocks for as long as its tool takes — call it
    /// off the main thread.
    static func refresh() {
        guard let tool = ["/Applications/Tailscale.app/Contents/MacOS/Tailscale", "/opt/homebrew/bin/tailscale"]
            .first(where: FileManager.default.isExecutableFile(atPath:)) else { return }
        let process = Process()
        process.executableURL = URL(fileURLWithPath: tool)
        process.arguments = ["status", "--json"]
        let output = Pipe()
        process.standardOutput = output
        process.standardError = FileHandle.nullDevice
        guard (try? process.run()) != nil else { return }
        let data = output.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        let paths = parse(data)
        lock.withLock { direct = paths }
    }

    /// Each peer's addresses, mapped to whether it is reached directly:
    /// Tailscale names the address it talks to in `CurAddr`, and leaves it
    /// empty while traffic goes through a relay.
    static func parse(_ data: Data) -> [String: Bool] {
        guard let status = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let peers = status["Peer"] as? [String: [String: Any]] else { return [:] }
        var paths: [String: Bool] = [:]
        for peer in peers.values {
            let isDirect = !((peer["CurAddr"] as? String) ?? "").isEmpty
            for address in peer["TailscaleIPs"] as? [String] ?? [] { paths[address] = isDirect }
        }
        return paths
    }
}
