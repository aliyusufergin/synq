import Foundation
import SynqProtocol
import Observation
import UserNotifications

/// The phone's notifications in Notification Center (PROTOCOL.md 7.3). Each one is identified by
/// phone fingerprint + notification key, so an update replaces it and a removal finds it.
@MainActor @Observable
final class PhoneNotifications {
    static let category = "phone"

    private struct Shown { var pkg: String; var signature: String }

    @ObservationIgnored private let center = UNUserNotificationCenter.current()
    /// What synq has delivered and Notification Center still holds, by identifier.
    @ObservationIgnored private var shown: [String: Shown] = [:]
    /// After a reconnect, the ones the phone has not resent yet; whatever is left is gone.
    @ObservationIgnored private var unconfirmed: [String: Set<String>] = [:]
    /// Dismissed on the Mac while the phone was away: key -> signature, per phone. When the phone
    /// resends the same notification it is closed there; a newer one under the same key is not.
    @ObservationIgnored private var dismissedAway: [String: [String: String]] = [:]

    /// Show phone notifications at all.
    var enabled = Storage.notificationsEnabled {
        didSet { Storage.notificationsEnabled = enabled; if !enabled { removeAll { _ in true } } }
    }
    /// Apps seen so far (package -> name), for the filter menu.
    private(set) var apps = Storage.notificationApps
    private(set) var muted = Storage.mutedApps

    func start() {
        center.setNotificationCategories([
            UNNotificationCategory(identifier: Self.category, actions: [], intentIdentifiers: [], options: [.customDismissAction]),
        ])
        // Notification Center keeps them across a restart of synq; pick up where we left off.
        center.getDeliveredNotifications { list in
            let found = list.compactMap { n -> (String, Shown)? in
                let info = n.request.content.userInfo
                guard let pkg = info["pkg"] as? String, let sig = info["sig"] as? String else { return nil }
                return (n.request.identifier, Shown(pkg: pkg, signature: sig))
            }
            Task { @MainActor in for (id, s) in found where self.shown[id] == nil { self.shown[id] = s } }
        }
    }

    func setMuted(_ pkg: String, _ on: Bool) {
        if on { muted.insert(pkg) } else { muted.remove(pkg) }
        Storage.mutedApps = muted
        if on { removeAll { $0.pkg == pkg } }
    }

    /// The phone is connected again: it resends what it still shows right after the hellos.
    func connected(_ fp: String) {
        let prefix = Self.id(fp, "")
        unconfirmed[fp] = Set(shown.keys.filter { $0.hasPrefix(prefix) })
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(5))
            guard let self else { return }
            self.dismissedAway[fp] = nil  // whatever the phone didn't resend is gone there too
            guard let left = self.unconfirmed.removeValue(forKey: fp) else { return }
            self.remove(Array(left))
        }
    }

    func posted(_ fp: String, _ n: Message.Notification, send: (Message) -> Void) {
        let id = Self.id(fp, n.key)
        unconfirmed[fp]?.remove(id)
        if apps[n.pkg] != n.app {
            apps[n.pkg] = n.app
            Storage.notificationApps = apps
        }
        let sig = [n.app, n.title ?? "", n.text ?? ""].joined(separator: "\u{1f}")
        if let closed = dismissedAway[fp]?.removeValue(forKey: n.key), closed == sig {
            return send(.notifDismiss(key: n.key))  // the one the user closed while the phone was away
        }
        guard enabled, !muted.contains(n.pkg) else { return remove([id]) }
        if shown[id]?.signature == sig { return }  // a resend after reconnecting, or an update with nothing new
        shown[id] = Shown(pkg: n.pkg, signature: sig)

        let content = UNMutableNotificationContent()
        content.title = n.title ?? n.app
        if n.title != nil { content.subtitle = n.app }
        content.body = n.text ?? ""
        content.threadIdentifier = n.pkg
        content.categoryIdentifier = Self.category
        content.userInfo = ["fp": fp, "key": n.key, "pkg": n.pkg, "sig": sig]
        // Old ones (resent after a long disconnection) go to the list without a banner.
        let age = Date().timeIntervalSince1970 * 1000 - Double(n.time)
        if age > 2 * 60_000 { content.interruptionLevel = .passive }
        center.add(UNNotificationRequest(identifier: id, content: content, trigger: nil))
    }

    func gone(_ fp: String, key: String) { remove([Self.id(fp, key)]) }

    /// The user closed or clicked it on the Mac: close it on the phone too.
    func closedOnMac(identifier: String, fp: String, key: String, connected: Bool, send: (Message) -> Void) {
        let closed = shown.removeValue(forKey: identifier)
        if connected { send(.notifDismiss(key: key)) } else if let closed { dismissedAway[fp, default: [:]][key] = closed.signature }
    }

    /// Unpaired: its notifications go.
    func forget(_ fp: String) {
        let prefix = Self.id(fp, "")
        remove(shown.keys.filter { $0.hasPrefix(prefix) })
        dismissedAway[fp] = nil
    }

    private func removeAll(where match: (Shown) -> Bool) {
        remove(shown.filter { match($0.value) }.map(\.key))
    }

    private func remove(_ ids: [String]) {
        guard !ids.isEmpty else { return }
        for id in ids { shown[id] = nil }
        center.removeDeliveredNotifications(withIdentifiers: ids)
    }

    private static func id(_ fp: String, _ key: String) -> String { "notif|\(fp)|\(key)" }
}
