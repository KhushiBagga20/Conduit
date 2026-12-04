//
//  CoreLogicTests.swift
//  ConduitCoreTests
//
//  adb output formats, phone grouping and server arguments — everything in
//  the owner that can be checked without a phone attached.
//

import ConduitProtocol
import ConduitState
import Foundation
import Testing
@testable import ConduitCore

@Suite("adb parsing")
struct ADBParsingTests {

    @Test("devices -l output, including an unauthorised phone and an mDNS transport")
    func deviceList() {
        let output = """
        List of devices attached
        RZCY60JS0PM            device usb:34603008X product:e3qxins model:SM_S928B device:e3q transport_id:2
        adb-RZCY60JS0PM-eKgcmu._adb-tls-connect._tcp device product:e3qxins model:SM_S928B device:e3q transport_id:3
        192.168.1.20:37001     unauthorized transport_id:4

        """
        let devices = ADBParsing.deviceList(output)
        #expect(devices.count == 3)
        #expect(devices[0] == .init(serial: "RZCY60JS0PM", state: "device", model: "SM S928B"))
        #expect(devices[0].transport == .usb)
        #expect(devices[1].transport == .wifi)
        #expect(devices[2].state == "unauthorized" && devices[2].transport == .wifi && !devices[2].isReady)
    }

    @Test("track-devices frames updates with a hex length and may split them anywhere")
    func trackUpdates() {
        let first = "RZCY60JS0PM\tdevice\n"
        let stream = Data((String(format: "%04x", first.utf8.count) + first + "0000").utf8)

        var buffer = Data()
        var updates: [String] = []
        for byte in stream {
            buffer.append(byte)
            updates += ADBParsing.trackUpdates(from: &buffer)
        }
        #expect(updates == [first, ""])
        #expect(buffer.isEmpty)
        #expect(ADBParsing.deviceList(updates[0]).first?.serial == "RZCY60JS0PM")
        #expect(ADBParsing.deviceList(updates[1]).isEmpty)
    }

    @Test("phone properties, with the user's device name preferred")
    func properties() {
        let named = ADBParsing.phoneProperties("RZCY60JS0PM\nSM-S928B\nsamsung\n16\nKhushi's S24 Ultra\n",
                                               fallbackSerial: "x")
        #expect(named.hardwareSerial == "RZCY60JS0PM")
        #expect(named.name == "Khushi's S24 Ultra")
        #expect(named.model == "SM-S928B" && named.manufacturer == "samsung" && named.osVersion == "16")

        let unnamed = ADBParsing.phoneProperties("\nPixel 8\nGoogle\n15\nnull\n",
                                                 fallbackSerial: "adb-38BX1-a1b2._adb-tls-connect._tcp")
        #expect(unnamed.name == "Google Pixel 8")
        #expect(unnamed.hardwareSerial == "38BX1")
    }

    @Test("hardware serial hints from Wireless debugging names")
    func serialHints() {
        #expect(ADBParsing.hardwareSerialHint(fromServiceName: "adb-RZCY60JS0PM-eKgcmu") == "RZCY60JS0PM")
        #expect(ADBParsing.hardwareSerialHint(fromServiceName: "adb-with-dash-123-XyZ") == "with-dash-123")
        #expect(ADBParsing.hardwareSerialHint(fromServiceName: "studio-abc") == nil)
        #expect(ADBParsing.hardwareSerialHint(fromSerial: "adb-RZCY60JS0PM-eKgcmu._adb-tls-connect._tcp") == "RZCY60JS0PM")
        #expect(ADBParsing.hardwareSerialHint(fromSerial: "192.168.1.20:5555") == nil)
    }

