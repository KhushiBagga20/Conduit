//
//  MacScreen.swift
//  ConduitCore
//
//  This Mac's screen, for the phone to see and control —
//  Shared/Protocol/README.md §6 Remote control, §7 `media`.
//
//  ScreenCaptureKit hands over the main display a picture at a time, only
//  when something on it changed; VideoToolbox's hardware encoder turns each
//  into H.264 for the phone's own hardware decoder. Nothing is written to
//  disk, and macOS shows its own recording indicator for as long as the
//  stream runs. Capturing needs Screen Recording permission, which only the
//  person can give.
//

import ConduitMedia
import ConduitProtocol
import CoreGraphics
import CoreMedia
import Foundation
import ScreenCaptureKit
import VideoToolbox

@MainActor
final class MacScreen {

    struct Started: Sendable {
        let width: Int
        let height: Int
        /// The most the picture is worth sending at; the link may take less.
        let maximumBitrate: Int
    }

    /// Whether macOS lets Conduit capture the screen.
    nonisolated static var isAllowed: Bool { CGPreflightScreenCaptureAccess() }

    /// Puts macOS's own question up — or, after the first time, adds Conduit
    /// to the list in System Settings, where the person switches it on.
    nonisolated static func askForPermission() { _ = CGRequestScreenCaptureAccess() }

    /// A picture, and the decoder settings that go first when they change.
    var onFrame: (VideoConfig?, VideoFrame) -> Void = { _, _ in }
    /// The stream ended on its own — the display went away, or macOS
    /// withdrew permission. Carries a reason for the person.
    var onStopped: (String) -> Void = { _ in }

    /// Where the streamed display sits among this Mac's screens, in the
    /// coordinates pointer events use: the phone's taps land here.
    private(set) var displayBounds: CGRect?
    var isRunning: Bool { stream != nil }

    private var stream: SCStream?
    private var capture: Capture?

    func start(maxWidth: Int, maxHeight: Int, fps: Int) async throws -> Started {
        stop()
        let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
        guard let display = content.displays.first(where: { $0.displayID == CGMainDisplayID() }) ?? content.displays.first
        else { throw ProtocolError(.unsupported, "This Mac has no screen to show.") }

        // The display's pixels, fitted inside what the phone can show and
        // even, as the encoder needs.
        let mode = CGDisplayCopyDisplayMode(display.displayID)
        let pixelWidth = Double(mode?.pixelWidth ?? display.width * 2)
        let pixelHeight = Double(mode?.pixelHeight ?? display.height * 2)
        let scale = min(1, Double(max(maxWidth, 320)) / pixelWidth, Double(max(maxHeight, 320)) / pixelHeight)
        let width = Int(pixelWidth * scale) & ~1
        let height = Int(pixelHeight * scale) & ~1
        let fps = min(max(fps, 5), 60)

        let configuration = SCStreamConfiguration()
        configuration.width = width
        configuration.height = height
        configuration.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
        configuration.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        configuration.showsCursor = true
        configuration.queueDepth = 4

        // About a tenth of a bit per pixel per frame is as sharp as text gets;
        // it starts lower and finds what the link takes (see `setBitrate`).
        let maximumBitrate = min(max(width * height * fps / 10, 2_000_000), 12_000_000)
        let encoder = try H264Encoder(width: width, height: height, fps: fps,
                                      bitrate: min(Self.startingBitrate, maximumBitrate))
        encoder.onOutput = { [weak self] config, frame in
            Task { @MainActor in self?.onFrame(config, frame) }
        }

        let capture = Capture(encoder: encoder)
        capture.onStopped = { [weak self] reason in
            Task { @MainActor in
                guard let self, self.capture === capture else { return }
                self.stop()
                self.onStopped(reason)
            }
        }
        let stream = SCStream(filter: SCContentFilter(display: display, excludingWindows: []),
                              configuration: configuration, delegate: capture)
        try stream.addStreamOutput(capture, type: .screen, sampleHandlerQueue: capture.queue)
        try await stream.startCapture()

        self.stream = stream
        self.capture = capture
        displayBounds = CGDisplayBounds(display.displayID)
        CoreLog.engine.notice("showing this Mac's screen to the phone at \(width)×\(height), \(fps) fps")
        return Started(width: width, height: height, maximumBitrate: maximumBitrate)
    }

