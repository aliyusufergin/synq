import Foundation
import Observation
import SynqHost
import SynqProtocol

/// The app's state, on the main actor. Host events arrive on the host's queue and are applied here.
@MainActor @Observable
final class AppModel {
    enum Status: Equatable { case starting, listening, failed(String) }

    struct Peer: Equatable { var name: String; var platform: String }

    private(set) var status = Status.starting
    /// Paired phones: fingerprint -> name.
    private(set) var paired: [String: String] = Storage.pairedDevices
    /// Phones with a live control connection.
    private(set) var connected: [String: Peer] = [:]
    /// Shown as a QR code while pairing mode is open.
    private(set) var pairingURI: PairingURI?
    /// Set when a phone pairs while the pairing window is open.
    private(set) var justPaired: String?

    private var host: SynqHost.Host?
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

    func openPairing() {
        justPaired = nil
        pairingURI = host?.openPairing(hosts: LocalAddresses.current())
    }

    func closePairing() {
        pairingURI = nil
        host?.closePairing()
    }

    func unpair(_ fingerprint: String) {
        paired[fingerprint] = nil
        Storage.pairedDevices = paired
        connected[fingerprint] = nil
        host?.unpair(fingerprint)
    }

    private func handle(_ event: HostEvent) {
        switch event {
        case .listening: status = .listening
        case .failed(let msg): status = .failed(msg)
        case .pairingChanged(let open): if !open { pairingURI = nil }
        case .paired(let fp, let name):
            paired[fp] = name
            Storage.pairedDevices = paired
            justPaired = name
        case .connected(let fp, let name, let platform):
            connected[fp] = Peer(name: name, platform: platform)
            if paired[fp] != name {  // the phone was renamed
                paired[fp] = name
                Storage.pairedDevices = paired
            }
        case .disconnected(let fp): connected[fp] = nil
        case .message: break  // features arrive in later steps
        }
    }
}