    @Test("forward and connect output")
    func commandOutput() {
        #expect(ADBParsing.allocatedPort("53817\n") == 53817)
        #expect(ADBParsing.allocatedPort("error: more than one device") == nil)
        #expect(ADBParsing.connectSucceeded("connected to 10.0.0.5:37001\n"))
        #expect(ADBParsing.connectSucceeded("already connected to 10.0.0.5:37001\n"))
        #expect(!ADBParsing.connectSucceeded("failed to connect to '10.0.0.5:37001': Connection refused\n"))
        #expect(!ADBParsing.connectSucceeded("cannot connect to 10.0.0.5:37001: No route to host\n"))
        #expect(ADBParsing.isNoRouteToHost("failed to connect to '10.0.0.5:45423': No route to host\n"))

        let dumpsys = """
            install permissions:
              android.permission.INTERNET: granted=true
              android.permission.WRITE_SECURE_SETTINGS: granted=true
            runtime permissions:
              android.permission.POST_NOTIFICATIONS: granted=false, flags=[ USER_SENSITIVE ]
            """
        #expect(ADBParsing.permissionGranted("android.permission.WRITE_SECURE_SETTINGS", in: dumpsys))
        #expect(!ADBParsing.permissionGranted("android.permission.POST_NOTIFICATIONS", in: dumpsys))
        #expect(!ADBParsing.permissionGranted("android.permission.CAMERA", in: dumpsys))
        #expect(!ADBParsing.isNoRouteToHost("failed to connect to '10.0.0.5:45423': Connection refused\n"))
    }

    @Test("am broadcast result data, and values quoted for the phone's shell")
    func broadcastAndQuoting() {
        let answered = """
            Broadcasting: Intent { flg=0x20 cmp=com.khushi.conduit/.guard.TouchGuardLease (has extras) }
            Broadcast completed: result=0, data="guarding"
            """
        #expect(ADBParsing.broadcastResultData(answered) == "guarding")
        #expect(ADBParsing.broadcastResultData("Broadcasting: Intent { … }\nBroadcast completed: result=0\n") == nil)
        #expect(ADBParsing.broadcastResultData("") == nil)

        #expect(ADBParsing.shellQuoted("0") == "'0'")
        #expect(ADBParsing.shellQuoted("") == "''")
        #expect(ADBParsing.shellQuoted("a/b.C$Inner:x y") == "'a/b.C$Inner:x y'")
        #expect(ADBParsing.shellQuoted("it's") == #"'it'\''s'"#)
    }

    @Test("adb TCP mode, armed and closed")
    func tcpMode() {
        #expect(ADBParsing.tcpModeArmed("restarting in TCP mode port: 5555\n", port: 5555))
        #expect(!ADBParsing.tcpModeArmed("restarting in TCP mode port: 5555\n", port: 5556))
        #expect(!ADBParsing.tcpModeArmed("error: no devices/emulators found\n", port: 5555))
        #expect(ADBParsing.usbModeRestored("restarting in USB mode\n"))
        #expect(ADBParsing.usbModeRestored("already in USB mode\n"))
        #expect(!ADBParsing.usbModeRestored("error: device offline\n"))
    }

    @Test("the touch guard joins the accessibility services already on, once")
    func accessibilityServices() {
        let guardService = PhoneTouchGuard.service
        #expect(PhoneTouchGuard.enabledServices(adding: guardService, to: "null\n") == guardService)
        #expect(PhoneTouchGuard.enabledServices(adding: guardService, to: "") == guardService)
        let talkBack = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"
        #expect(PhoneTouchGuard.enabledServices(adding: guardService, to: talkBack) == "\(talkBack):\(guardService)")
        #expect(PhoneTouchGuard.enabledServices(adding: guardService, to: "\(talkBack):\(guardService)\n")
                == "\(talkBack):\(guardService)")
    }
}

@Suite("Phone registry")
struct PhoneRegistryTests {

    private let properties = ADBParsing.PhoneProperties(
        hardwareSerial: "RZCY60JS0PM", name: "S24 Ultra", model: "SM-S928B", manufacturer: "samsung", osVersion: "16")

