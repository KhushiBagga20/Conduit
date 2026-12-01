//
//  ScreenRateTests.swift
//  ConduitCoreTests
//
//  The bitrate the Mac's screen is sent at, following what the link carries.
//

import Foundation
import Testing
@testable import ConduitCore

@Suite("Sending the Mac's screen at what the link carries")
struct ScreenRateTests {

    private let start = Date(timeIntervalSinceReferenceDate: 0)

    @Test("a calm link that is being used climbs, second by second, to the picture's maximum")
    func climbs() {
        var rate = ScreenRate(maximum: 4_000_000, starting: 1_000_000)
        #expect(rate.observe(pending: 0, dropped: false, at: start) == nil)
        var seconds = 1.0
        var last = rate.bitrate
        // Each second sends the whole of the current rate.
        while let next = rate.observe(pending: 0, dropped: false, bytes: rate.bitrate / 8,
                                      at: start.addingTimeInterval(seconds)) {
            #expect(next > last && next <= 4_000_000)
            last = next
            seconds += 1
        }
        #expect(rate.bitrate == 4_000_000)
        // Nothing changes within a second.
        #expect(rate.observe(pending: 0, dropped: false, at: start.addingTimeInterval(seconds + 0.5)) == nil)
    }

    @Test("a still screen, sending little, does not raise it")
    func stillScreen() {
        var rate = ScreenRate(maximum: 8_000_000, starting: 1_000_000)
        _ = rate.observe(pending: 0, dropped: false, at: start)
        for second in 1 ... 10 {
            #expect(rate.observe(pending: 0, dropped: false, bytes: 2_000, at: start.addingTimeInterval(Double(second))) == nil)
        }
        #expect(rate.bitrate == 1_000_000)
    }

    @Test("falling behind cuts it at once, and never below the floor")
    func backsOff() {
        var rate = ScreenRate(maximum: 8_000_000, starting: 2_000_000)
        _ = rate.observe(pending: 0, dropped: false, at: start)
        #expect(rate.observe(pending: 0, dropped: true, at: start.addingTimeInterval(1)) == 1_200_000)
        for second in 2 ... 20 {
            _ = rate.observe(pending: 0, dropped: true, at: start.addingTimeInterval(Double(second)))
        }
        #expect(rate.bitrate == ScreenRate.minimum)
    }

    @Test("a deep queue counts as behind; a middling one holds steady")
    func queueDepth() {
        var rate = ScreenRate(maximum: 8_000_000, starting: 2_000_000)
        _ = rate.observe(pending: 0, dropped: false, at: start)
        // A fifth of a second at 2 Mbit/s is 50 kB.
        #expect(rate.observe(pending: 60_000, dropped: false, at: start.addingTimeInterval(1)) == 1_200_000)
        // Between a twentieth and a fifth of a second: no change.
        #expect(rate.observe(pending: 15_000, dropped: false, at: start.addingTimeInterval(2)) == nil)
        #expect(rate.backlogLimit == 150_000)
    }
}
