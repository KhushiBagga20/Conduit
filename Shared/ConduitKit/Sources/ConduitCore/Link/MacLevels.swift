//
//  MacLevels.swift
//  ConduitCore
//
//  This Mac's volume and screen brightness, for the phone to read and set —
//  Shared/Protocol/README.md §6, Mac controls.
//
//  Volume is the default output's main volume through Core Audio — what the
//  volume keys change — and needs no permission. Brightness is the built-in
//  display's through DisplayServices, the private framework behind the
//  brightness keys: Apple silicon has no public way to set it. Either is
//  left out when this Mac cannot change it — an output with no volume of its
//  own, or only an external display.
//

import ConduitMedia
import ConduitProtocol
import AudioToolbox
import CoreAudio
import CoreGraphics
import Foundation

nonisolated enum MacLevels {

    /// Each 0–100; nil where this Mac cannot read or change it.
    struct Levels: Sendable, Equatable {
        var volume: Int?
        var muted: Bool?
        var brightness: Int?

        var payload: [String: JSONValue] {
            var fields: [String: JSONValue] = [:]
            if let volume { fields["volume"] = .int(Int64(volume)) }
            if let muted { fields["muted"] = .bool(muted) }
            if let brightness { fields["brightness"] = .int(Int64(brightness)) }
            return fields
        }
    }

    static func read() -> Levels {
        Levels(volume: volume().map(percent), muted: muted(), brightness: brightness().map(percent))
    }

    /// `mac.volume`: `{ level?, muted? }`. Turning it up unmutes, as the
    /// volume keys do; asking for the level it already has changes nothing —
    /// MEASURED: setting 19 over 18.75 moved it, and unmuting there took a
    /// muted Mac out loud.
    static func applyVolume(_ payload: [String: JSONValue]?) -> Result<Levels, ProtocolError> {
        let level = payload?["level"]?.intValue.map { Int(min(max($0, 0), 100)) }
        let mute = payload?["muted"]?.boolValue
        guard level != nil || mute != nil else {
            return .failure(ProtocolError(.invalidRequest, "Say what to set: level, muted or both."))
        }
        guard let current = volume() else {
            return .failure(ProtocolError(.unsupported, "This Mac's sound output has no volume Conduit can set."))
        }
        if let level, level != percent(current) {
            setVolume(Float(level) / 100)
            if mute == nil, level > percent(current), muted() == true { setMuted(false) }
        }
        if let mute { setMuted(mute) }
        return .success(read())
    }

    /// `mac.brightness`: `{ level }`.
    static func applyBrightness(_ payload: [String: JSONValue]?) -> Result<Levels, ProtocolError> {
        guard let level = payload?["level"]?.intValue else {
            return .failure(ProtocolError(.invalidRequest, "Say what brightness to set."))
        }
        guard let display = builtInDisplay(), DisplayServices.shared.canChange(display) else {
            return .failure(ProtocolError(.unsupported, "This Mac has no screen whose brightness Conduit can set."))
        }
        // Never fully dark: a screen at zero looks like a Mac that is off.
        DisplayServices.shared.set(display, Float(min(max(level, 1), 100)) / 100)
        return .success(read())
    }

    /// The phone's volume keys: one step of sixteen, as the Mac's own keys.
    static func step(up: Bool) {
        guard let current = volume() else { return }
        let next = min(max(((current * 16).rounded() + (up ? 1 : -1)) / 16, 0), 1)
        setVolume(next)
        if up, muted() == true { setMuted(false) }
    }

    private static func percent(_ value: Float) -> Int { Int((value * 100).rounded()) }

    // MARK: - Core Audio

    private static func defaultOutput() -> AudioDeviceID? {
        var device = AudioDeviceID(0)
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        var address = AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDefaultOutputDevice,
                                                 mScope: kAudioObjectPropertyScopeGlobal,
                                                 mElement: kAudioObjectPropertyElementMain)
        let status = AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &address, 0, nil, &size, &device)
        return status == noErr && device != 0 ? device : nil
    }

    private static func outputAddress(_ selector: AudioObjectPropertySelector) -> AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioDevicePropertyScopeOutput,
                                   mElement: kAudioObjectPropertyElementMain)
    }

    /// 0–1, or nil when the output has no main volume that can be set.
    private static func volume() -> Float? {
        guard let device = defaultOutput() else { return nil }
        var address = outputAddress(kAudioHardwareServiceDeviceProperty_VirtualMainVolume)
        var settable = DarwinBoolean(false)
        guard AudioObjectHasProperty(device, &address),
              AudioObjectIsPropertySettable(device, &address, &settable) == noErr, settable.boolValue
        else { return nil }
        var value = Float32(0)
        var size = UInt32(MemoryLayout<Float32>.size)
        guard AudioObjectGetPropertyData(device, &address, 0, nil, &size, &value) == noErr else { return nil }
        return value
    }

    private static func setVolume(_ value: Float) {
        guard let device = defaultOutput() else { return }
        var address = outputAddress(kAudioHardwareServiceDeviceProperty_VirtualMainVolume)
        var level = Float32(value)
        AudioObjectSetPropertyData(device, &address, 0, nil, UInt32(MemoryLayout<Float32>.size), &level)
    }

    private static func muted() -> Bool? {
        guard let device = defaultOutput() else { return nil }
        var address = outputAddress(kAudioDevicePropertyMute)
        guard AudioObjectHasProperty(device, &address) else { return nil }
        var value = UInt32(0)
        var size = UInt32(MemoryLayout<UInt32>.size)
        guard AudioObjectGetPropertyData(device, &address, 0, nil, &size, &value) == noErr else { return nil }
        return value != 0
    }

    private static func setMuted(_ muted: Bool) {
        guard let device = defaultOutput() else { return }
        var address = outputAddress(kAudioDevicePropertyMute)
        var value = UInt32(muted ? 1 : 0)
        AudioObjectSetPropertyData(device, &address, 0, nil, UInt32(MemoryLayout<UInt32>.size), &value)
    }

    // MARK: - Brightness

    private static func builtInDisplay() -> CGDirectDisplayID? {
        var count = UInt32(0)
        guard CGGetOnlineDisplayList(0, nil, &count) == .success, count > 0 else { return nil }
        var displays = [CGDirectDisplayID](repeating: 0, count: Int(count))
        guard CGGetOnlineDisplayList(count, &displays, &count) == .success else { return nil }
        return displays.first { CGDisplayIsBuiltin($0) != 0 }
    }

    /// 0–1 for the built-in display, nil without one Conduit can change.
    private static func brightness() -> Float? {
        guard let display = builtInDisplay(), DisplayServices.shared.canChange(display) else { return nil }
        return DisplayServices.shared.get(display)
    }

    /// The private framework, looked up once at run time so a macOS without
    /// it simply has no brightness control rather than failing to launch.
    private final class DisplayServices: @unchecked Sendable {
        static let shared = DisplayServices()

        private typealias Get = @convention(c) (UInt32, UnsafeMutablePointer<Float>) -> Int32
        private typealias Set = @convention(c) (UInt32, Float) -> Int32
        private typealias Can = @convention(c) (UInt32) -> Bool

        private let getFunction: Get?
        private let setFunction: Set?
        private let canFunction: Can?

        private init() {
            let handle = dlopen("/System/Library/PrivateFrameworks/DisplayServices.framework/DisplayServices", RTLD_LAZY)
            getFunction = handle.flatMap { dlsym($0, "DisplayServicesGetBrightness") }.map { unsafeBitCast($0, to: Get.self) }
            setFunction = handle.flatMap { dlsym($0, "DisplayServicesSetBrightness") }.map { unsafeBitCast($0, to: Set.self) }
            canFunction = handle.flatMap { dlsym($0, "DisplayServicesCanChangeBrightness") }.map { unsafeBitCast($0, to: Can.self) }
        }

        func canChange(_ display: CGDirectDisplayID) -> Bool {
            getFunction != nil && setFunction != nil && (canFunction?(display) ?? true)
        }

        func get(_ display: CGDirectDisplayID) -> Float? {
            var value = Float(0)
            guard let getFunction, getFunction(display, &value) == 0 else { return nil }
            return value
        }

        func set(_ display: CGDirectDisplayID, _ value: Float) {
            _ = setFunction?(display, value)
        }
    }
}