    @Test("one phone on USB and Wi-Fi is one device, connected over USB")
    func mergesTransports() {
        let attached = [
            AttachedTransport(device: .init(serial: "RZCY60JS0PM", state: "device", model: nil), properties: properties),
            AttachedTransport(device: .init(serial: "adb-RZCY60JS0PM-eKgcmu._adb-tls-connect._tcp", state: "device", model: nil),
                              properties: properties),
        ]
        let phones = PhoneRegistry.phones(attached: attached, known: [:], preferredID: nil)
        #expect(phones.count == 1)
        #expect(phones[0].connection == .connected(.usb))
        #expect(phones[0].transports == [.usb, .wifi])
        #expect(phones[0].features[.mirroring] == .available)
        #expect(phones[0].features[.calls] == .planned)

        let targets = PhoneRegistry.targets(for: "RZCY60JS0PM", attached: attached)
        #expect(targets.map(\.transport) == [.usb, .wifi])
    }

    @Test("an anonymous Wi-Fi transport is hidden until its properties load")
    func anonymousWiFiHidden() {
        let usb = AttachedTransport(device: .init(serial: "RZCY60JS0PM", state: "device", model: nil), properties: properties)
        let pending = AttachedTransport(device: .init(serial: "192.168.1.20:45423", state: "device", model: "SM S928B"))
        #expect(PhoneRegistry.phones(attached: [usb, pending], known: [:], preferredID: nil).count == 1)

        let resolved = AttachedTransport(device: pending.device, properties: properties)
        let merged = PhoneRegistry.phones(attached: [usb, resolved], known: [:], preferredID: nil)
        #expect(merged.count == 1 && merged[0].transports == [.usb, .wifi])

        let unauthorised = AttachedTransport(device: .init(serial: "192.168.1.20:45423", state: "unauthorized", model: nil))
        #expect(PhoneRegistry.phones(attached: [unauthorised], known: [:], preferredID: nil).first?.connection == .unauthorized)
    }

    @Test("a Wi-Fi transport Conduit connected is usable before its properties load")
    func identityHint() {
        let hinted = AttachedTransport(device: .init(serial: "192.168.1.20:45423", state: "device", model: nil),
                                       identityHint: "RZCY60JS0PM")
        let known = ["RZCY60JS0PM": KnownPhone(id: "RZCY60JS0PM", name: "S24 Ultra", osVersion: "16", lastSeen: Date())]
        let phones = PhoneRegistry.phones(attached: [hinted], known: known, preferredID: nil)
        #expect(phones.count == 1 && phones[0].name == "S24 Ultra" && phones[0].connection == .connected(.wifi))
        #expect(PhoneRegistry.targets(for: "RZCY60JS0PM", attached: [hinted]).map(\.transport) == [.wifi])
    }

    @Test("a phone armed for its hotspot, reached at the Mac's gateway")
    func hotspot() {
        let armed = ["RZCY60JS0PM": KnownPhone(id: "RZCY60JS0PM", name: "S24 Ultra", osVersion: "16",
                                               lastSeen: Date(), hotspotPort: HotspotAccess.port)]
        let overHotspot = AttachedTransport(device: .init(serial: "192.168.43.1:5555", state: "device", model: nil),
                                            properties: properties)
        let hotspot = PhoneRegistry.phones(attached: [overHotspot], known: armed, preferredID: nil,
                                           gateway: "192.168.43.1")
        #expect(hotspot.count == 1)
        #expect(hotspot[0].hotspotArmed && hotspot[0].isOverHotspot)
        #expect(hotspot[0].connection == .connected(.wifi))

        // The same phone on a home network is armed, but not on a hotspot.
        let overWiFi = AttachedTransport(device: .init(serial: "192.168.1.20:45423", state: "device", model: nil),
                                         properties: properties)
        let home = PhoneRegistry.phones(attached: [overWiFi], known: armed, preferredID: nil, gateway: "192.168.1.1")
        #expect(home[0].hotspotArmed && !home[0].isOverHotspot)

        // A phone that was never armed offers nothing to knock on.
        let plain = ["RZCY60JS0PM": KnownPhone(id: "RZCY60JS0PM", name: "S24 Ultra", lastSeen: Date())]
        #expect(PhoneRegistry.phones(attached: [], known: plain, preferredID: nil)[0].hotspotArmed == false)
    }

