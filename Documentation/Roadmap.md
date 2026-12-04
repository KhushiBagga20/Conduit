# Roadmap

Each phase ends with every target building, the relevant checks passing on
a real phone, and a report of what changed and what is still limited.

| Phase | Scope | Status |
|---|---|---|
| **0 · Inspect and plan** | Existing technology, reuse assessment, architecture | Done |
| **1 · Foundation** | Workspace, protocol specification, design tokens, ConduitKit, proven media stack, Mac app with menu bar and workspace, Android skeleton | Done — two hands-on checks pending |
| **2 · Mac workspace** | Full workspace UI, phone screen with all existing mirroring features, fit/fill, fullscreen, always-on-top, screenshot | Planned |
| **3 · Menu bar** | Connection ownership, quick actions, notifications, launch at login, auto-connect | Planned |
| **4 · Android** | Pairing, foreground service, home, Macs, features, settings, share target, trackpad | In progress — all built; the trackpad screen is not working end to end yet |
| **5 · Link sharing** | Android → Mac and Mac → Android, recents, notifications | Done — checked both ways on the phone |
| **6 · Calls** | Incoming call events, accept/decline/end, outgoing requests, permissions | Planned |
| **7 · Polish and release** | Latency, reconnection, accessibility, shortcuts, icons, onboarding, packaging | Planned |

## Plan — what is being built next

Everything still planned (links, files, notifications, calls, the trackpad,
find-my-Mac) needs one thing first: a channel between Conduit for Android
and Conduit for Mac. Mirroring will keep running over adb, because it needs
shell privileges; everything else runs over Conduit Link, which needs none
and works over any network the two share — including the phone's hotspot.

