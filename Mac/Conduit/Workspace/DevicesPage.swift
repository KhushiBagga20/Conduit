//
//  DevicesPage.swift
//  Conduit
//
//  Every phone this Mac knows: connected now, or remembered from before.
//

import ConduitDesign
import ConduitProtocol
import ConduitState
import SwiftUI

struct DevicesPage: View {
    @Environment(ConduitStore.self) private var store

    var body: some View {
        Group {
            if store.phones.isEmpty && store.link.phones.isEmpty {
                NoPhoneView(tools: store.tools)
            } else {
                Form {
                    ForEach(store.phones) { phone in
                        section(phone)
                        anywhereSection(phone)
                        hotspotSection(phone)
                        companionSection(phone)
                    }
                    linkSection
                }
                .formStyle(.grouped)
            }
        }
        .sheet(isPresented: Binding(
            get: { store.link.pairingRequest != nil },
            set: { if !$0 { store.commands?.rejectLinkPairing() } })) {
            if let request = store.link.pairingRequest {
                PairingSheet(request: request)
            }
        }
        .navigationTitle("Devices")
        .toolbar {
            ToolbarItem {
                Button { store.commands?.refreshPhones() } label: {
                    Label("Refresh", systemImage: "arrow.clockwise")
                }
                .help("Look for attached phones again")
            }
        }
    }

    /// Conduit Link: the channel to Conduit for Android, for everything that
    /// does not need developer options.
    @ViewBuilder
    private var linkSection: some View {
        Section {
            if store.link.phones.isEmpty {
                Text("No phones are linked yet.")
                    .foregroundStyle(.secondary)
            }
            ForEach(store.link.phones) { phone in
                LabeledContent {
                    Button("Unlink") { store.commands?.forgetLinkedPhone(id: phone.id) }
                } label: {
                    Text(phone.name)
                    HStack(spacing: 5) {
                        StatusDot(phone.isConnected ? .connected : .idle, size: 7)
                        Text(phone.isConnected ? "Connected" : "Last seen \(phone.lastSeen.formatted(.relative(presentation: .named)))")
                    }
                }
            }

            if !store.link.phones.isEmpty {
                LabeledContent {
                    Button("Ask Now") { store.commands?.requestPhoneHotspot() }
                        .disabled(store.link.hotspotRequest == .asking)
                } label: {
                    Text("Ask for the phone's hotspot")
                    Text(store.link.hotspotRequest.detail)
                }
                Toggle(isOn: Binding(
                    get: { store.preferences.askPhoneForHotspot },
                    set: { value in store.commands?.updatePreferences { $0.askPhoneForHotspot = value } })) {
                    Text("Ask automatically when this Mac goes offline")
                    Text("Over Bluetooth, at most once every ten minutes. The phone shows a notification to turn its hotspot on.")
                }
            }

            LabeledContent {
                if store.link.ringing != nil {
                    Button("Stop") { store.commands?.stopRinging() }
                }
            } label: {
                Text("Ring this Mac from the phone")
                Text(store.link.ringing.map { "\($0.phoneName) is ringing this Mac now." }
                    ?? "In Conduit for Android, tap Ring next to this Mac. It plays a sound here, at this Mac's own volume, until you stop it.")
            }

            LabeledContent {
                if store.link.isPairingOpen {
                    Button("Stop") { store.commands?.closeLinkPairing() }
                } else {
                    Button("Add Phone") { store.commands?.openLinkPairing() }
                        .disabled(!store.link.isListening)
                }
            } label: {
                Text("Add a phone")
                Text(linkStatus)
            }
        } header: {
            Text("Conduit Link")
        } footer: {
            Text("Links, files, notifications and calls travel over Conduit Link, which needs no developer options and works on any network you share — including the phone's hotspot. Mirroring keeps using adb.")
        }
    }

