import AppKit
import Foundation
import Observation
import UserNotifications
import OSLog
import ServiceManagement
import SynqHost
import SynqProtocol

/// The app's state, on the main actor. Host events arrive on the host's queue and are applied here.
@MainActor @Observable
final class AppModel {
    enum Status: Equatable { case starting, listening, failed(String) }

    struct Peer: Equatable {
        var name: String
        var platform: String
        var battery: (level: Int, charging: Bool)?
        /// As last reported by the phone (or just asked for, until it answers).
        var ringing = false

        static func == (a: Peer, b: Peer) -> Bool {
            a.name == b.name && a.platform == b.platform && a.ringing == b.ringing
                && a.battery?.level == b.battery?.level && a.battery?.charging == b.battery?.charging
        }
    }

    private(set) var status = Status.starting
    /// Paired phones: fingerprint -> name.
    private(set) var paired: [String: String] = Storage.pairedDevices
    /// Phones with a live control connection.
    private(set) var connected: [String: Peer] = [:]
    /// Shown as a QR code while pairing mode is open.
    private(set) var pairingURI: PairingURI?
    /// Set when a phone pairs while the pairing window is open.
    private(set) var justPaired: String?
    /// Shown in the menu when a ring request got no answer.
    private(set) var ringProblem: String?

    struct FileTask: Identifiable, Equatable {
        enum State: Equatable { case queued, running(Int64), done(URL?), failed(String) }
        let id: String
        let name: String
        let size: Int64
        let incoming: Bool
        var state: State
    }
    /// Transfers in progress and the last few finished ones, newest first.
    private(set) var files: [FileTask] = []

    private var host: SynqHost.Host?
    /// Connection events only, never contents: `log show --predicate 'subsystem == "dev.synq.mac"'`.
    private let log = Logger(subsystem: "dev.synq.mac", category: "link")
    /// SYNQ_NAME overrides the computer name (screenshots, tests): `open --env SYNQ_NAME=… synq.app`.
    let deviceName = ProcessInfo.processInfo.environment["SYNQ_NAME"] ?? Foundation.Host.current().localizedName ?? "Mac"

    private let notificationDelegate = NotificationDelegate()
    let phoneNotifications = PhoneNotifications()

    /// Mac → phone clipboard: text copied on the Mac goes to every connected phone.
    var clipboardSync = Storage.clipboardSync {
        didSet {
            Storage.clipboardSync = clipboardSync
            clipboardSync ? clipboard.start() : clipboard.stop()
            clipboardProblem = nil
        }
    }
    /// Why the last copy wasn't sent, shown in the menu until the next one.
    private(set) var clipboardProblem: String?
    @ObservationIgnored private lazy var clipboard = ClipboardWatcher(
        wanted: { [weak self] in self?.connected.isEmpty == false },
        onCopy: { [weak self] in self?.copied($0) })

    private func copied(_ c: ClipboardWatcher.Copied) {
        switch c {
        case .skipped(let why):
            log.notice("copied item not sent: \(why, privacy: .public)")
            clipboardProblem = why == "marked private" ? nil : "Clipboard not sent: \(why)"
        case .text(let text):
            let sent = connected.keys.filter { host?.send(.clip(text: text), to: $0) == true }
            clipboardProblem = !sent.isEmpty ? nil
                : (try? Message.clip(text: text).frame()) == nil ? "Clipboard not sent: too large" : "Clipboard not sent: phone not reachable"
        }
    }

    /// Open at login. On by default: synq is only useful while it runs. Turned on once at first
    /// launch; after that it follows the menu toggle (and System Settings → Login Items).
    private(set) var opensAtLogin = SMAppService.mainApp.status == .enabled

    func setOpensAtLogin(_ on: Bool) {
        do {
            if on { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() }
        } catch {
            log.error("login item: \(error, privacy: .public)")
        }
        opensAtLogin = SMAppService.mainApp.status == .enabled
    }

