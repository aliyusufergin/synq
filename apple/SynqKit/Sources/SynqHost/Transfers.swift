import Foundation
import Network
import Security
import SynqProtocol

/// One file on its way, in either direction (PROTOCOL.md section 8). Host queue only.
final class Transfer {
    let id: String
    let fingerprint: String
    /// The name as offered (sanitized only when the file is placed).
    let name: String
    let size: Int64
    /// True when the host sends (the client pulls).
    let outgoing: Bool
    /// Outgoing: the file to send. Incoming: the temporary file being written.
    var url: URL?
    var handle: FileHandle?
    var receiver: FileStreamReceiver?
    var sender = FileStreamSender()
    var expiry: DispatchWorkItem?
    var connection: Connection?
    var moved: Int64 = 0
    var lastProgress: Int64 = 0
    /// All bytes written (outgoing: trailer sent, waiting for the client's `file.result`).
    var streamed = false
    var finished = false

    init(id: String, fingerprint: String, name: String, size: Int64, outgoing: Bool) {
        self.id = id; self.fingerprint = fingerprint; self.name = name; self.size = size; self.outgoing = outgoing
    }
}

extension Host {
    /// An offer that is not opened within this time expires (section 8).
    static let offerLifetime: TimeInterval = 60
    /// How long a data connection may wait for its `file.offer` to arrive on the control connection.
    static let parkTimeout: TimeInterval = 5
    /// A data connection with no bytes moving for this long is dropped.
    static let dataIdleTimeout: TimeInterval = 30
    static let chunkSize = 1 << 20
    static let progressStep: Int64 = 4 << 20

    // MARK: - Public API