    private var linkStatus: String {
        guard store.link.isListening else { return "Conduit Link is not listening on this Mac." }
        if store.link.isPairingOpen { return "In Conduit for Android, choose Add Mac, then compare the six digits." }
        if !store.link.isAdvertising {
            return "Listening, but macOS is blocking the advert phones look for. Allow Conduit under Privacy & Security → Local Network."
        }
        return "Ready for phones on this network."
    }

    /// Reaching the phone from any network over Tailscale: both devices
    /// signed in to the same tailnet keep a way to each other, directly or
    /// through Tailscale's relays, and each has a MagicDNS name.
    @ViewBuilder
    private func anywhereSection(_ phone: PhoneDevice) -> some View {
        Section {
            LabeledContent {
                Text(store.link.tailnetAddress ?? "Not running")
                    .foregroundStyle(.secondary)
                    .textSelection(.enabled)
            } label: {
                Text("This Mac on Tailscale")
                Text(store.link.tailnetName
                     ?? (store.link.tailnetAddress == nil
                         ? "Install Tailscale on this Mac and the phone, signed in to the same account, and the phone reaches this Mac from any network."
                         : "The phone reaches this Mac here from any network."))
            }
            LabeledContent {
                HStack(spacing: 5) {
                    StatusDot(phone.isOverTailnet ? .connected : .idle, size: 7)
                    Text(phone.isOverTailnet ? "Connected over Tailscale" : (phone.tailnetAddress ?? "Not seen yet"))
                        .foregroundStyle(.secondary)
                }
            } label: {
                Text("The phone on Tailscale")
                Text(phone.tailnetAddress == nil
                     ? "Plug the phone in once with Tailscale on, so Conduit learns its address."
                     : "Mirroring and files reach it there whenever Wireless debugging is on.")
            }
        } header: {
            Text("From anywhere")
        }
    }

    /// Reaching the phone over its own hotspot, for when there is no Wi-Fi
    /// network to share.
    @ViewBuilder
    private func hotspotSection(_ phone: PhoneDevice) -> some View {
        Section {
            LabeledContent {
                if phone.hotspotArmed {
                    Button("Turn Off") { store.commands?.stopHotspotConnection(phoneID: phone.id) }
                } else if !phone.sharesWiFi {
                    // With Wi-Fi sharing, Wireless debugging already answers
                    // on the hotspot; adb's own port would only add exposure.
                    Button("Get Ready") { store.commands?.prepareHotspotConnection(phoneID: phone.id) }
                        .disabled(!phone.connection.isConnected)
                }
            } label: {
                Text("Connect over this phone's hotspot")
                Text(hotspotStatus(phone))
            }

            if phone.hotspotArmed && !phone.isOverHotspot {
                LabeledContent("Next") {
                    Text("Turn on the phone's hotspot, then join this Mac to it")
                        .foregroundStyle(.secondary)
                }
            }
        } header: {
            Text("Through the phone's hotspot")
        } footer: {
            Label("With Wi-Fi sharing on, the phone stays on its Wi-Fi while sharing it, and Conduit reaches it through the hotspot as it is. Without it, Android turns Wireless debugging off with Wi-Fi, so Get Ready opens adb's own port instead: while it is on, the phone accepts adb connections on port \(String(HotspotAccess.port)) over every network it joins, until you turn it off or restart the phone. A computer it has never allowed still has to be allowed on the phone.",
                  systemImage: "exclamationmark.shield")
        }
    }

    private func hotspotStatus(_ phone: PhoneDevice) -> String {
        if phone.isOverHotspot { return "Connected through the phone's hotspot" }
        if phone.sharesWiFi { return "Ready — Wi-Fi sharing keeps Wireless debugging on, so nothing needs opening" }
        if phone.hotspotArmed { return "Ready — the phone is listening on port \(String(HotspotAccess.port))" }
        return "Off. Wireless debugging needs a Wi-Fi network both devices are on."
    }