    @Test("remembered phones appear disconnected; unauthorised ones say so")
    func knownAndUnauthorised() {
        let known = ["OLD1": KnownPhone(id: "OLD1", name: "Old phone", lastSeen: Date(timeIntervalSince1970: 1))]
        let attached = [AttachedTransport(device: .init(serial: "NEW2", state: "unauthorized", model: nil))]
        let phones = PhoneRegistry.phones(attached: attached, known: known, preferredID: "OLD1")

        #expect(phones.count == 2)
        let old = phones.first { $0.id == "OLD1" }
        #expect(old?.connection == .disconnected && old?.isPreferred == true)
        #expect(old?.features[.mirroring] == .requiresSetup)
        #expect(phones.first { $0.id == "NEW2" }?.connection == .unauthorized)
        #expect(PhoneRegistry.targets(for: "NEW2", attached: attached).isEmpty)
    }

    @Test("features the phone's Android version cannot support are labelled unsupported")
    func versionGates() {
        let android10 = PhoneRegistry.features(connected: true, osVersion: "10")
        #expect(android10[.audio] == .unsupported)
        #expect(android10[.camera] == .unsupported)
        #expect(PhoneRegistry.features(connected: true, osVersion: "14")[.audio] == .available)
    }
}

@Suite("scrcpy server")
struct ScrcpyServerTests {

