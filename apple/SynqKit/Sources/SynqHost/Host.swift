import Foundation
import Network
import Security
import SynqProtocol

/// What the host reports to the app. Delivered on the host's queue.
public enum HostEvent: Sendable {
    case listening(port: UInt16)
    case failed(String)
    case pairingChanged(open: Bool)
    /// A new client was paired. The app must persist the fingerprint.
    case paired(fingerprint: String, name: String)
    /// The client unpaired itself (PROTOCOL.md section 6). The host has already forgotten it;
    /// the app must delete the stored fingerprint.
    case unpaired(fingerprint: String)
    case connected(fingerprint: String, name: String, platform: String)
    case disconnected(fingerprint: String)
    case message(fingerprint: String, Message)
    /// The client is about to send a file (it arrives in Downloads unless it fails).
    case fileIncoming(fingerprint: String, id: String, name: String, size: Int64)
    /// Bytes moved so far, in either direction. Sent every few megabytes.
    case fileProgress(id: String, bytes: Int64)
    /// A file from the client was verified and moved to its final place.
    case fileReceived(fingerprint: String, id: String, url: URL)
    /// The client confirmed a file the host offered.
    case fileSent(fingerprint: String, id: String)
    case fileFailed(fingerprint: String, id: String, reason: String)
}

/// The host side of PROTOCOL.md: listens, pins clients, runs pairing and control connections.
///
/// All state lives on one serial queue, which is also the queue for the TLS verify block and
/// for every Network.framework callback, so no locking is needed.
public final class Host: @unchecked Sendable {
    public static let defaultPort: UInt16 = 47474
    public static let alpn = "synq/1"
    static let pairingTimeout: TimeInterval = 10
    static let helloTimeout: TimeInterval = 10
    /// The host pings a control connection that has been silent this long (PROTOCOL.md 7.1).
    /// The Mac is on mains power and the phone answers from its kernel's wake on packet, so the
    /// host drives liveness; without it a phone that vanished without closing (Wi-Fi off, out of
    /// range) would stay "connected".
    public static let keepaliveIdle: TimeInterval = 5 * 60
    public static let pongTimeout: TimeInterval = 60
    /// Overridable for tests. Set it before `start()`: connection queues read it unsynchronized.
    public var keepalive: (idle: TimeInterval, pongTimeout: TimeInterval) = (Host.keepaliveIdle, Host.pongTimeout)
    static let maxPairingFailures = 3

    public let identity: DeviceIdentity
    public let name: String
    private let port: UInt16
    private let advertise: Bool
    let queue = DispatchQueue(label: "synq.host")
    let onEvent: @Sendable (HostEvent) -> Void
    /// Where received files go (PROTOCOL.md section 8).
    public let downloads: URL
    var transfers: [String: Transfer] = [:]
    /// Data connections that arrived before their `file.offer` (section 8 allows a short wait).
    var parked: [String: Connection] = [:]

    private var listener: NWListener?
    private var paired: Set<String>
    private var connections: [ObjectIdentifier: Connection] = [:]
    var control: [String: Connection] = [:]  // fingerprint -> active control connection
    private var pairingToken: Data?
    private var pairingFailures = 0