    /// Where every picture starts: fine on Wi-Fi within a few seconds, and
    /// not more than a relay across the internet can carry at first.
    nonisolated static let startingBitrate = 1_500_000

    /// What the encoder aims for from now on, in bits per second.
    func setBitrate(_ bitrate: Int) {
        capture?.encoder.setBitrate(bitrate)
    }

    func stop() {
        guard let stream else { return }
        self.stream = nil
        capture?.encoder.invalidate()
        capture = nil
        displayBounds = nil
        Task { try? await stream.stopCapture() }
        CoreLog.engine.notice("stopped showing this Mac's screen")
    }

    /// The phone lost its place — it dropped a picture, or just opened — and
    /// needs a whole one. Sent at once, even on a screen where nothing moves.
    func sendKeyframe() {
        capture?.repeatLastFrameAsKeyframe()
    }

    /// Make the next picture a whole one, without sending one now.
    func keyframeNext() {
        capture?.encoder.forceKeyframe()
    }

    // MARK: - Capture

    /// Receives ScreenCaptureKit's pictures on its own queue and hands them to
    /// the encoder. Keeps the latest, so a whole picture can be sent again on
    /// a still screen, where no new one arrives.
    private final class Capture: NSObject, SCStreamOutput, SCStreamDelegate, @unchecked Sendable {
        let queue = DispatchQueue(label: "com.khushi.Conduit.screen", qos: .userInteractive)
        let encoder: H264Encoder
        var onStopped: (String) -> Void = { _ in }
        private var last: (buffer: CVPixelBuffer, time: CMTime)?

        init(encoder: H264Encoder) {
            self.encoder = encoder
        }

        func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
            guard type == .screen, sampleBuffer.isValid,
                  let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false)
                      as? [[SCStreamFrameInfo: Any]],
                  let raw = attachments.first?[.status] as? Int, SCFrameStatus(rawValue: raw) == .complete,
                  let pixels = sampleBuffer.imageBuffer
            else { return }
            let time = sampleBuffer.presentationTimeStamp
            last = (pixels, time)
            encoder.encode(pixels, at: time)
        }

        func stream(_ stream: SCStream, didStopWithError error: Error) {
            onStopped("The Mac stopped sharing its screen: \(error.localizedDescription)")
        }

        func repeatLastFrameAsKeyframe() {
            queue.async { [self] in
                encoder.forceKeyframe()
                guard let last else { return }
                // A later time than the original, so the decoder takes it.
                let now = CMClockGetTime(CMClockGetHostTimeClock())
                encoder.encode(last.buffer, at: CMTimeMaximum(now, CMTimeAdd(last.time, CMTime(value: 1, timescale: 1000))))
            }
        }
    }
}

// MARK: - Encoding