    func start() {
        guard host == nil else { return }
        // Opened straight from the .dmg (or a translocated copy): the login item would point at a
        // copy that is gone after eject, so ask to move it first and register nothing.
        let path = Bundle.main.bundlePath
        if path.hasPrefix("/Volumes/") || path.contains("/AppTranslocation/") {
            let alert = NSAlert()
            alert.messageText = "Move synq to Applications"
            alert.informativeText = "synq is running from the disk image. Drag it to the Applications folder and open it from there, so it can start at login."
            alert.addButton(withTitle: "Quit")
            alert.addButton(withTitle: "Continue Anyway")
            NSApp.activate()
            if alert.runModal() == .alertFirstButtonReturn { NSApp.terminate(nil); return }
        } else if !UserDefaults.standard.bool(forKey: "loginItemOffered") {
            UserDefaults.standard.set(true, forKey: "loginItemOffered")
            setOpensAtLogin(true)
        }
        let center = UNUserNotificationCenter.current()
        center.delegate = notificationDelegate
        notificationDelegate.onPhoneClosed = { [weak self] id, fp, key in
            guard let self else { return }
            self.phoneNotifications.closedOnMac(identifier: id, fp: fp, key: key, connected: self.connected[fp] != nil) {
                _ = self.host?.send($0, to: fp)
            }
        }
        phoneNotifications.start()
        center.requestAuthorization(options: [.alert, .sound]) { _, _ in }
        do {
            let identity = try DeviceIdentity(privateKey: Storage.loadOrCreateKey())
            let host = SynqHost.Host(identity: identity, name: deviceName, paired: Set(paired.keys)) { [weak self] event in
                Task { @MainActor in self?.handle(event) }
            }
            self.host = host
            host.start()
            if clipboardSync { clipboard.start() }
        } catch {
            status = .failed("\(error)")
        }
    }

    /// Pairing closes by itself after this long, even if the window is left open or minimized.
    static let pairingLifetime: Duration = .seconds(180)
    private var pairingExpiry: Task<Void, Never>?

    func openPairing() {
        justPaired = nil
        pairingURI = host?.openPairing(hosts: LocalAddresses.current())
        pairingExpiry?.cancel()
        pairingExpiry = Task { [weak self] in
            try? await Task.sleep(for: Self.pairingLifetime)
            if !Task.isCancelled { self?.closePairing() }
        }
    }

    func closePairing() {
        pairingExpiry?.cancel()
        pairingURI = nil
        host?.closePairing()
    }

    /// Asks first, saying whether the phone will hear about it (only while it is connected).
    func confirmUnpair(_ fingerprint: String, name: String) {
        let alert = NSAlert()
        alert.messageText = "Unpair \(name)?"
        alert.informativeText = connected[fingerprint] != nil
            ? "\(name) will forget this Mac too. To connect again, pair with a new code."
            : "\(name) isn't connected, so it can't be told and will keep trying to reach this Mac. Unpair it on the phone too (synq → Settings → Unpair).\n\nTo connect again, pair with a new code."
        alert.addButton(withTitle: "Unpair")
        alert.addButton(withTitle: "Cancel")
        NSApp.activate()
        if alert.runModal() == .alertFirstButtonReturn { unpair(fingerprint) }
    }

    func unpair(_ fingerprint: String) {
        host?.unpair(fingerprint)  // tells the phone first if it is connected
        forget(fingerprint)
    }

    private func forget(_ fingerprint: String) {
        paired[fingerprint] = nil
        Storage.pairedDevices = paired
        connected[fingerprint] = nil
        phoneNotifications.forget(fingerprint)
    }

    /// How long the phone has to confirm a ring request. A phone that vanished without a word
    /// still looks connected for a few minutes (PROTOCOL.md 7.1), so silence must show.
    static let ringAnswerTimeout: Duration = .seconds(10)
    private var ringCheck: Task<Void, Never>?