    /// - Parameters:
    ///   - paired: fingerprints of already paired clients.
    ///   - port: 0 picks a free port (tests).
    ///   - advertise: publish `_synq._tcp` with Bonjour.
    public init(identity: DeviceIdentity, name: String, paired: Set<String>, port: UInt16 = Host.defaultPort,
                advertise: Bool = true,
                downloads: URL = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0],
                onEvent: @escaping @Sendable (HostEvent) -> Void) {
        self.identity = identity
        self.downloads = downloads
        self.name = name
        self.paired = paired
        self.port = port
        self.advertise = advertise
        self.onEvent = onEvent
    }

    // MARK: - Lifecycle

    public func start() {
        queue.async { self.startOnQueue() }
    }

    public func stop() {
        queue.async {
            self.listener?.cancel()
            self.listener = nil
            for c in self.connections.values { c.close() }
        }
    }

    private func startOnQueue() {
        let tls = NWProtocolTLS.Options()
        let sec = tls.securityProtocolOptions
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_set_max_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_add_tls_application_protocol(sec, Host.alpn)
        sec_protocol_options_set_local_identity(sec, sec_identity_create(identity.secIdentity)!)
        sec_protocol_options_set_peer_authentication_required(sec, true)
        // PROTOCOL.md section 4: every handshake must present and verify certificates.
        sec_protocol_options_set_tls_tickets_enabled(sec, false)
        sec_protocol_options_set_tls_resumption_enabled(sec, false)
        sec_protocol_options_set_verify_block(sec, { [weak self] _, trust, complete in
            complete(self?.admits(trust: trust) ?? false)
        }, queue)

        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        let params = NWParameters(tls: tls, tcp: tcp)
        params.allowLocalEndpointReuse = true

        let listener: NWListener
        do {
            listener = try port == 0 ? NWListener(using: params)
                : NWListener(using: params, on: NWEndpoint.Port(rawValue: port)!)
        } catch {
            onEvent(.failed("listen: \(error)"))
            return
        }
        if advertise {
            listener.service = NWListener.Service(name: name, type: "_synq._tcp", domain: nil,
                                                  txtRecord: NWTXTRecord(["v": "1"]))
        }
        listener.newConnectionHandler = { [weak self] nw in self?.accept(nw) }
        listener.stateUpdateHandler = { [weak self, weak listener] state in
            guard let self else { return }
            switch state {
            case .ready: self.onEvent(.listening(port: listener?.port?.rawValue ?? 0))
            case .failed(let e):
                self.onEvent(.failed("listener: \(e)"))
                // Port busy (e.g. a second copy quitting) or the network stack reset: retry.
                let failed = listener
                self.queue.asyncAfter(deadline: .now() + 5) { [weak failed] in
                    guard let failed, self.listener === failed else { return }
                    failed.cancel()
                    self.listener = nil
                    self.startOnQueue()
                }
            default: break
            }
        }
        self.listener = listener
        listener.start(queue: queue)
    }

    // MARK: - Pairing mode

    /// Opens pairing mode with a fresh token and returns the URI to show as a QR code.
    public func openPairing(hosts: [String]) -> PairingURI {
        queue.sync {
            var token = Data(count: 16)
            let ok = token.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
            precondition(ok == errSecSuccess)
            pairingToken = token
            pairingFailures = 0
            onEvent(.pairingChanged(open: true))
            let port = listener?.port?.rawValue ?? self.port
            return PairingURI(fingerprint: identity.fingerprint, token: Base64URL.encode(token), port: port,
                              hosts: hosts, name: name)
        }
    }

    public var isPairingOpen: Bool { queue.sync { pairingToken != nil } }

    public func closePairing() {
        queue.async { self.closePairingOnQueue() }
    }

    /// Invalidates the token and closes every connection whose client is not paired.
    private func closePairingOnQueue() {
        guard pairingToken != nil else { return }
        pairingToken = nil
        // Connections still in the handshake are checked against the paired set in ready().
        for c in connections.values where c.state == .pairing { c.close() }
        onEvent(.pairingChanged(open: false))
    }

    /// Forgets a client. Its connections are closed and it can no longer connect. If it is
    /// connected, it is told with `unpair` first so it stops reconnecting (section 6).
    public func unpair(_ fingerprint: String) {
        queue.async { self.forget(fingerprint, tell: true) }
    }

    private func forget(_ fingerprint: String, tell: Bool) {
        paired.remove(fingerprint)
        let session = control[fingerprint]
        for c in connections.values where c.fingerprint == fingerprint {
            if tell, c === session { c.sendAndClose(try! Message.unpair.frame()) } else { c.close() }
        }
    }

    /// Closes the client's connections without unpairing it; it will reconnect.
    public func disconnect(_ fingerprint: String) {
        queue.async {
            for c in self.connections.values where c.fingerprint == fingerprint { c.close() }
        }
    }

    // MARK: - Sending

    /// Sends a message on the client's control connection. Returns false if it is not connected
    /// or the message is too large for one frame.
    @discardableResult
    public func send(_ message: Message, to fingerprint: String) -> Bool {
        queue.sync {
            guard let c = control[fingerprint], let frame = try? message.frame() else { return false }
            c.send(frame)
            return true
        }
    }

    // MARK: - Connections

    /// TLS verify block: accept a paired client, or any P-256 client while pairing mode is open.
    private func admits(trust: sec_trust_t) -> Bool {
        let t = sec_trust_copy_ref(trust).takeRetainedValue()
        guard let chain = SecTrustCopyCertificateChain(t) as? [SecCertificate], let leaf = chain.first,
              let fp = try? Fingerprint.of(certificate: leaf)
        else { return false }
        return paired.contains(fp) || pairingToken != nil
    }

    private func accept(_ nw: NWConnection) {
        let c = Connection(nw: nw, host: self)
        connections[ObjectIdentifier(c)] = c
        nw.stateUpdateHandler = { [weak self, weak c] state in
            guard let self, let c else { return }
            switch state {
            case .ready: self.ready(c)
            case .failed, .cancelled: self.closed(c)
            default: break
            }
        }
        nw.start(queue: queue)
    }

    private func ready(_ c: Connection) {
        guard let (fp, alpn) = c.peerInfo(), alpn == Host.alpn else { return c.close() }
        c.fingerprint = fp
        if paired.contains(fp) {
            c.state = .awaitHello
            c.startTimer(Host.helloTimeout)
        } else if pairingToken != nil {
            c.state = .pairing
            c.startTimer(Host.pairingTimeout)
        } else {
            return c.close()  // pairing closed while the handshake ran
        }
        c.receive()
    }

    private func closed(_ c: Connection) {
        c.cancelTimer()
        connections[ObjectIdentifier(c)] = nil
        if let t = c.transfer, !t.finished { dataConnectionClosed(t) }
        if let id = parked.first(where: { $0.value === c })?.key { parked[id] = nil }
        if let fp = c.fingerprint, control[fp] === c {
            control[fp] = nil
            onEvent(.disconnected(fingerprint: fp))
        }
    }

    fileprivate func handle(_ message: Message?, on c: Connection) {
        switch c.state {
        case .pairing:
            guard case .pairRequest(let token, let name, _)? = message else { return c.close() }
            handlePairRequest(token: token, name: name, on: c)
        case .awaitHello:
            guard let message else { return }  // undecodable: ignored
            if case .fileOpen(let id, let dir) = message {  // a data connection (section 8)
                c.cancelTimer()
                return openData(c, id: id, dir: dir)
            }
            if case .pairRequest(let token, let name, _) = message, pairingToken != nil {
                // A client this host still knows pairs again, e.g. it unpaired while the host
                // could not be told (section 6).
                c.cancelTimer()
                return handlePairRequest(token: token, name: name, on: c)
            }
            guard case .hello(let v, let name, let platform) = message else {
                return c.fail(code: "order")
            }
            guard v == 1 else { return c.fail(code: "version") }
            c.cancelTimer()
            c.state = .control
            c.send(try! Message.hello(v: 1, name: self.name, platform: "macos").frame())
            let fp = c.fingerprint!
            if let old = control[fp], old !== c {
                control[fp] = nil  // so closing it does not report a disconnect
                old.close()
            }
            control[fp] = c
            c.startKeepalive(idle: keepalive.idle, pongTimeout: keepalive.pongTimeout)
            onEvent(.connected(fingerprint: fp, name: name, platform: platform))
        case .control:
            c.startKeepalive(idle: keepalive.idle, pongTimeout: keepalive.pongTimeout)  // any frame shows the client is alive
            guard let message, let fp = c.fingerprint else { return }
            switch message {
            case .ping(let n): c.send(try! Message.pong(n: n).frame())
            case .pong, .hello, .pairRequest, .pairOk, .pairFail, .fileOpen: break
            case .fileOffer(let id, let name, let size): handleOffer(id: id, name: name, size: size, from: fp)
            case .fileResult(let id, let ok, let reason): handleResult(id: id, ok: ok, reason: reason, from: fp)
            case .fileCancel(let id): handleCancel(id: id, from: fp)
            case .unpair:
                forget(fp, tell: false)
                onEvent(.unpaired(fingerprint: fp))
            default: onEvent(.message(fingerprint: fp, message))
            }
        case .handshaking, .data, .closed:
            break
        }
    }

    private func handlePairRequest(token: String, name: String, on c: Connection) {
        guard let expected = pairingToken else { return c.close() }
        let given = Base64URL.decode(token) ?? Data()
        if constantTimeEqual(given, expected) {
            let fp = c.fingerprint!
            paired.insert(fp)
            c.cancelTimer()
            c.state = .awaitHello
            c.startTimer(Host.helloTimeout)
            c.send(try! Message.pairOk(name: self.name).frame())
            onEvent(.paired(fingerprint: fp, name: name))
            closePairingOnQueue()
        } else {
            pairingFailures += 1
            c.sendAndClose(try! Message.pairFail(reason: "token").frame())
            if pairingFailures >= Host.maxPairingFailures { closePairingOnQueue() }
        }
    }
}