| Stage | What it adds | Depends on | Status |
|---|---|---|---|
| **A · Anywhere** | Reach the phone over its own hotspot, where Wireless debugging cannot go, and ask it for the hotspot over Bluetooth when the Mac is offline | — | Done — checked on the phone |
| **B · Conduit Link** | The channel: Mac listener and Bonjour advert, phone client and foreground service, identity keys, pairing, sealed frames, heartbeat | A | Done — paired and linked on the phone, over its hotspot |
| **C · Device state** | Battery, charging and network shown on the Mac from the phone itself, not from adb polling | B | Planned |
| **D · Links** | Share a link from the phone to the Mac and back, from the share sheet and the menu bar | B | Done — checked both ways on the phone |
| **E · Find my Mac** | Ring this Mac from the phone | B | Done — rang on the phone's request |
| **F · Files** | Browse the phone and move files both ways; edit in place; then over the link's file channel, and in Finder | B | In progress — browsing and moving files and folders over adb is built and checked on the phone (adb's own sync protocol, byte for byte, as fast as adb), and so is editing in place — saves go back to the phone, and a save after the phone's copy changed goes beside it. The browser sorts by name, size, date created or date modified, shows the phone's own thumbnails for photos and videos (Android's media index, read over adb — checked on the phone, about a second each), and drags files out into Finder (built, not yet tried by hand). Conduit for Android sends files to the Mac over Conduit Link, from the share sheet or Home, each checked with SHA-256 — checked on the phone: 40 MB in about a second over USB. A Finder sidebar entry is next |
| **G · Notifications** | Phone notifications on the Mac, opt-in per app, with dismiss | B | Built — check pending: Android 16 treats notification access for a sideloaded app as a restricted setting, and it has not been granted yet |
| **H · Phone as trackpad** | The phone's screen drives the Mac's pointer; needs macOS Accessibility permission | B | Built, not working yet — the Mac had never been granted Accessibility, and no pointer has moved from the phone |
| **I · Calls** | Incoming call events on the Mac, and answer/decline where Android allows it | B, G | Planned |
| **J · Camera** | The phone's camera in a Conduit window through scrcpy. Using it in other Mac apps needs a Camera Extension and a paid Apple Developer account | — | Planned |
| **K · Mac controls** | The Mac's volume (with mute) and screen brightness from the phone, and the phone's volume keys as the Mac's | B | Done — sliders moved the Mac's brightness and volume from the phone; the volume keys are built, not yet pressed in anger |
| **L · Remote control** | The Mac's screen on the phone over Conduit Link (ScreenCaptureKit, hardware H.264 both ends); tap to click, hold for right-click or drag, two fingers to scroll, pinch to zoom, the phone's keyboard types on the Mac | B | In progress — the Mac's screen showed on the phone at 1920×1246, 30 fps: over the hotspot, decoded in hardware with nothing dropped; and over Tailscale's relay between a Mac and phone that a campus Wi-Fi keeps apart, where the bitrate found what the relay carried (up to 2.3 Mbit/s, down to 0.25 when it fell behind, back up from there). Control and typing are built and wait on Accessibility permission to be tried |
| **M · From anywhere** | Tailscale on both devices: the Mac tells the phone its tailnet address, the phone dials it from any network, and adb reaches the phone's tailnet address | B | In progress — checked on the phone: the Mac told it its tailnet address, and with the cable out on a campus Wi-Fi that keeps devices apart, the phone linked to the Mac over Tailscale's relay by itself, set its volume and showed its screen. Mirroring the phone on the Mac from anywhere works too — checked with the phone on mobile data and the cable out, through adb's own port over Tailscale's relay, at 720 px and 0.35 Mbit/s (the relay carried 0.47 Mbit/s of plain TCP from the phone). A relay now starts at 800 px, 0.22 Mbit/s and 10 fps, and the phone window names the relay and offers the hotspot. On every wireless link, a picture more than a second behind for three seconds restarts one step lighter (built and tested in code; not yet seen stepping down on the phone). On Wi-Fi the phone tells the Mac Wireless debugging's port over the Link (built; not yet seen end to end) |

Each stage ends the way every phase does: both apps build, the checks pass
on the phone, and anything still limited is labelled in the UI rather than
hidden.

## Phase 1 verification

| Check | Status |
|---|---|
| ConduitKit builds; 35 tests pass (protocol vectors, scrcpy byte layouts, adb parsing, phone grouping) | Done |
| Android app builds; core runs the same protocol vectors | Done |
| Mac app builds for macOS 15; interfaces cannot import the owner | Done |
| Menu bar and workspace layouts checked in light and dark | Done |
| Mirroring, input, audio socket and screen-off through the new owner, on a Galaxy S24 Ultra | Done — see [Measurements](Measurements.md) |
| Recovery after the phone-side server dies, and after losing USB mid-session | Done |
| Two scrcpy servers side by side (for a background clipboard session) | Done |
| Wireless debugging found through macOS Bonjour and connected automatically | Done |
| Mirroring continues over Wi-Fi when the cable is pulled, in the Mac app | Done |
| scrcpy camera source on the test phone | Done |
| Android interface checked on the phone | Done |
| Phone screen in its own window while mirroring | Built — hands-on check pending |
| Redesigned Android interface (live Wi-Fi, battery and setup cards) | Rendered off-device in light and dark — check on the phone pending |
| Phone screen off ignores touches | Done — a touch guard in Conduit for Android, on Android 13 and later |
| Mirroring over the phone's own hotspot | Done |
| Device → Mac clipboard and audio playback checked by a person | Pending |

## Known platform limits

These shape the product and are shown in the UI rather than hidden.

- **Mirroring, remote input and audio need Wireless debugging** (or USB
  debugging). Android does not let an ordinary app inject input or capture
  audio without shell privileges.
- **Wireless debugging cannot run on a hotspot.** Android turns it off
  whenever Wi-Fi is off, and refuses to start without a Wi-Fi network
  (AOSP `AdbDebuggingManager`). Conduit opens adb's own port instead, from
  the Mac while the phone is connected, and the phone then answers over its
  hotspot. That port stays open on every network the phone joins until it is
  turned off or the phone restarts, so Conduit says so plainly and offers
  the switch.
- **Some Wi-Fi networks keep their devices apart** — offices, campuses and
  hotels often do. Nothing can reach the phone over them: its Bonjour advert
  never arrives and its address answers "Host is down". Conduit says so in
  Devices → Without the cable; the phone's hotspot works instead, and
  Conduit reconnects over it by itself (checked on a Galaxy S24 Ultra: back
  eight seconds after launch, no cable, files moved byte for byte).
- **A Wi-Fi that keeps devices apart cannot carry Wireless debugging at
  all.** MEASURED on a campus network: the
  phone and the Mac each reach the router, and neither reaches the other —
  "No route to host" both ways, no Bonjour. While the phone is plugged in,
  Conduit now tests this itself and says "This Wi-Fi keeps devices apart"
  instead of guessing, with a button that puts the phone's hotspot switch on
  its screen. With Samsung's Wi-Fi sharing on, the phone stays on that Wi-Fi
  while sharing it: the Mac keeps its internet through the phone (no mobile
  data), Wireless debugging keeps its port, and Conduit connects through the
  hotspot's gateway by itself — measured: 0.3 s to reconnect, 6.3 MB/s, files
  byte for byte; mirroring checked by hand with the cable out. No Bonjour
  reaches the hotspot, so Conduit knocks on the gateway and on where the phone
  was last seen, in turn, checking who answers. One thing it cannot hold:
  MEASURED, when the Mac's Wi-Fi chip reset itself (macOS logged a firmware
  trap), macOS rejoined the campus Wi-Fi rather than the hotspot; rejoining
  the hotspot brought mirroring back by itself within four seconds. Conduit
  now says so with a notification on the Mac when it leaves the phone's
  hotspot and the phone is not back within ten seconds (built; not yet seen
  firing, since the Mac had to leave the hotspot for real).