    func ring(_ fingerprint: String, _ on: Bool) {
        ringProblem = nil
        guard let host, connected[fingerprint] != nil else { return }
        guard host.send(.ring(on: on), to: fingerprint) else {
            ringProblem = "Couldn't reach the phone"
            return
        }
        connected[fingerprint]?.ringing = on
        ringCheck?.cancel()
        guard on else { return }
        ringAnswered = false
        ringCheck = Task { [weak self] in
            try? await Task.sleep(for: Self.ringAnswerTimeout)
            guard let self, !Task.isCancelled, !self.ringAnswered else { return }
            self.connected[fingerprint]?.ringing = false
            self.ringProblem = "The phone didn't answer"
        }
    }
    private var ringAnswered = false

    // MARK: - Files, links, text

    /// Files wait here and are offered one at a time: an offer expires after 60 s (PROTOCOL.md 8)
    /// and the phone takes them in turn, so offering a batch at once lost all but the first.
    private var sendQueue: [(task: String, url: URL, fp: String)] = []
    private var sending: String?

    func sendFiles(_ urls: [URL], to fingerprint: String) {
        for url in urls {
            let size = (try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0
            let task = UUID().uuidString
            track(FileTask(id: task, name: url.lastPathComponent, size: Int64(size), incoming: false, state: .queued))
            sendQueue.append((task, url, fingerprint))
        }
        sendNext()
    }

    private func sendNext() {
        while sending == nil, !sendQueue.isEmpty {
            let next = sendQueue.removeFirst()
            guard let i = files.firstIndex(where: { $0.id == next.task }) else { continue }
            let t = files[i]
            if let id = host?.offerFile(next.url, to: next.fp) {
                files[i] = FileTask(id: id, name: t.name, size: t.size, incoming: false, state: .running(0))
                sending = id
            } else {
                files[i].state = .failed("not connected")
            }
        }
    }

    private func outgoingEnded(_ id: String) {
        guard id == sending else { return }
        sending = nil
        sendNext()
    }

    /// Sends what is on the Mac's clipboard: a link as `url` (the phone shows it), else as text.
    func sendClipboard(to fingerprint: String) -> Bool {
        guard let text = NSPasteboard.general.string(forType: .string), !text.isEmpty else { return false }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let m: Message = Self.isWebLink(trimmed) ? .url(trimmed) : .clip(text: text)
        return host?.send(m, to: fingerprint) ?? false
    }

    func cancelFile(_ id: String) {
        if let q = sendQueue.firstIndex(where: { $0.task == id }) {
            sendQueue.remove(at: q)
            update(id, .failed("cancelled"))
        } else {
            host?.cancelFile(id)
        }
    }

    func clearFinished() {
        files.removeAll { switch $0.state { case .running, .queued: false; default: true } }
    }

    static func isWebLink(_ s: String) -> Bool {
        guard !s.contains(where: \.isWhitespace), let u = URL(string: s), let scheme = u.scheme?.lowercased() else { return false }
        return (scheme == "http" || scheme == "https") && u.host?.isEmpty == false
    }

    private func track(_ task: FileTask) {
        files.insert(task, at: 0)
        // Keep running ones and the five most recent finished ones.
        var finished = 0
        files.removeAll { t in
            switch t.state { case .running, .queued: return false; default: break }
            finished += 1
            return finished > 5
        }
    }

    private func update(_ id: String, _ state: FileTask.State) {
        guard let i = files.firstIndex(where: { $0.id == id }) else { return }
        files[i].state = state
    }

    private func notifyUser(_ title: String, _ body: String, reveal url: URL? = nil) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        if let url { content.userInfo = ["reveal": url.path] }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
    }