/// Compares two byte strings in time that depends only on their lengths.
func constantTimeEqual(_ a: Data, _ b: Data) -> Bool {
    guard a.count == b.count else { return false }
    var diff: UInt8 = 0
    for (x, y) in zip(a, b) { diff |= x ^ y }
    return diff == 0
}

/// One TCP+TLS connection on the host. Used only on the host's queue.
final class Connection: @unchecked Sendable {
    enum State { case handshaking, pairing, awaitHello, control, data, closed }

    let nw: NWConnection
    unowned let host: Host
    var state = State.handshaking
    var fingerprint: String?
    private var pingCount: Int64 = 0
    /// On a data connection after `file.open`: raw bytes go here instead of the frame decoder.
    var rawSink: ((Data) -> Void)?
    var transfer: Transfer?
    /// While true, no further reads are started (a parked data connection waits for its offer).
    var paused = false
    var parkedData = Data()

    func resume() {
        guard paused else { return }
        paused = false
        if state != .closed { receive() }
    }
    private var decoder = FrameDecoder()
    private var timer: DispatchWorkItem?

    init(nw: NWConnection, host: Host) {
        self.nw = nw
        self.host = host
    }

    /// The client's fingerprint and the negotiated ALPN protocol.
    func peerInfo() -> (String, String)? {
        guard let md = nw.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata else { return nil }
        let sec = md.securityProtocolMetadata
        guard sec_protocol_metadata_get_negotiated_tls_protocol_version(sec) == .TLSv13,
              let alpn = sec_protocol_metadata_copy_negotiated_protocol(sec) else { return nil }
        defer { free(UnsafeMutableRawPointer(mutating: alpn)) }
        var leaf: SecCertificate?
        _ = sec_protocol_metadata_access_peer_certificate_chain(sec) { cert in
            if leaf == nil { leaf = sec_certificate_copy_ref(cert).takeRetainedValue() }
        }
        guard let leaf, let fp = try? Fingerprint.of(certificate: leaf) else { return nil }
        return (fp, String(cString: alpn))
    }

