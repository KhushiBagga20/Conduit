//
//  TrackpadInput.swift
//  ConduitCore
//
//  Turns the phone's trackpad into this Mac's pointer — Shared/Protocol
//  README.md §7, channel `input`.
//
//  Posting events is exactly what macOS Accessibility permission governs, so
//  nothing here works until the person grants it; Conduit says so rather
//  than moving nothing and staying silent.
//

import AppKit
import ApplicationServices
import ConduitMedia
import ConduitProtocol
import CoreGraphics

@MainActor
final class TrackpadInput {

    /// Whether macOS lets Conduit post pointer events at all.
    static var isTrusted: Bool { AXIsProcessTrusted() }

    /// Asks macOS for Accessibility permission, which shows its own prompt
    /// the first time and adds Conduit to the list in System Settings.
    static func requestTrust() {
        let prompt = kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String
        _ = AXIsProcessTrustedWithOptions([prompt: true] as CFDictionary)
    }

    /// How far the pointer travels per point of finger movement, before the
    /// acceleration below.
    var sensitivity: Double = 1.6
    /// Content follows the fingers, as macOS does by default.
    var naturalScrolling = true
    /// The screen the phone is showing, in event coordinates: where its taps
    /// land. Nil while it shows none.
    var absoluteArea: CGRect?

    private var buttonsDown: Set<PointerButton> = []
    private var lastClick: (button: PointerButton, at: Date, count: Int64) = (.left, .distantPast, 0)

    func handle(_ event: InputEvent) {
        switch event {
        case let .move(dx, dy):
            move(dx: Double(dx), dy: Double(dy))
        case let .button(button, down):
            click(button, down: down)
        case let .scroll(dx, dy):
            scroll(dx: Double(dx), dy: Double(dy))
        case .key:
            // The phone's volume keys; the engine sets the volume itself.
            break
        case let .pointerAt(x, y):
            move(toX: x, y: y)
        }
    }