    /// Offers a file to a connected client. Returns the transfer id, or nil if the client is not
    /// connected or the file can't be read. The outcome arrives as `.fileSent` or `.fileFailed`.
    public func offerFile(_ url: URL, to fingerprint: String) -> String? {
        queue.sync {
            guard let c = control[fingerprint],
                  let size = (try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]))
                      .flatMap({ $0.isRegularFile == true ? $0.fileSize : nil })
            else { return nil }
            let id = Host.newTransferID()
            let t = Transfer(id: id, fingerprint: fingerprint, name: url.lastPathComponent, size: Int64(size), outgoing: true)
            t.url = url
            transfers[id] = t
            armExpiry(t)
            c.send(try! Message.fileOffer(id: id, name: t.name, size: t.size).frame())
            return id
        }
    }

    /// Abandons a transfer in either direction and tells the client.
    public func cancelFile(_ id: String) {
        queue.async {
            guard let t = self.transfers[id], !t.finished else { return }
            self.control[t.fingerprint]?.send(try! Message.fileCancel(id: id).frame())
            self.failTransfer(t, reason: "cancelled", notify: true)
        }
    }

    static func newTransferID() -> String {
        var bytes = Data(count: 16)
        let ok = bytes.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
        precondition(ok == errSecSuccess)
        return Base64URL.encode(bytes)
    }

    // MARK: - Control messages

    func handleOffer(id: String, name: String, size: Int64, from fp: String) {
        guard id.count == 22, Base64URL.decode(id)?.count == 16, transfers[id] == nil, size >= 0 else {
            control[fp]?.send(try! Message.fileResult(id: id, ok: false, reason: "id").frame())
            return
        }
        let free = (try? downloads.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?
            .volumeAvailableCapacityForImportantUsage ?? Int64.max
        guard size < free else {
            control[fp]?.send(try! Message.fileResult(id: id, ok: false, reason: "space").frame())
            return
        }
        let t = Transfer(id: id, fingerprint: fp, name: name, size: size, outgoing: false)
        transfers[id] = t
        armExpiry(t)
        onEvent(.fileIncoming(fingerprint: fp, id: id, name: FileName.sanitize(name), size: size))
        if let c = parked.removeValue(forKey: id) {
            if c.fingerprint == fp { startReceiving(t, on: c) } else { c.close() }
        }
    }

    func handleResult(id: String, ok: Bool, reason: String?, from fp: String) {
        guard let t = transfers[id], t.outgoing, t.fingerprint == fp, !t.finished else { return }
        if ok && t.streamed {
            finish(t)
            onEvent(.fileSent(fingerprint: fp, id: id))
        } else {
            failTransfer(t, reason: ok ? "incomplete" : (reason ?? "refused"), notify: true)
        }
    }

    func handleCancel(id: String, from fp: String) {
        guard let t = transfers[id], t.fingerprint == fp, !t.finished else { return }
        failTransfer(t, reason: "cancelled", notify: true)
    }

    // MARK: - Data connections

    func openData(_ c: Connection, id: String, dir: Message.FileDirection) {
        c.state = .data
        guard let t = transfers[id] else {
            // The offer may still be on its way on the control connection.
            guard dir == .push, parked[id] == nil else { return c.close() }
            parked[id] = c
            // Stop reading until the offer is here; what was already read is kept.
            c.paused = true
            c.rawSink = { [weak c] data in c?.parkedData.append(data) }
            c.startTimer(Host.parkTimeout)
            return
        }
        guard t.fingerprint == c.fingerprint, t.connection == nil, !t.finished,
              t.outgoing == (dir == .pull) else { return c.close() }
        if t.outgoing { startSending(t, on: c) } else { startReceiving(t, on: c) }
    }

    private func startReceiving(_ t: Transfer, on c: Connection) {
        t.expiry?.cancel()
        t.connection = c
        c.transfer = t
        do {
            let dir = try FileManager.default.url(for: .itemReplacementDirectory, in: .userDomainMask,
                                                  appropriateFor: downloads, create: true)
            let tmp = dir.appendingPathComponent("incoming")  // never derived from the received name
            guard FileManager.default.createFile(atPath: tmp.path, contents: nil) else { throw CocoaError(.fileWriteUnknown) }
            t.url = tmp
            t.handle = try FileHandle(forWritingTo: tmp)
        } catch {
            return failTransfer(t, reason: "write", notify: true, tellClient: true)
        }
        t.receiver = FileStreamReceiver(size: t.size)
        c.startTimer(Host.dataIdleTimeout)
        c.rawSink = { [weak self, weak t, weak c] data in
            guard let self, let t, let c else { return }
            self.receiveData(data, for: t, on: c)
        }
        if !c.parkedData.isEmpty {
            let early = c.parkedData
            c.parkedData = Data()
            receiveData(early, for: t, on: c)
        }
        c.resume()
    }

    private func receiveData(_ data: Data, for t: Transfer, on c: Connection) {
        guard !t.finished, var r = t.receiver else { return }
        c.startTimer(Host.dataIdleTimeout)
        do {
            let fileBytes = try r.consume(data)
            t.receiver = r
            if !fileBytes.isEmpty { try t.handle?.write(contentsOf: fileBytes) }
            t.moved = r.received
            reportProgress(t)
            if r.isComplete { try placeReceived(t) }
        } catch FileStreamReceiver.StreamError.hashMismatch {
            failTransfer(t, reason: "hash", notify: true, tellClient: true)
        } catch FileStreamReceiver.StreamError.tooMuchData {
            failTransfer(t, reason: "size", notify: true, tellClient: true)
        } catch {
            failTransfer(t, reason: "write", notify: true, tellClient: true)
        }
    }

    /// Moves a verified file into Downloads under its sanitized name, never replacing a file.
    private func placeReceived(_ t: Transfer) throws {
        try t.handle?.close()
        t.handle = nil
        guard let tmp = t.url else { throw CocoaError(.fileNoSuchFile) }
        let safe = FileName.sanitize(t.name)
        let dot = safe.lastIndex(of: ".").flatMap { $0 == safe.startIndex ? nil : $0 }
        let stem = dot.map { String(safe[..<$0]) } ?? safe
        let ext = dot.map { String(safe[$0...]) } ?? ""
        for n in 0..<10_000 {
            // The suffix must not push a name that is already at the limit past 255 bytes.
            var base = stem
            while n > 0, "\(base) (\(n))\(ext)".utf8.count > 255, !base.isEmpty { base.removeLast() }
            let candidate = n == 0 ? safe : "\(base) (\(n))\(ext)"
            let dst = downloads.appendingPathComponent(candidate, isDirectory: false)
            // Exclusive rename: fails instead of replacing (section 8).
            if renamex_np(tmp.path, dst.path, UInt32(RENAME_EXCL)) == 0 {
                try? FileManager.default.removeItem(at: tmp.deletingLastPathComponent())
                t.url = nil
                finish(t)
                control[t.fingerprint]?.send(try! Message.fileResult(id: t.id, ok: true, reason: nil).frame())
                onEvent(.fileReceived(fingerprint: t.fingerprint, id: t.id, url: dst))
                return
            }
            guard errno == EEXIST else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        }
        throw POSIXError(.EEXIST)
    }

    private func startSending(_ t: Transfer, on c: Connection) {
        t.expiry?.cancel()
        t.connection = c
        c.transfer = t
        guard let url = t.url, let h = try? FileHandle(forReadingFrom: url) else {
            return failTransfer(t, reason: "read", notify: true, tellClient: true)
        }
        t.handle = h
        // The client sends nothing more on this connection; anything it does send is ignored.
        c.rawSink = { _ in }
        pump(t, on: c)
    }

    /// Writes the next chunk once the previous one has been handed to the network (backpressure).
    private func pump(_ t: Transfer, on c: Connection) {
        guard !t.finished, let h = t.handle else { return }
        c.startTimer(Host.dataIdleTimeout)
        let chunk: Data
        do {
            chunk = try h.read(upToCount: min(Host.chunkSize, Int(max(0, t.size - t.moved)))) ?? Data()
        } catch {
            return failTransfer(t, reason: "read", notify: true, tellClient: true)
        }
        // At the offered size, the file must also end there: one that grew would arrive cut off.
        if chunk.isEmpty, t.moved == t.size, let more = try? h.read(upToCount: 1), !more.isEmpty {
            return failTransfer(t, reason: "file changed", notify: true, tellClient: true)
        }
        if chunk.isEmpty {
            guard t.moved == t.size else { return failTransfer(t, reason: "file changed", notify: true, tellClient: true) }
            try? h.close()
            t.handle = nil
            t.streamed = true
            // Now the client checks the hash and answers with file.result on the control connection.
            c.nw.send(content: t.sender.trailer(), completion: .contentProcessed { [weak self] error in
                if error != nil, let self, !t.finished { self.failTransfer(t, reason: "connection closed", notify: true) }
            })
            c.startTimer(Host.dataIdleTimeout)
            return
        }
        t.sender.update(chunk)
        t.moved += Int64(chunk.count)
        c.nw.send(content: chunk, completion: .contentProcessed { [weak self, weak c] error in
            guard let self, let c else { return }
            if error != nil { return self.failTransfer(t, reason: "connection closed", notify: true) }
            self.reportProgress(t)
            self.pump(t, on: c)
        })
    }

    /// A sent file is complete once the client answers on the control connection, which may
    /// come after it has closed the data connection.
    func dataConnectionClosed(_ t: Transfer) {
        guard t.outgoing, t.streamed else { return failTransfer(t, reason: "connection closed", notify: true) }
        t.connection = nil
        let item = DispatchWorkItem { [weak self, weak t] in
            guard let self, let t, !t.finished else { return }
            self.failTransfer(t, reason: "no answer", notify: true)
        }
        t.expiry = item
        queue.asyncAfter(deadline: .now() + Host.dataIdleTimeout, execute: item)
    }

    // MARK: - Common

    private func reportProgress(_ t: Transfer) {
        guard t.moved - t.lastProgress >= Host.progressStep || t.moved == t.size else { return }
        t.lastProgress = t.moved
        onEvent(.fileProgress(id: t.id, bytes: t.moved))
    }

    private func armExpiry(_ t: Transfer) {
        let item = DispatchWorkItem { [weak self, weak t] in
            guard let self, let t, t.connection == nil, !t.finished else { return }
            self.failTransfer(t, reason: "expired", notify: true)
        }
        t.expiry = item
        queue.asyncAfter(deadline: .now() + Host.offerLifetime, execute: item)
    }

    private func finish(_ t: Transfer) {
        t.finished = true
        t.expiry?.cancel()
        transfers[t.id] = nil
        if let c = t.connection {
            c.transfer = nil
            c.close()
        }
    }

    /// Ends a transfer: closes its data connection and deletes a partial file.
    func failTransfer(_ t: Transfer, reason: String, notify: Bool, tellClient: Bool = false) {
        guard !t.finished else { return }
        t.finished = true
        t.expiry?.cancel()
        transfers[t.id] = nil
        try? t.handle?.close()
        t.handle = nil
        if !t.outgoing, let tmp = t.url {
            try? FileManager.default.removeItem(at: tmp.deletingLastPathComponent())
        }
        if tellClient, !t.outgoing {
            control[t.fingerprint]?.send(try! Message.fileResult(id: t.id, ok: false, reason: reason).frame())
        } else if tellClient {
            control[t.fingerprint]?.send(try! Message.fileCancel(id: t.id).frame())
        }
        if let c = t.connection {
            c.transfer = nil
            c.close()
        }
        if notify { onEvent(.fileFailed(fingerprint: t.fingerprint, id: t.id, reason: reason)) }
    }
}
