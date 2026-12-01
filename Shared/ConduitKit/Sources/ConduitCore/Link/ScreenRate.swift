//
//  ScreenRate.swift
//  ConduitCore
//
//  How fast to send this Mac's screen to the phone: a bitrate that follows
//  what the link turns out to carry — Wi-Fi in the same room, a phone's
//  hotspot, or a relay on another continent.
//
//  Once a second it looks at what happened. A dropped picture, or a send
//  queue more than a fifth of a second deep, cuts it by two fifths; a queue
//  that stayed under a twentieth of a second lets it grow by 15% — but only
//  if the second actually used most of the rate. MEASURED over Tailscale's
//  relay: a still screen sends almost nothing, the queue looks calm, and
//  the rate climbed to 7 Mbit/s that the relay could never carry, ready to
//  overshoot at the first scroll. Down fast and up slow, the way TCP itself
//  finds a link's speed.
//

import Foundation

nonisolated struct ScreenRate: Sendable {

    static let minimum = 250_000

    let maximum: Int
    private(set) var bitrate: Int
    private var windowStart: Date?
    private var deepest = 0
    private var dropped = false
    private var sent = 0

    init(maximum: Int, starting: Int = MacScreen.startingBitrate) {
        self.maximum = max(maximum, Self.minimum)
        bitrate = min(max(starting, Self.minimum), self.maximum)
    }

    /// How far behind the network may fall before pictures are dropped:
    /// half a second at the current rate, and never less than a whole
    /// picture's worth.
    var backlogLimit: Int { max(bitrate / 8 / 2, 150_000) }

    /// Note a picture of `bytes` about to be sent, or dropped. Returns a new
    /// bitrate when it is time to change.
    mutating func observe(pending: Int, dropped: Bool, bytes: Int = 0, at now: Date) -> Int? {
        deepest = max(deepest, pending)
        self.dropped = self.dropped || dropped
        if !dropped { sent += bytes }
        guard let start = windowStart else {
            windowStart = now
            return nil
        }
        guard now.timeIntervalSince(start) >= 1 else { return nil }

        let seconds = now.timeIntervalSince(start)
        let congested = self.dropped || deepest > bitrate / 8 / 5
        let calm = deepest < bitrate / 8 / 20
        let used = Double(sent) / seconds >= Double(bitrate) / 8 / 2
        let next = congested ? max(Int(Double(bitrate) * 0.6), Self.minimum)
            : calm && used ? min(Int(Double(bitrate) * 1.15), maximum)
            : bitrate
        windowStart = now
        deepest = 0
        sent = 0
        self.dropped = false
        guard next != bitrate else { return nil }
        bitrate = next
        return next
    }
}