    /// A tap on the picture of this Mac's screen: the pointer goes exactly
    /// there, dragging whatever button is held.
    private func move(toX x: UInt16, y: UInt16) {
        guard let area = absoluteArea else { return }
        let to = CGPoint(x: min(area.minX + area.width * Double(x) / 65535, area.maxX - 1),
                         y: min(area.minY + area.height * Double(y) / 65535, area.maxY - 1))
        let type: CGEventType = buttonsDown.contains(.left) ? .leftMouseDragged
            : buttonsDown.contains(.right) ? .rightMouseDragged
            : buttonsDown.contains(.middle) ? .otherMouseDragged : .mouseMoved
        CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: to,
                mouseButton: cgButton(buttonsDown.first ?? .left))?.post(tap: .cghidEventTap)
    }

    // MARK: - Keyboard

    /// Text from the phone's keyboard, typed as it is — any language, any
    /// symbol — rather than as key presses for one layout.
    func type(_ text: String) {
        let units = Array(text.utf16)
        // Events carry at most twenty characters each.
        for start in stride(from: 0, to: units.count, by: 20) {
            let chunk = Array(units[start ..< min(start + 20, units.count)])
            for down in [true, false] {
                guard let event = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: down) else { continue }
                event.keyboardSetUnicodeString(stringLength: chunk.count, unicodeString: chunk)
                event.post(tap: .cghidEventTap)
            }
        }
    }

    /// A key with no text of its own — Return, an arrow — or a shortcut such
    /// as Command-C. False for a key Conduit does not know.
    func press(_ name: String, modifiers: [String]) -> Bool {
        guard let code = Self.keyCodes[name.lowercased()] else { return false }
        var flags: CGEventFlags = []
        for modifier in modifiers {
            switch modifier.lowercased() {
            case "command": flags.insert(.maskCommand)
            case "shift": flags.insert(.maskShift)
            case "option": flags.insert(.maskAlternate)
            case "control": flags.insert(.maskControl)
            default: break
            }
        }
        for down in [true, false] {
            guard let event = CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: down) else { continue }
            event.flags = flags
            event.post(tap: .cghidEventTap)
        }
        return true
    }

    /// Virtual key codes from the US layout, as Carbon's kVK_ names give
    /// them: special keys, and letters and digits for shortcuts.
    private static let keyCodes: [String: CGKeyCode] = {
        var codes: [String: CGKeyCode] = [
            "return": 0x24, "tab": 0x30, "space": 0x31, "delete": 0x33, "escape": 0x35,
            "forwarddelete": 0x75, "home": 0x73, "end": 0x77, "pageup": 0x74, "pagedown": 0x79,
            "left": 0x7B, "right": 0x7C, "down": 0x7D, "up": 0x7E,
        ]
        let letters: [(String, CGKeyCode)] = [
            ("a", 0x00), ("s", 0x01), ("d", 0x02), ("f", 0x03), ("h", 0x04), ("g", 0x05), ("z", 0x06), ("x", 0x07),
            ("c", 0x08), ("v", 0x09), ("b", 0x0B), ("q", 0x0C), ("w", 0x0D), ("e", 0x0E), ("r", 0x0F), ("y", 0x10),
            ("t", 0x11), ("1", 0x12), ("2", 0x13), ("3", 0x14), ("4", 0x15), ("6", 0x16), ("5", 0x17), ("9", 0x19),
            ("7", 0x1A), ("8", 0x1C), ("0", 0x1D), ("o", 0x1F), ("u", 0x20), ("i", 0x22), ("p", 0x23), ("l", 0x25),
            ("j", 0x26), ("k", 0x28), ("n", 0x2D), ("m", 0x2E),
        ]
        for (name, code) in letters { codes[name] = code }
        return codes
    }()

    /// Lets go of anything the phone was holding — when it disconnects, or
    /// when the person turns the trackpad off. A button left down would
    /// otherwise stay down with nothing to release it.
    func releaseEverything() {
        for button in buttonsDown { post(button, down: false) }
        buttonsDown.removeAll()
    }

    // MARK: - Pointer

    private func move(dx: Double, dy: Double) {
        // A gentle curve, as trackpads have: slow movement is precise, fast
        // movement crosses the screen.
        let speed = (dx * dx + dy * dy).squareRoot()
        let boost = min(1 + speed / 24, 2.5)
        let step = sensitivity * boost

        let from = currentLocation
        let to = clampToScreens(CGPoint(x: from.x + dx * step, y: from.y + dy * step))

        let type: CGEventType = buttonsDown.contains(.left) ? .leftMouseDragged
            : buttonsDown.contains(.right) ? .rightMouseDragged
            : buttonsDown.contains(.middle) ? .otherMouseDragged : .mouseMoved
        guard let event = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: to,
                                  mouseButton: cgButton(buttonsDown.first ?? .left)) else { return }
        // Apps that read deltas (games, drawing) need them; the difference in
        // positions is not enough after clamping.
        event.setIntegerValueField(.mouseEventDeltaX, value: Int64((to.x - from.x).rounded()))
        event.setIntegerValueField(.mouseEventDeltaY, value: Int64((to.y - from.y).rounded()))
        event.post(tap: .cghidEventTap)
    }

    private func click(_ button: PointerButton, down: Bool) {
        if down { buttonsDown.insert(button) } else { buttonsDown.remove(button) }
        post(button, down: down)
    }

    private func post(_ button: PointerButton, down: Bool) {
        let type: CGEventType
        switch (button, down) {
        case (.left, true): type = .leftMouseDown
        case (.left, false): type = .leftMouseUp
        case (.right, true): type = .rightMouseDown
        case (.right, false): type = .rightMouseUp
        case (.middle, true): type = .otherMouseDown
        case (.middle, false): type = .otherMouseUp
        }
        guard let event = CGEvent(mouseEventSource: nil, mouseType: type,
                                  mouseCursorPosition: currentLocation, mouseButton: cgButton(button))
        else { return }
        event.setIntegerValueField(.mouseEventClickState, value: clickState(for: button, down: down))
        event.post(tap: .cghidEventTap)
    }

    /// Double and triple clicks are not timing the Mac works out for injected
    /// events: the click count has to be counted here and sent with them.
    private func clickState(for button: PointerButton, down: Bool) -> Int64 {
        guard down else { return max(lastClick.count, 1) }
        let now = Date()
        let interval = NSEvent.doubleClickInterval
        let continues = button == lastClick.button && now.timeIntervalSince(lastClick.at) <= interval
        let count = continues ? min(lastClick.count + 1, 3) : 1
        lastClick = (button, now, count)
        return count
    }

    private func scroll(dx: Double, dy: Double) {
        let direction: Double = naturalScrolling ? 1 : -1
        guard let event = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 2,
                                  wheel1: Int32((dy * direction).rounded()),
                                  wheel2: Int32((dx * direction).rounded()), wheel3: 0)
        else { return }
        event.post(tap: .cghidEventTap)
    }

    // MARK: - Geometry

    private var currentLocation: CGPoint {
        CGEvent(source: nil)?.location ?? .zero
    }

    /// Keeps the pointer on a screen. Event coordinates have their origin at
    /// the top left of the main display, which is what `CGDisplayBounds` uses.
    private func clampToScreens(_ point: CGPoint) -> CGPoint {
        let screens = NSScreen.screens.map { screen -> CGRect in
            guard let number = screen.deviceDescription[.init("NSScreenNumber")] as? NSNumber else { return .zero }
            return CGDisplayBounds(CGDirectDisplayID(number.uint32Value))
        }.filter { !$0.isEmpty }

        if let inside = screens.first(where: { $0.contains(point) }) {
            return CGPoint(x: min(max(point.x, inside.minX), inside.maxX - 1),
                           y: min(max(point.y, inside.minY), inside.maxY - 1))
        }
        // Between or beyond screens: stay on the nearest one.
        guard let nearest = screens.min(by: { distance($0, point) < distance($1, point) }) else { return point }
        return CGPoint(x: min(max(point.x, nearest.minX), nearest.maxX - 1),
                       y: min(max(point.y, nearest.minY), nearest.maxY - 1))
    }

    private func distance(_ rect: CGRect, _ point: CGPoint) -> CGFloat {
        let x = max(rect.minX - point.x, 0, point.x - rect.maxX)
        let y = max(rect.minY - point.y, 0, point.y - rect.maxY)
        return x * x + y * y
    }

    private func cgButton(_ button: PointerButton) -> CGMouseButton {
        switch button {
        case .left: .left
        case .right: .right
        case .middle: .center
        }
    }
}
