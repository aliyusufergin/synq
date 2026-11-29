import Foundation
import Observation
import OSLog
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

    private var host: SynqHost.Host?
    /// Connection events only, never contents: `log show --predicate 'subsystem == "dev.synq.mac"'`.
    private let log = Logger(subsystem: "dev.synq.mac", category: "link")
    let deviceName = Foundation.Host.current().localizedName ?? "Mac"

    func start() {
        guard host == nil else { return }
        do {
            let identity = try DeviceIdentity(privateKey: Storage.loadOrCreateKey())
            let host = SynqHost.Host(identity: identity, name: deviceName, paired: Set(paired.keys)) { [weak self] event in
                Task { @MainActor in self?.handle(event) }
            }
            self.host = host
            host.start()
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

    func unpair(_ fingerprint: String) {
        paired[fingerprint] = nil
        Storage.pairedDevices = paired
        connected[fingerprint] = nil
        host?.unpair(fingerprint)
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
            if let old = paired[fp], old != name {  // the phone was renamed (never re-adds an unpaired one)
                paired[fp] = name
                Storage.pairedDevices = paired
            }
        case .disconnected(let fp):
            log.notice("disconnected \(fp.prefix(8), privacy: .public)")
            connected[fp] = nil
        case .message(let fp, .battery(let level, let charging)):
            connected[fp]?.battery = (level, charging)
        case .message(let fp, .ring(let on)):
            if on { ringAnswered = true; ringProblem = nil }
            connected[fp]?.ringing = on
        case .message: break  // features arrive in later steps
        case .fileIncoming, .fileProgress, .fileReceived, .fileSent, .fileFailed: break  // wired up below
        }
    }
}