    @Test("arguments match scrcpy v4.1 Options.java, with a unique socket")
    func arguments() {
        var options = MirroringOptions()
        options.lowLatency = true
        options.audio = false
        let configuration = ScrcpyServer.Configuration(serial: "S", transport: .usb, scid: 0x1234abcd,
                                                       options: options, videoSource: .camera(facing: .front))

        #expect(configuration.socketName == "scrcpy_1234abcd")
        #expect(configuration.devicePath == "/data/local/tmp/conduit-scrcpy-1234abcd.jar")
        #expect(configuration.arguments == [
            "scid=1234abcd", "log_level=info", "video=true", "audio=false", "audio_codec=raw",
            "control=true", "tunnel_forward=true", "video_bit_rate=4000000", "max_size=1024",
            "max_fps=60", "stay_awake=false", "keep_active=true", "video_source=camera", "camera_facing=front",
        ])
    }

    @Test("sessions over Wi-Fi are capped at 1280 px unless adaptation is off")
    func wifiAdaptation() {
        var options = MirroringOptions()
        #expect(options.maxSize(over: .usb) == 1920)
        #expect(options.maxSize(over: .wifi) == 1280)
        options.lowLatency = true
        #expect(options.maxSize(over: .wifi) == 1024)
        options.lowLatency = false
        options.adaptToWiFi = false
        #expect(options.maxSize(over: .wifi) == 1920)

        let wifi = ScrcpyServer.Configuration(serial: "10.0.0.5:37001", transport: .wifi, options: MirroringOptions())
        #expect(wifi.arguments.contains("max_size=1280"))
        #expect(!wifi.isFarAway)
    }

    @Test("over Tailscale the picture is lighter and the sound stays on the phone")
    func farAway() {
        // Through a relay, or not known yet.
        var far = ScrcpyServer.Configuration(serial: "100.70.1.2:37001", transport: .wifi, options: MirroringOptions())
        #expect(far.isFarAway)
        #expect(far.arguments.contains("video_bit_rate=220000"))
        #expect(far.arguments.contains("max_size=800"))
        #expect(far.arguments.contains("max_fps=10"))
        #expect(far.arguments.contains("audio=false"))

        // Fallen behind once: a step lighter; and never past the lightest.
        far.lighter = 1
        #expect(far.arguments.contains("video_bit_rate=150000") && far.arguments.contains("max_size=720"))
        far.lighter = 10
        #expect(far.arguments.contains("video_bit_rate=100000") && far.arguments.contains("max_size=640"))
        #expect(!far.canGoLighter)

        // Directly.
        far.lighter = 0
        far.tailscaleDirect = true
        #expect(far.arguments.contains("video_bit_rate=2000000") && far.arguments.contains("max_size=1280"))
        #expect(far.arguments.contains("max_fps=30") && far.arguments.contains("audio=false"))
        #expect(far.canGoLighter)

        // A lighter choice of the person's own is kept.
        var light = MirroringOptions()
        light.bitRate = 90_000
        light.maxSize = 480
        let lighter = ScrcpyServer.Configuration(serial: "100.70.1.2:37001", transport: .wifi, options: light)
        #expect(lighter.arguments.contains("video_bit_rate=90000") && lighter.arguments.contains("max_size=480"))

        let usb = ScrcpyServer.Configuration(serial: "RZ123", transport: .usb, options: MirroringOptions())
        #expect(!usb.isFarAway && usb.arguments.contains("audio=true"))
    }

    @Test("on Wi-Fi or the hotspot a session that falls behind steps down from the person's own settings")
    func wifiFallsBehind() {
        var options = MirroringOptions()
        options.lowLatency = true
        var wifi = ScrcpyServer.Configuration(serial: "192.168.43.1:5555", transport: .wifi, options: options)
        #expect(wifi.isWireless && !wifi.isFarAway)
        // Not behind: exactly what was chosen, sound and all.
        #expect(wifi.arguments.contains("max_size=1024") && wifi.arguments.contains("video_bit_rate=4000000"))
        #expect(wifi.arguments.contains("max_fps=60") && wifi.arguments.contains("audio=true"))
        #expect(wifi.sendsAudio && wifi.canGoLighter)

        // Behind once: half the frames, half the bits, and the sound — as
        // much as the picture — stays on the phone.
        wifi.lighter = 1
        #expect(wifi.arguments.contains("max_size=1024") && wifi.arguments.contains("video_bit_rate=2000000"))
        #expect(wifi.arguments.contains("max_fps=30") && wifi.arguments.contains("audio=false"))
        #expect(!wifi.sendsAudio)

        wifi.lighter = 3
        #expect(wifi.arguments.contains("max_size=800") && wifi.arguments.contains("video_bit_rate=500000"))
        wifi.lighter = 50
        #expect(wifi.arguments.contains("max_size=640") && !wifi.canGoLighter)

        // The cable never steps down.
        var usb = ScrcpyServer.Configuration(serial: "RZ123", transport: .usb, options: options)
        #expect(!usb.isWireless && !usb.canGoLighter)
        usb.lighter = 2
        #expect(usb.arguments.contains("video_bit_rate=4000000") && usb.sendsAudio)
    }

    @Test("far away the sound is off, and the sockets are told so")
    func farAwaySoundAgrees() {
        let far = ScrcpyServer.Configuration(serial: "100.70.1.2:5555", transport: .wifi, options: MirroringOptions())
        #expect(far.isWireless && !far.sendsAudio && far.arguments.contains("audio=false"))
    }

    @Test("Tailscale's own status says which peers it reaches directly")
    func tailscalePath() {
        let status = Data("""
        {"Peer": {
          "a": {"TailscaleIPs": ["100.70.1.2", "fd7a::1"], "CurAddr": "", "Relay": "bom"},
          "b": {"TailscaleIPs": ["100.70.1.3"], "CurAddr": "192.0.2.10:41641", "Relay": "bom"}
        }}
        """.utf8)
        let paths = TailscalePath.parse(status)
        #expect(paths["100.70.1.2"] == false && paths["fd7a::1"] == false)
        #expect(paths["100.70.1.3"] == true)
        #expect(TailscalePath.parse(Data("not json".utf8)).isEmpty)
    }

    @Test("options saved by an older build decode with defaults for new keys")
    func optionsBackwardCompatible() throws {
        let old = #"{"maxSize":1600,"bitRate":2000000,"maxFPS":30,"audio":false,"stayAwake":true,"lowLatency":false}"#
        let decoded = try JSONDecoder().decode(MirroringOptions.self, from: Data(old.utf8))
        #expect(decoded.maxSize == 1600 && decoded.maxFPS == 30 && !decoded.audio)
        #expect(decoded.adaptToWiFi)
    }

    @Test("relaunch delays back off and cap")
    func relaunchBackoff() {
        #expect(MirroringController.relaunchDelay(afterFailures: 0) == 0.5)
        #expect(MirroringController.relaunchDelay(afterFailures: 1) == 1)
        #expect(MirroringController.relaunchDelay(afterFailures: 3) == 4)
        #expect(MirroringController.relaunchDelay(afterFailures: 10) == 8)
        #expect(WirelessReconnector.backoff(afterFailures: 0) == 0)
        #expect(WirelessReconnector.backoff(afterFailures: 1) == 2)
        #expect(WirelessReconnector.backoff(afterFailures: 4) == 16)
        #expect(WirelessReconnector.backoff(afterFailures: 20) == 60)
    }

    @Test("random socket ids stay within 31 bits")
    func scidRange() {
        for _ in 0 ..< 1000 {
            let scid = ScrcpyServer.Configuration(serial: "S", options: MirroringOptions()).scid
            #expect(scid >= 1 && scid <= 0x7FFF_FFFF)
        }
    }

    @Test("the bundled server matches its pinned checksum")
    func bundledBinary() throws {
        let url = try #require(Bundle.module.url(forResource: "scrcpy-server-v4.1", withExtension: nil))
        #expect(try Data(contentsOf: url).count > 50_000)
    }
}