    private func handle(_ event: HostEvent) {
        switch event {
        case .listening(let port):
            log.notice("listening on \(port, privacy: .public)")
            status = .listening
        case .failed(let msg):
            log.error("\(msg, privacy: .public)")
            status = .failed(msg)
        case .pairingChanged:
            // Events arrive late; ask the host so a stale "closed" can't hide a fresh code.
            if host?.isPairingOpen != true { pairingURI = nil }
        case .paired(let fp, let name):
            paired[fp] = name
            Storage.pairedDevices = paired
            justPaired = name
        case .connected(let fp, let name, let platform):
            log.notice("connected \(name, privacy: .public) \(fp.prefix(8), privacy: .public)")
            connected[fp] = Peer(name: name, platform: platform)
            phoneNotifications.connected(fp)
            if let old = paired[fp], old != name {  // the phone was renamed (never re-adds an unpaired one)
                paired[fp] = name
                Storage.pairedDevices = paired
            }
        case .unpaired(let fp):
            log.notice("phone unpaired itself \(fp.prefix(8), privacy: .public)")
            forget(fp)
        case .disconnected(let fp):
            log.notice("disconnected \(fp.prefix(8), privacy: .public)")
            connected[fp] = nil
        case .message(let fp, .battery(let level, let charging)):
            if connected[fp]?.battery?.charging != charging {
                log.notice("battery \(level, privacy: .public)% charging=\(charging, privacy: .public)")
            }
            connected[fp]?.battery = (level, charging)
        case .message(let fp, .ring(let on)):
            if on { ringAnswered = true; ringProblem = nil }
            connected[fp]?.ringing = on
        case .message(_, .url(let s)):
            // Only web links (PROTOCOL.md 7.3); anything else could start an app or open a file.
            if Self.isWebLink(s), let u = URL(string: s) {
                log.notice("opening a link from the phone")
                NSWorkspace.shared.open(u)
            }
        case .message(_, .clip(let text)) where text.isEmpty:
            break  // nothing to paste; don't wipe the user's clipboard
        case .message(_, .clip(let text)):
            log.notice("text from the phone put on the clipboard")
            clipboard.put(text)
        case .message(let fp, .notif(let n)):
            phoneNotifications.posted(fp, n) { _ = host?.send($0, to: fp) }
        case .message(let fp, .notifGone(let key)):
            phoneNotifications.gone(fp, key: key)
        case .message: break  // features arrive in later steps; must stay after the specific cases
        case .fileIncoming(_, let id, let name, let size):
            track(FileTask(id: id, name: name, size: size, incoming: true, state: .running(0)))
        case .fileProgress(let id, let bytes):
            update(id, .running(bytes))
        case .fileReceived(_, let id, let url):
            update(id, .done(url))
            notifyUser("Received \(url.lastPathComponent)", "Saved to Downloads", reveal: url)
        case .fileSent(_, let id):
            update(id, .done(nil))
            outgoingEnded(id)
        case .fileFailed(_, let id, let reason):
            update(id, .failed(reason))
            outgoingEnded(id)
            if let t = files.first(where: { $0.id == id }) {
                notifyUser("Couldn't \(t.incoming ? "receive" : "send") \(t.name)", reason)
            }
        }
    }
}

/// Shows banners even while synq is the active app, and reveals a received file when clicked.
final class NotificationDelegate: NSObject, UNUserNotificationCenterDelegate {
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async
        -> UNNotificationPresentationOptions { [.banner, .list] }

    /// A phone notification was closed (dismissed or clicked): identifier, phone fingerprint, key.
    nonisolated(unsafe) var onPhoneClosed: (@MainActor @Sendable (String, String, String) -> Void)?  // set once at start

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        let request = response.notification.request
        let info = request.content.userInfo
        if let fp = info["fp"] as? String, let key = info["key"] as? String {
            let closed = [UNNotificationDismissActionIdentifier, UNNotificationDefaultActionIdentifier]
            if closed.contains(response.actionIdentifier), let handler = onPhoneClosed {
                let id = request.identifier
                await handler(id, fp, key)
            }
            return
        }
        guard let path = info["reveal"] as? String else { return }
        await MainActor.run { NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: path)]) }
    }
}
