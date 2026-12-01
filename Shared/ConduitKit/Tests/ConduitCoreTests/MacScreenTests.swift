//
//  MacScreenTests.swift
//  ConduitCoreTests
//
//  The encoder behind showing this Mac's screen on the phone, fed a made-up
//  picture: no screen is captured, so no permission is needed.
//

import ConduitProtocol
import CoreVideo
import CoreMedia
import Foundation
import Testing
@testable import ConduitCore

@Suite("This Mac's screen on the phone")
struct MacScreenTests {

    @Test("lengths become start codes, and a short buffer stops cleanly")
    func annexB() {
        let avcc = Data([0, 0, 0, 2, 0x65, 0xAA, 0, 0, 0, 1, 0x41])
        #expect(H264Encoder.annexB(avcc, headerLength: 4) == Data([0, 0, 0, 1, 0x65, 0xAA, 0, 0, 0, 1, 0x41]))
        #expect(H264Encoder.annexB(Data([0, 0, 0, 9, 0x65]), headerLength: 4).isEmpty)
    }

    @Test("the first picture is whole and comes with its SPS and PPS")
    func firstPictureIsWhole() async throws {
        let encoder = try H264Encoder(width: 640, height: 400, fps: 30, bitrate: 2_000_000)
        defer { encoder.invalidate() }
        let output = AsyncStream<(VideoConfig?, VideoFrame)> { continuation in
            encoder.onOutput = { config, frame in continuation.yield((config, frame)) }
        }

        var pixels: CVPixelBuffer?
        CVPixelBufferCreate(nil, 640, 400, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, nil, &pixels)
        let buffer = try #require(pixels)
        encoder.encode(buffer, at: CMTime(value: 1, timescale: 30))

        var iterator = output.makeAsyncIterator()
        let (config, frame) = try #require(await iterator.next())
        #expect(frame.isKeyframe)
        #expect(frame.data.prefix(4) == Data([0, 0, 0, 1]))
        let sets = try #require(config)
        #expect(sets.width == 640 && sets.height == 400)
        // An SPS (type 7) then a PPS (type 8), each behind a start code.
        let types = sets.parameterSets.split(separator: 1).dropFirst().compactMap { $0.first.map { $0 & 0x1F } }
        #expect(types.contains(7) && types.contains(8))
    }
}