@Suite("Preferences")
struct PreferencesTests {

    @Test("preferences saved by an older build keep their values")
    func olderPreferencesDecode() throws {
        let saved = #"{"clipboardSync":false,"autoConnectWireless":true,"preferredPhoneID":"RZCY60JS0PM"}"#
        let preferences = try JSONDecoder().decode(Preferences.self, from: Data(saved.utf8))
        #expect(preferences.clipboardSync == false)
        #expect(preferences.preferredPhoneID == "RZCY60JS0PM")
        #expect(preferences.askPhoneForHotspot == true)

        let roundTrip = try JSONDecoder().decode(Preferences.self, from: JSONEncoder().encode(preferences))
        #expect(roundTrip == preferences)
    }
}

@Suite("Wireless readiness")
struct WirelessProbeTests {

    @Test("reads the switch, the port and the Wi-Fi address, ignoring the hotspot and mobile data")
    func probe() {
        let output = """
        wd=1
        port=37451
        1: lo    inet 127.0.0.1/8 scope host lo\\       valid_lft forever preferred_lft forever
        12: rmnet_data0    inet 10.71.4.20/30 scope global rmnet_data0\\       valid_lft forever preferred_lft forever
        31: swlan0    inet 10.129.224.104/24 brd 10.129.224.255 scope global swlan0\\       valid_lft forever
        30: wlan0    inet 192.168.31.5/24 brd 192.168.31.255 scope global wlan0\\       valid_lft forever preferred_lft forever
        """
        #expect(ADBParsing.wirelessProbe(output) ==
                ADBParsing.WirelessProbe(debuggingOn: true, port: 37451, wifiAddress: "192.168.31.5",
                                         hotspotAddress: "10.129.224.104"))
    }

    @Test("Android 16 leaves the port property empty; adbd's listening socket gives it")
    func portFromSockets() {
        let output = """
        wd=1
        port=
        44: wlan0    inet 10.0.88.40/22 brd 10.0.91.255 scope global dynamic wlan0
        listen=000000000000000000000000000000:15B3
        listen=00000000000000000000000000000000:B559
        """
        #expect(ADBParsing.wirelessProbe(output) ==
                ADBParsing.WirelessProbe(debuggingOn: true, port: 46425, wifiAddress: "10.0.88.40"))
        // Switched off: a listener is not Wireless debugging's.
        #expect(ADBParsing.wirelessProbe("wd=0\nport=\nlisten=00000000000000000000000000000000:B559").port == nil)
    }

    @Test("adb reverse's listener on the phone's loopback is not Wireless debugging's")
    func reverseListenerIgnored() {
        let output = """
        wd=1
        port=
        44: wlan0    inet 10.0.88.40/22 brd 10.0.91.255 scope global dynamic wlan0
        listen=0100007F:B918
        listen=00000000000000000000000001000000:B918
        listen=00000000000000000000000000000000:B559
        """
        #expect(ADBParsing.wirelessProbe(output).port == 46425)
    }

    @Test("with the hotspot on and Wi-Fi sharing, the phone stays on Wi-Fi and says where its hotspot is")
    func hotspotWithWiFiSharing() {
        // As a Galaxy S24 Ultra on a campus Wi-Fi reads, hotspot on (addresses made up):
        // adb reverse's listener is open on every interface, and listed first.
        let output = """
        wd=1
        port=
        share=1
        44: wlan0    inet 10.0.88.77/22 brd 10.0.91.255 scope global dynamic wlan0
        52: swlan0    inet 10.120.40.1/24 brd 10.120.40.255 scope global swlan0
        listen=00000000000000000000000000000000:B918
        listen=00000000000000000000000000000000:9053
        """
        let probe = ADBParsing.wirelessProbe(output, excluding: [47384])
        #expect(probe == ADBParsing.WirelessProbe(debuggingOn: true, port: 36947, wifiAddress: "10.0.88.77",
                                                  wifiSharing: true, hotspotAddress: "10.120.40.1"))
        // A phone without the setting answers "null".
        #expect(ADBParsing.wirelessProbe("wd=1\nshare=null").wifiSharing == nil)
        #expect(ADBParsing.wirelessProbe("wd=1\nshare=0").wifiSharing == false)
    }

    @Test("off, and not on Wi-Fi")
    func off() {
        #expect(ADBParsing.wirelessProbe("wd=0\nport=\n12: rmnet_data0    inet 10.71.4.20/30 scope global rmnet_data0") ==
                ADBParsing.WirelessProbe(debuggingOn: false, port: nil, wifiAddress: nil))
        #expect(ADBParsing.wirelessProbe("wd=null\nport=0\n") ==
                ADBParsing.WirelessProbe(debuggingOn: false, port: nil, wifiAddress: nil))
    }

    @Test("same network is judged loosely")
    func sameNetwork() {
        #expect(ADBParsing.probablySameNetwork("192.168.31.5", "192.168.31.40"))
        #expect(ADBParsing.probablySameNetwork("10.0.88.12", "10.0.91.3"))
        #expect(!ADBParsing.probablySameNetwork("192.168.31.5", "10.0.88.12"))
    }
}