- **Samsung sometimes drops Android's "app updated" broadcast.** MEASURED
  on a Galaxy S24 Ultra: after an update with no Conduit screen open,
  Samsung's KillAppBlocker kept `MY_PACKAGE_REPLACED` from Conduit for
  Android, so the link stayed down until the app was opened by hand; the
  next update, it arrived within a second. Conduit for Mac now starts the
  phone's link over adb whenever it reaches the phone and the two are not
  linked — checked: stopped by hand, the link was back 13 seconds later
  with the app never opened. The service is exported only to holders of
  DUMP, which no installed app can have.
- **The phone's Wireless debugging port was misread for a while.** The `adb
  reverse` that carries Conduit Link has adbd listen on a second port, open
  on every interface; Conduit took it for Wireless debugging's, and every
  reconnect from a remembered address knocked on the wrong door. It now
  leaves out the ports Conduit itself asked for.
- **Some networks let the Mac reach the phone but not the other way** —
  one subnet behind another, as on the test desk (the Mac on 192.168.1.x,
  the phone on 192.168.31.x). Conduit Link is dialled by the phone, so it
  could not connect. The Mac now opens a tunnel back through adb (`adb
  reverse`) and tells the phone to try its own 127.0.0.1 last; the Link then
  rides adb's connection, over USB when the cable is in (17 MB/s measured)
  or wireless debugging (1.4 MB/s on that network).
- **Android forgets a computer it was not told to remember.** Approved
  without "Always allow from this computer", the phone asks again after
  every reconnect; approved with it, it still forgets after seven days
  without a connection unless "Disable adb authorization timeout" is on.
  Either looks like Conduit failing, cable or not, so Conduit says which.
- **Wireless debugging waits for each new Wi-Fi network to be allowed.** It
  reads as on while nothing listens; Conduit notices over the cable and puts
  the question on the phone's screen.
- **Turning the phone's screen off leaves its touchscreen live** on the test
  phone, and adb cannot disable an input device. Conduit for Android
  swallows those touches with an accessibility service while the Mac has the
  screen off; it needs Android 13 or later.
- **The clipboard reads are guarded on both sides.** Android lets no app read
  the clipboard in the background, so the phone's clipboard reaches the Mac
  by itself only while adb reaches the phone (a scrcpy server, which runs as
  the adb shell, may read it); otherwise it takes one tap — the share sheet
  or the Quick Settings tile. macOS asks before an app reads the clipboard
  by itself, so the Mac sends its clipboard automatically only once the
  person sets Conduit to Always Allow.
- **Notification access is a restricted setting** on Android 13 and later
  for an app that did not come from an app store: the person has to allow
  restricted settings for Conduit before its notification-access switch
  works.
- **Phone as trackpad** needs the Android app on screen; Android delivers
  touches only to the foreground app.
- **Call audio stays on the phone.** Cellular call audio cannot be routed to
  the Mac. Call control (answer, decline, end) is possible where Android
  allows it and will be verified per device.
- **Links sent to Android** open from a notification: Android 10+ does not
  let apps open screens from the background.
- **Moving the Mac's pointer needs Accessibility permission**, which only the
  person can grant, and which belongs to the exact copy of Conduit that asked
  for it. Until it is granted the Mac drops every touch — so the phone asks
  first (`trackpad.start`) and shows the Mac's answer rather than leaving
  someone swiping at nothing.
- **The system-wide camera** (a Camera Extension) needs Developer ID
  signing; it is planned, not built.
