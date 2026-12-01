//
//  MacLevelsTests.swift
//  ConduitCoreTests
//
//  This Mac's volume and brightness as the phone sees them. Nothing here
//  changes what the person hears or sees: the volume is set to what it
//  already is, and brightness is only read.
//

import ConduitProtocol
import Foundation
import Testing
@testable import ConduitCore

@Suite("This Mac's volume and brightness")
struct MacLevelsTests {

    @Test("levels read as 0–100, and only what this Mac has is sent")
    func read() {
        let levels = MacLevels.read()
        for value in [levels.volume, levels.brightness].compactMap({ $0 }) {
            #expect((0 ... 100).contains(value))
        }
        let payload = levels.payload
        #expect((payload["volume"] != nil) == (levels.volume != nil))
        #expect((payload["brightness"] != nil) == (levels.brightness != nil))
    }

    @Test("setting the volume to what it is answers with the levels")
    func volumeUnchanged() throws {
        let before = MacLevels.read()
        guard let volume = before.volume else { return }
        let after = try MacLevels.applyVolume(["level": .int(Int64(volume))]).get()
        // Exactly as it was — level and mute alike.
        #expect(after == before)
    }

    @Test("a request that says nothing is refused")
    func emptyRequests() {
        #expect(throws: ProtocolError.self) { try MacLevels.applyVolume([:]).get() }
        #expect(throws: ProtocolError.self) { try MacLevels.applyBrightness(nil).get() }
    }
}
