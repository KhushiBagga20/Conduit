//
//  LagMeterTests.swift
//  ConduitMediaTests
//
//  How far behind the phone the picture is, from the phone's timestamps and
//  this Mac's clock — whatever the difference between the two clocks.
//

import Foundation
import Testing
@testable import ConduitMedia

@Suite("How far behind the picture is")
struct LagMeterTests {

    /// Frames 1/30 s apart, the first arriving at `start`, each `delay(i)`
    /// later than it should, on a phone clock far from the Mac's.
    private func run(_ meter: inout LagMeter, frames: Int, delay: (Int) -> Double) -> [Double] {
        var reports: [Double] = []
        for i in 0 ..< frames {
            let sent = Double(i) / 30
            let pts = Int64((5_000 + sent) * 1_000_000)
            if let lag = meter.frame(presentationMicros: pts, arrival: 900 + sent + delay(i)) { reports.append(lag) }
        }
        return reports
    }

    @Test("a link that keeps up shows no lag, once a second")
    func keepingUp() {
        var meter = LagMeter()
        let reports = run(&meter, frames: 30 * 5, delay: { _ in 0.08 })
        #expect(reports.count >= 4)
        #expect(reports.allSatisfy { $0 < 0.001 })
    }

    @Test("a link that falls behind shows the lag growing")
    func fallingBehind() {
        var meter = LagMeter()
        // Each frame arrives 20 ms later than the one before should have.
        let reports = run(&meter, frames: 30 * 5, delay: { Double($0) * 0.02 })
        #expect(reports.count >= 4)
        #expect(zip(reports, reports.dropFirst()).allSatisfy { $0 < $1 })
        #expect(reports.last! > 2)
    }

    @Test("jitter is measured from the fastest frame, not the first")
    func baselineIsTheFastest() {
        var meter = LagMeter()
        // The first frame happens to be slow; later ones are quicker.
        let reports = run(&meter, frames: 30 * 3, delay: { $0 == 0 ? 0.5 : 0.1 })
        #expect(reports.last! < 0.001)
    }
}
