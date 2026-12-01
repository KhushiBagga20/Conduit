//
//  LinkAddresses.swift
//  ConduitCore
//
//  This Mac's IPv4 addresses, to tell a phone where Conduit Link listens.
//

import Darwin
import Foundation

nonisolated enum LinkAddresses {

    /// Up, non-loopback IPv4 addresses, Wi-Fi and Ethernet first — the ones a
    /// phone on the same network or on its own hotspot can reach.
    static func ipv4() -> [String] {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return [] }
        defer { freeifaddrs(head) }

        var found: [(interface: String, address: String)] = []
        for pointer in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let entry = pointer.pointee
            let flags = Int32(entry.ifa_flags)
            guard let socket = entry.ifa_addr, socket.pointee.sa_family == UInt8(AF_INET),
                  flags & IFF_UP != 0, flags & IFF_LOOPBACK == 0
            else { continue }

            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            guard getnameinfo(socket, socklen_t(socket.pointee.sa_len), &host, socklen_t(host.count),
                              nil, 0, NI_NUMERICHOST) == 0
            else { continue }
            let address = String(cString: host)
            // Link-local addresses only work on a cable between the two.
            guard !address.hasPrefix("169.254.") else { continue }
            found.append((String(cString: entry.ifa_name), address))
        }
        return found
            .sorted { ($0.interface.hasPrefix("en") ? 0 : 1) < ($1.interface.hasPrefix("en") ? 0 : 1) }
            .map(\.address)
    }

    /// This Mac's Tailscale addresses: reachable by the phone from any
    /// network, once both are signed in to the same tailnet.
    static func tailnet() -> [String] {
        ipv4().filter(isTailnet)
    }

    /// Tailscale hands out addresses from the carrier-grade NAT range,
    /// 100.64.0.0/10, which ordinary networks do not use for their devices.
    static func isTailnet(_ address: String) -> Bool {
        let octets = address.split(separator: ".").compactMap { UInt8($0) }
        return octets.count == 4 && octets[0] == 100 && (64 ... 127).contains(octets[1])
    }

    /// The MagicDNS name Tailscale gave this address — the name every device
    /// on the tailnet can use — or nil without one.
    static func tailnetName(of address: String) -> String? {
        var socket = sockaddr_in()
        socket.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        socket.sin_family = sa_family_t(AF_INET)
        guard inet_pton(AF_INET, address, &socket.sin_addr) == 1 else { return nil }
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let status = withUnsafePointer(to: &socket) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getnameinfo($0, socklen_t(MemoryLayout<sockaddr_in>.size), &host, socklen_t(host.count), nil, 0, NI_NAMEREQD)
            }
        }
        guard status == 0 else { return nil }
        let name = String(cString: host).trimmingCharacters(in: CharacterSet(charactersIn: "."))
        return name.hasSuffix(".ts.net") ? name : nil
    }
}