/// H.264 from VideoToolbox, tuned for a live picture: hardware, real time,
/// no reordered frames, a whole picture at least every four seconds.
nonisolated final class H264Encoder: @unchecked Sendable {

    /// Each picture, with the decoder settings when they changed.
    var onOutput: (VideoConfig?, VideoFrame) -> Void = { _, _ in }

    private var session: VTCompressionSession?
    private let width: Int
    private let height: Int
    private let lock = NSLock()
    private var keyframeNext = true
    private var parameterSets = Data()

    init(width: Int, height: Int, fps: Int, bitrate: Int) throws {
        self.width = width
        self.height = height
        var made: VTCompressionSession?
        let spec = [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: true] as CFDictionary
        let status = VTCompressionSessionCreate(allocator: nil, width: Int32(width), height: Int32(height),
                                                codecType: kCMVideoCodecType_H264, encoderSpecification: spec,
                                                imageBufferAttributes: nil, compressedDataAllocator: nil,
                                                outputCallback: nil, refcon: nil, compressionSessionOut: &made)
        guard status == noErr, let made else {
            throw ProtocolError(.internal, "This Mac's video encoder wouldn't start (\(status)).")
        }
        let properties: [CFString: Any] = [
            kVTCompressionPropertyKey_RealTime: true,
            kVTCompressionPropertyKey_ProfileLevel: kVTProfileLevel_H264_High_AutoLevel,
            kVTCompressionPropertyKey_AllowFrameReordering: false,
            kVTCompressionPropertyKey_ExpectedFrameRate: fps,
            kVTCompressionPropertyKey_AverageBitRate: bitrate,
            kVTCompressionPropertyKey_MaxKeyFrameInterval: fps * 4,
            kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration: 4,
        ]
        for (key, value) in properties {
            VTSessionSetProperty(made, key: key, value: value as CFTypeRef)
        }
        VTCompressionSessionPrepareToEncodeFrames(made)
        session = made
    }

    func forceKeyframe() {
        lock.withLock { keyframeNext = true }
    }

    /// Changes take effect on the next picture, without starting over.
    func setBitrate(_ bitrate: Int) {
        lock.withLock {
            guard let session else { return }
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: bitrate as CFNumber)
            // Bursts — a whole picture — may go half again over, averaged
            // over a second.
            let limits = [Double(bitrate) / 8 * 1.5, 1.0] as CFArray
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_DataRateLimits, value: limits)
        }
    }

    func invalidate() {
        lock.withLock {
            if let session { VTCompressionSessionInvalidate(session) }
            session = nil
        }
    }

    func encode(_ pixels: CVPixelBuffer, at time: CMTime) {
        let (session, keyframe) = lock.withLock { () -> (VTCompressionSession?, Bool) in
            defer { keyframeNext = false }
            return (self.session, keyframeNext)
        }
        guard let session else { return }
        let options = keyframe ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        VTCompressionSessionEncodeFrame(session, imageBuffer: pixels, presentationTimeStamp: time,
                                        duration: .invalid, frameProperties: options,
                                        infoFlagsOut: nil) { [weak self] status, _, sample in
            guard status == noErr, let sample else { return }
            self?.deliver(sample)
        }
    }

    private func deliver(_ sample: CMSampleBuffer) {
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]]
        let keyframe = !(attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false)

        var headerLength: Int32 = 4
        var config: VideoConfig?
        if keyframe, let format = sample.formatDescription {
            let sets = Self.parameterSets(of: format, headerLength: &headerLength)
            let changed = lock.withLock { () -> Bool in
                defer { parameterSets = sets }
                return sets != parameterSets
            }
            if changed, !sets.isEmpty {
                config = VideoConfig(width: UInt16(width), height: UInt16(height), parameterSets: sets)
            }
        }

        guard let block = sample.dataBuffer, let avcc = try? block.dataBytes() else { return }
        let micros = UInt64(max(0, sample.presentationTimeStamp.seconds * 1_000_000))
        onOutput(config, VideoFrame(isKeyframe: keyframe, presentationMicros: micros,
                                    data: Self.annexB(avcc, headerLength: Int(headerLength))))
    }

    private static let startCode = Data([0, 0, 0, 1])

    /// SPS and PPS from the encoder's format, each behind a start code.
    private static func parameterSets(of format: CMFormatDescription, headerLength: inout Int32) -> Data {
        var count = 0
        guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex: 0, parameterSetPointerOut: nil,
                                                                 parameterSetSizeOut: nil, parameterSetCountOut: &count,
                                                                 nalUnitHeaderLengthOut: &headerLength) == noErr
        else { return Data() }
        var sets = Data()
        for index in 0 ..< count {
            var pointer: UnsafePointer<UInt8>?
            var size = 0
            guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex: index,
                                                                     parameterSetPointerOut: &pointer,
                                                                     parameterSetSizeOut: &size, parameterSetCountOut: nil,
                                                                     nalUnitHeaderLengthOut: nil) == noErr,
                  let pointer else { continue }
            sets.append(startCode)
            sets.append(pointer, count: size)
        }
        return sets
    }

    /// VideoToolbox writes each NAL unit behind its length; decoders that
    /// read a stream want start codes instead.
    nonisolated static func annexB(_ avcc: Data, headerLength: Int) -> Data {
        var out = Data(capacity: avcc.count + 16)
        var offset = avcc.startIndex
        while offset + headerLength <= avcc.endIndex {
            var length = 0
            for index in 0 ..< headerLength { length = length << 8 | Int(avcc[offset + index]) }
            offset += headerLength
            guard length > 0, offset + length <= avcc.endIndex else { break }
            out.append(startCode)
            out.append(avcc[offset ..< offset + length])
            offset += length
        }
        return out
    }
}
