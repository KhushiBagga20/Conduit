//
//  LagMeter.swift
//  ConduitMedia
//
//  How far behind the phone the picture is falling.
//
//  Each frame carries the phone's own timestamp. The phone's clock and this
//  Mac's never agree, but their difference only changes when frames are
//  late: so the fastest frame seen sets the baseline, and every later one
//  says how much later than that it arrived. A link that carries less than
//  the phone sends makes that number climb, second by second, as frames
//  queue in it — which is what makes a mirror feel unusable.
//

import Foundation

public struct LagMeter: Sendable {

    private var baseline: Double?
    private var windowStart: Double?
    private var worst: Double = 0

    public init() {}

    /// Note a frame stamped `presentationMicros` by the phone, arriving at
    /// `arrival` seconds on this Mac's monotonic clock. Once a second it
    /// returns the worst lag seen in that second, in seconds.
    public mutating func frame(presentationMicros: Int64, arrival: Double) -> Double? {
        let offset = arrival - Double(presentationMicros) / 1_000_000
        baseline = min(baseline ?? offset, offset)
        worst = max(worst, offset - (baseline ?? offset))
        guard let start = windowStart else {
            windowStart = arrival
            return nil
        }
        guard arrival - start >= 1 else { return nil }
        defer {
            windowStart = arrival
            worst = 0
        }
        return worst
    }
}