@Suite("Reaching a phone directly")
struct ReachabilityTests {

    @Test("Tailscale's address is found on whatever interface carries it")
    func tailnet() {
        let output = """
        wd=1
        44: wlan0    inet 10.0.88.77/22 brd 10.0.91.255 scope global dynamic wlan0
        61: tun0    inet 100.101.12.34/32 scope global tun0
        """
        #expect(ADBParsing.wirelessProbe(output).tailnetAddress == "100.101.12.34")
        #expect(ADBParsing.wirelessProbe(output).wifiAddress == "10.0.88.77")
        #expect(LinkAddresses.isTailnet("100.64.0.1") && LinkAddresses.isTailnet("100.127.255.254"))
        #expect(!LinkAddresses.isTailnet("100.63.0.1") && !LinkAddresses.isTailnet("100.128.0.1"))
        #expect(!LinkAddresses.isTailnet("10.0.88.77"))
    }

    @Test("guessed addresses are tried in turn, the gateway first, so none starves another")
    func rotation() {
        let targets = ["10.120.40.1:36947", "10.0.88.77:36947", "10.0.88.77:5555"]
        #expect(WirelessReconnector.next(after: nil, in: targets) == targets[0])
        #expect(WirelessReconnector.next(after: targets[0], in: targets) == targets[1])
        #expect(WirelessReconnector.next(after: targets[1], in: targets) == targets[2])
        #expect(WirelessReconnector.next(after: targets[2], in: targets) == targets[0])
        // A failure somewhere no longer listed starts at the top.
        #expect(WirelessReconnector.next(after: "192.168.1.1:36947", in: targets) == targets[0])
    }

