import CryptoKit
import Foundation
import Security

/// Where the Mac keeps its private key (Keychain) and its paired phones (UserDefaults).
enum Storage {
    private static let keyService = "dev.synq.mac.identity"
    private static let pairedKey = "pairedDevices"

    /// Loads this Mac's private key, creating and storing one on first launch.
    static func loadOrCreateKey() throws -> P256.Signing.PrivateKey {
        let query: [CFString: Any] = [kSecClass: kSecClassGenericPassword, kSecAttrService: keyService,
                                      kSecAttrAccount: "p256", kSecReturnData: true]
        var out: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &out)
        if status == errSecSuccess, let data = out as? Data {
            return try P256.Signing.PrivateKey(rawRepresentation: data)
        }
        guard status == errSecItemNotFound else { throw StorageError.keychain(status) }
        let key = P256.Signing.PrivateKey()
        let add: [CFString: Any] = [kSecClass: kSecClassGenericPassword, kSecAttrService: keyService,
                                    kSecAttrAccount: "p256", kSecAttrLabel: "synq device key",
                                    kSecAttrAccessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
                                    kSecValueData: key.rawRepresentation]
        let addStatus = SecItemAdd(add as CFDictionary, nil)
        guard addStatus == errSecSuccess else { throw StorageError.keychain(addStatus) }
        return key
    }

    enum StorageError: Error, CustomStringConvertible {
        case keychain(OSStatus)
        var description: String {
            switch self {
            case .keychain(let s): "Keychain error \(s): \(SecCopyErrorMessageString(s, nil) as String? ?? "")"
            }
        }
    }

    /// Text copied on the Mac goes to the phone (on unless turned off).
    static var clipboardSync: Bool {
        get { UserDefaults.standard.object(forKey: "clipboardSync") as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: "clipboardSync") }
    }

    /// Phone notifications in Notification Center (on unless turned off).
    static var notificationsEnabled: Bool {
        get { UserDefaults.standard.object(forKey: "notificationsEnabled") as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: "notificationsEnabled") }
    }

    /// Apps whose notifications arrived so far: package -> name.
    static var notificationApps: [String: String] {
        get { UserDefaults.standard.dictionary(forKey: "notificationApps") as? [String: String] ?? [:] }
        set { UserDefaults.standard.set(newValue, forKey: "notificationApps") }
    }

    /// Packages whose notifications are not shown.
    static var mutedApps: Set<String> {
        get { Set(UserDefaults.standard.stringArray(forKey: "mutedApps") ?? []) }
        set { UserDefaults.standard.set(newValue.sorted(), forKey: "mutedApps") }
    }

    /// Paired phones: fingerprint -> display name.
    static var pairedDevices: [String: String] {
        get { UserDefaults.standard.dictionary(forKey: pairedKey) as? [String: String] ?? [:] }
        set { UserDefaults.standard.set(newValue, forKey: pairedKey) }
    }
}

/// IP addresses a phone could reach this Mac on, for the pairing QR code.
enum LocalAddresses {
    static func current() -> [String] {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return [] }
        defer { freeifaddrs(head) }
        var found: [(iface: String, addr: String)] = []
        for p in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let ifa = p.pointee
            let flags = Int32(ifa.ifa_flags)
            guard let sa = ifa.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET),
                  flags & IFF_UP != 0, flags & IFF_RUNNING != 0, flags & IFF_LOOPBACK == 0 else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            guard getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0
            else { continue }
            let addr = String(decoding: host.prefix(while: { $0 != 0 }).map { UInt8(bitPattern: $0) }, as: UTF8.self)
            if addr.hasPrefix("169.254.") { continue }  // link-local: no DHCP, not useful
            found.append((String(cString: ifa.ifa_name), addr))
        }
        // Wi-Fi/Ethernet (en*) first, then the rest (e.g. a Tailscale utun address).
        let sorted = found.filter { $0.iface.hasPrefix("en") } + found.filter { !$0.iface.hasPrefix("en") }
        var seen = Set<String>()
        return sorted.map(\.addr).filter { seen.insert($0).inserted }
    }
}