    /// On a Wi-Fi that keeps devices apart, the phone's hotspot is the way
    /// round it.
    private func needsHotspot(_ phone: PhoneDevice) -> Bool {
        guard !phone.isOverHotspot else { return false }
        switch phone.wifi {
        case .keptApart, .unreachable: return true
        default: return false
        }
    }

    private func hotspotSteps(_ phone: PhoneDevice) -> String {
        let steps = "Turn Mobile Hotspot on — this button puts the switch on the phone's screen — then join this Mac to it from the Wi-Fi menu. Conduit connects by itself."
        if phone.sharesWiFi {
            return steps + " Wi-Fi sharing is on, so the phone stays on this Wi-Fi and the Mac keeps using its internet, not mobile data."
        }
        return steps + " If the phone can share its Wi-Fi through the hotspot (Samsung calls it Wi-Fi sharing), turn that on: the Mac keeps this Wi-Fi's internet and nothing else is needed. Otherwise choose Get Ready, below, while the phone is plugged in."
    }

    @ViewBuilder
    private func companionSection(_ phone: PhoneDevice) -> some View {
        Section {
            switch phone.companionApp {
            case .unknown:
                LabeledContent("Conduit for Android", value: phone.connection.isConnected ? "Checking…" : "—")
            case .notInstalled:
                LabeledContent {
                    Text("Not installed").foregroundStyle(.secondary)
                } label: {
                    Text("Conduit for Android")
                    Text("Install it on the phone to keep Wireless debugging on from the phone itself.")
                }
            case .installed(let canManageSettings):
                LabeledContent {
                    if canManageSettings {
                        Label("Allowed", systemImage: "checkmark.circle.fill")
                            .foregroundStyle(StatusTone.connected.color)
                    } else {
                        Button("Allow") { store.commands?.allowCompanionSettingsControl(phoneID: phone.id) }
                            .disabled(!phone.connection.isConnected)
                    }
                } label: {
                    Text("Wireless debugging control")
                    Text("Lets Conduit for Android turn Wireless debugging on and keep the phone awake while charging, so wireless mirroring stays reachable.")
                }
            }
        } header: {
            Text("Conduit for Android")
        }
    }

    private func section(_ phone: PhoneDevice) -> some View {
        Section {
            HStack(spacing: 12) {
                DeviceIcon(tone: phone.statusTone, size: 40)
                PhoneTitle(phone: phone)
                Spacer()
                if store.activePhoneID == phone.id {
                    Text("In Use")
                        .font(.callout)
                        .foregroundStyle(.secondary)
                } else if phone.connection.isConnected {
                    Button("Use This Phone") { store.commands?.selectPhone(phone.id) }
                }
            }
            .padding(.vertical, 4)

            LabeledContent("Connected over", value: phone.connection.isConnected ? phone.transportSummary : "—")
            LabeledContent {
                HStack(spacing: 5) {
                    StatusDot(phone.wifi.tone, size: 7)
                    Text(phone.wifi.shortText)
                }
            } label: {
                Text("Without the cable")
                if let detail = phone.wifi.detail(keepsConnected: store.preferences.autoConnectWireless) {
                    Text(detail)
                }
            }
            if needsHotspot(phone) {
                LabeledContent {
                    Button("Open Hotspot Settings") { store.commands?.openPhoneHotspotSettings(phoneID: phone.id) }
                } label: {
                    Text("Use the phone's hotspot")
                    Text(hotspotSteps(phone))
                }
            }
            LabeledContent("Model", value: phone.modelText)
            LabeledContent("Software", value: phone.androidVersionText)
            if !phone.connection.isConnected, let lastSeen = phone.lastSeen {
                LabeledContent("Last seen", value: lastSeen.formatted(.relative(presentation: .named)))
            }
            Toggle(isOn: Binding(
                get: { phone.isPreferred },
                set: { store.commands?.setPreferredPhone($0 ? phone.id : nil) })) {
                Text("Preferred phone")
                Text("Conduit uses this phone first when more than one is connected.")
            }
        }
    }
}