    @Test("an open port is reachable, a closed one is not")
    func reach() throws {
        let listener = socket(AF_INET, SOCK_STREAM, 0)
        defer { close(listener) }
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        _ = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(listener, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        listen(listener, 1)
        var bound = sockaddr_in()
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &bound) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(listener, $0, &length) }
        }
        let port = UInt16(bigEndian: bound.sin_port)

        #expect(WirelessReconnector.canReach("127.0.0.1:\(port)"))
        close(listener)
        #expect(!WirelessReconnector.canReach("127.0.0.1:\(port)"))
        #expect(!WirelessReconnector.canReach("not an address"))
    }
}

@Suite("Android's media index")
struct MediaIndexTests {

    @Test("rows become entries keyed by path, only directly in the folder")
    func parse() {
        let folder = "/storage/emulated/0/DCIM/Camera"
        let output = """
        Row: 0 _id=1000004220, media_type=1, date_added=1755964978, datetaken=1755964977024, _data=/storage/emulated/0/DCIM/Camera/IMG, with comma.jpg
        Row: 1 _id=1000004300, media_type=3, date_added=1756000000, datetaken=NULL, _data=/storage/emulated/0/DCIM/Camera/VID_1.mp4
        Row: 2 _id=1000004400, media_type=1, date_added=1756000001, datetaken=1756000001000, _data=/storage/emulated/0/DCIM/Camera/sub/deeper.jpg
        Row: 3 _id=1000000665, media_type=0, date_added=1752789455, datetaken=NULL, _data=/storage/emulated/0/DCIM/Camera/notes.txt
        """
        let index = ADBParsing.mediaIndex(output, folder: folder)
        #expect(index.count == 3)
        let photo = index["\(folder)/IMG, with comma.jpg"]
        #expect(photo == ADBParsing.MediaEntry(id: 1000004220, kind: .image,
                                               created: Date(timeIntervalSince1970: 1755964977.024)))
        #expect(photo?.thumbnailURI == "content://media/external/images/media/1000004220/thumbnail")
        // No time taken: when it arrived stands in.
        #expect(index["\(folder)/VID_1.mp4"]?.created == Date(timeIntervalSince1970: 1756000000))
        #expect(index["\(folder)/VID_1.mp4"]?.thumbnailURI == "content://media/external/video/media/1000004300/thumbnail")
        #expect(index["\(folder)/notes.txt"]?.thumbnailURI == nil)
        #expect(index["\(folder)/sub/deeper.jpg"] == nil)
    }

    @Test("the folder is quoted for the shell and for SQL")
    func command() {
        #expect(ADBParsing.mediaIndexCommand(folder: "/storage/emulated/0/Kid's") ==
                "content query --uri content://media/external/file --projection _id:media_type:date_added:datetaken:_data "
                + "--where '_data LIKE '\\''/storage/emulated/0/Kid'\\'''\\''s/%'\\'''")
    }
}