    func receive() {
        nw.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, error in
            guard let self, self.state != .closed else { return }
            if let data, !data.isEmpty {
                if let sink = self.rawSink {
                    sink(data)
                } else {
                    self.decoder.append(data)
                    do {
                        while self.state != .closed, self.rawSink == nil, let frame = try self.decoder.next() {
                            guard frame.type == Frame.jsonType else { continue }  // unknown types are skipped
                            self.host.handle(Message.decode(payload: frame.payload), on: self)
                        }
                    } catch {
                        return self.close()  // invalid length
                    }
                    // Bytes after the file.open frame are file data.
                    if let sink = self.rawSink, self.state != .closed {
                        let rest = self.decoder.takeRemaining()
                        if !rest.isEmpty { sink(rest) }
                    }
                }
                if self.state == .closed { return }
            }
            if isComplete || error != nil { return self.close() }
            if self.state != .closed, !self.paused { self.receive() }
        }
    }

    func send(_ frame: Frame) {
        nw.send(content: frame.encoded(), completion: .contentProcessed { _ in })
    }

    /// Sends `error` and closes once it has been written.
    func fail(code: String) {
        sendAndClose(try! Message.error(code: code, msg: nil).frame())
    }

    /// Sends a last frame and closes once it has been written. (`close()` right after `send`
    /// would discard the unsent frame.)
    func sendAndClose(_ frame: Frame) {
        state = .closed
        cancelTimer()
        nw.send(content: frame.encoded(), completion: .contentProcessed { [weak self] _ in self?.close() })
    }

    /// After `idle` seconds without a frame, sends `ping`; closes if nothing arrives within `pongTimeout`.
    func startKeepalive(idle: TimeInterval, pongTimeout: TimeInterval) {
        startTimer(idle) { [weak self] in
            guard let self else { return }
            self.pingCount += 1
            self.send(try! Message.ping(n: self.pingCount).frame())
            self.startTimer(pongTimeout) { [weak self] in self?.close() }
        }
    }

    /// Runs `action` (default: close) after `seconds` on the connection's queue, replacing any
    /// pending timer.
    func startTimer(_ seconds: TimeInterval, then action: (@Sendable () -> Void)? = nil) {
        cancelTimer()
        let item = DispatchWorkItem { [weak self] in
            if let action { action() } else { self?.close() }
        }
        timer = item
        nw.queue?.asyncAfter(deadline: .now() + seconds, execute: item)
    }

    func cancelTimer() {
        timer?.cancel()
        timer = nil
    }

    func close() {
        state = .closed
        cancelTimer()
        nw.cancel()
    }
}
