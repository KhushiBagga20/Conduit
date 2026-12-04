# Conduit

**Your Android, connected to your Mac.**

Conduit links an Android phone to a Mac the way Continuity links Apple
devices: see and control the phone's screen on the Mac and the Mac's screen
on the phone, set the Mac's volume and brightness from the phone, send
files, links and the clipboard both ways, and reach the Mac from any network
— from an Android app, a menu bar utility and a full Mac workspace that all
share one connection.

> **Status: early development.** What follows was seen working on a Galaxy
> S24 Ultra and a MacBook Pro unless it says otherwise.
> See the [roadmap](Documentation/Roadmap.md) and
> [measurements](Documentation/Measurements.md).

### What works today

**The phone on the Mac**

- Mirrors and controls the phone over USB, Wireless debugging or the phone's
  own hotspot, and carries on over Wi-Fi when the cable is pulled.
- Browses the phone's storage as a list or as icons with the phone's own
  photo and video thumbnails, sorted by name, size, date created or date
  modified; moves files and folders both ways over adb, byte for byte, as
  fast as adb's own tool; edits phone files in place from Mac apps.
  Dragging files out into Finder is built but not yet tried by hand.
- On a Wi-Fi that keeps devices apart — offices, campuses, hotels — says so,
  and connects through the phone's hotspot instead; with Samsung's Wi-Fi
  sharing on, the Mac keeps that Wi-Fi's internet through the phone.

**The Mac from the phone**

- Shows the Mac's screen on the phone, decoded in hardware: tap to click,
  hold to right-click or drag, two fingers to scroll, pinch to zoom, and the
  phone's keyboard to type. Showing is checked over the hotspot and over
  Tailscale; clicking and typing are built and need the Mac's Accessibility
  permission before they can be tried.
- Sets the Mac's volume, mute and screen brightness from sliders on the
  phone's Home. The phone's volume keys work as the Mac's while its screen
  or the trackpad is open (built, not yet pressed in anger).
- Sends files to the Mac from the share sheet or Home, each checked with
  SHA-256 (40 MB in about a second over USB), and links both ways; rings the
  Mac; asks for the phone's hotspot over Bluetooth.

**From anywhere**

- With [Tailscale](https://tailscale.com) on both, the phone reaches the Mac
  from any network — checked with the cable out on a campus Wi-Fi that keeps
  devices apart, through Tailscale's relay — and the Mac mirrors the phone
  from any network too: checked with the phone on mobile data. See *From
  anywhere*, below.

### Built, not yet seen working end to end

Phone notifications on the Mac (Android has not yet let a sideloaded
Conduit read notifications), the clipboard both ways without mirroring, and
the phone as a trackpad. Calls are next.

## One product, three interfaces

| | |
|---|---|
| **Conduit for Android** | Pairing, connection status, the Mac's screen, volume and brightness, phone-side features and permissions |
| **Conduit menu bar** | Status, quick actions and notifications — always available |
| **Conduit workspace** | The full Mac app: phone screen, trackpad, camera, calls, links, clipboard |

One phone, one connection, one shared device state. Closing the workspace
never disconnects the phone.

## Repository

```
Conduit/
├── Android/            Conduit for Android (Kotlin, Jetpack Compose)
├── Mac/                Conduit for Mac: menu bar + workspace (SwiftUI)
├── Shared/
│   ├── ConduitKit/     Swift package shared by the Mac interfaces
│   ├── Protocol/       Protocol specification and cross-platform test vectors
│   └── Design/         Design tokens for all three interfaces
├── CameraExtension/    Planned system camera extension
├── Documentation/      Architecture, roadmap, security, permissions
└── Scripts/            Development checks
```

Read [Documentation/Architecture.md](Documentation/Architecture.md) first, then
[Documentation/Development.md](Documentation/Development.md) to build and run.

## Requirements

| | |
|---|---|
| Mac | macOS 15.0 or later, Xcode 26 |
| Phone | Android 12 or later |
| Tools | `adb` (`brew install android-platform-tools`), JDK 17 for Android builds |

## Installing it

A build lives in Xcode's build folder, which macOS clears — Conduit vanishes
on the next restart. To keep it, copy the Release build into Applications
once:

```bash
cp -R ~/Library/Developer/Xcode/DerivedData/Conduit-*/Build/Products/Release/Conduit.app /Applications/
```

Conduit then opens from Spotlight like any app and lives in the menu bar. It
does not open at login yet. macOS privacy grants — Local Network, Screen &
System Audio Recording to show the Mac's screen on the phone, and
Accessibility for the phone to click and type on the Mac — belong to the
copy that asked for them, so grant them again after moving it.

## From anywhere

Conduit Link — files, links, volume and brightness, the Mac's screen on the
phone — normally runs over the Wi-Fi both devices share. To use it from any
network, put both on the same [Tailscale](https://tailscale.com) tailnet:

1. Install Tailscale on the Mac (`brew install --cask tailscale-app`, or the
   Mac App Store) and on the phone (Play Store), and sign in to **the same
   account** on both.
2. Open Conduit on both while they can reach each other once — on the same
   Wi-Fi, the phone's hotspot or the cable. The Mac tells the phone its
   Tailscale address, and Devices → *From anywhere* shows both.
3. From then on the phone dials the Mac over Tailscale from any network:
   mobile data, a campus Wi-Fi, someone else's.

Tailscale connects the two directly where the networks allow and through its
relays where they do not; over a relay everything comes through softer, as
Conduit sends only what the link carries.

Mirroring the phone on the Mac works over Tailscale too, through adb:

- **Phone on Wi-Fi** — any Wi-Fi: the phone tells the Mac Wireless
  debugging's port over the Link, and the Mac connects to its Tailscale
  address.
- **Phone on mobile data** — Android runs Wireless debugging only on Wi-Fi,
  so this needs adb's own port: press Devices → *Get Ready* once while the
  phone is plugged in. It stays open until the phone restarts, on every
  network the phone joins; a computer it has never allowed still has to be
  allowed on the phone.

Over a relay the phone's screen comes at 800 pixels and 10 frames a second,
without sound, and the phone window says the relay is why; over a direct
path, sharper. Conduit reads which from Tailscale itself.

Over any wireless link — Wi-Fi, the phone's hotspot or Tailscale — a picture
that stays more than a second behind for three seconds starts again one step
lighter: fewer frames first, then fewer pixels, and the phone's sound stays
on the phone. The cable never steps down.

## Contributing

Run `Scripts/preflight.sh` before every commit. It shows the status and diff
summary and refuses secret-shaped content, signing assets and local paths.

## Credits

Screen mirroring is built on [scrcpy](https://github.com/Genymobile/scrcpy)
by Genymobile. Conduit redistributes the unmodified scrcpy server and
implements its own native Mac client for scrcpy's protocol.

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
