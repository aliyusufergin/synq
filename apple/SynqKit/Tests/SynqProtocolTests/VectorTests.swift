import Foundation
import Testing
@testable import SynqProtocol

/// Runs every case in protocol/vectors against this implementation.
private let vectorsDir = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent()  // SynqProtocolTests
    .deletingLastPathComponent()  // Tests
    .deletingLastPathComponent()  // SynqKit
    .deletingLastPathComponent()  // apple
    .deletingLastPathComponent()  // repo root
    .appendingPathComponent("protocol/vectors")

private func load(_ name: String) throws -> [String: Any] {
    let data = try Data(contentsOf: vectorsDir.appendingPathComponent(name))
    return try JSONSerialization.jsonObject(with: data) as! [String: Any]
}

private func hex(_ s: String) -> Data {
    var d = Data(capacity: s.count / 2)
    var i = s.startIndex
    while i < s.endIndex {
        let j = s.index(i, offsetBy: 2)
        d.append(UInt8(s[i..<j], radix: 16)!)
        i = j
    }
    return d
}

private func decodeAll(_ data: Data) throws -> [Frame] {
    var dec = FrameDecoder()
    dec.append(data)
    var out: [Frame] = []
    while let f = try dec.next() { out.append(f) }
    try dec.finish()
    return out
}

@Suite struct FrameVectors {
    @Test func valid() throws {
        let v = try load("frames.json")
        #expect(v["max_length"] as! Int == Frame.maxLength)
        for c in v["valid"] as! [[String: Any]] {
            let frames = try decodeAll(hex(c["hex"] as! String))
            #expect(frames.count == 1, "\(c["name"]!)")
            let f = frames[0]
            #expect(Int(f.type) == c["type"] as! Int)
            let expected = (c["payload"] as? String).map { Data($0.utf8) } ?? hex(c["payload_hex"] as! String)
            #expect(f.payload == expected, "\(c["name"]!)")
            #expect(f.encoded() == hex(c["hex"] as! String), "re-encode \(c["name"]!)")
            if f.type == Frame.jsonType { _ = try Message.object(fromPayload: f.payload) }
        }
    }

    @Test func stream() throws {
        let s = try load("frames.json")["stream"] as! [String: Any]
        let payloads = try decodeAll(hex(s["hex"] as! String))
            .filter { $0.type == Frame.jsonType }
            .map { String(data: $0.payload, encoding: .utf8)! }
        #expect(payloads == s["expect"] as! [String])
    }

    @Test func streamByteByByte() throws {
        let s = try load("frames.json")["stream"] as! [String: Any]
        var dec = FrameDecoder()
        var n = 0
        for b in hex(s["hex"] as! String) {
            dec.append(Data([b]))
            while try dec.next() != nil { n += 1 }
        }
        try dec.finish()
        #expect(n == 3)
    }

    @Test func maxLengthHeaderAccepted() throws {
        let m = try load("frames.json")["max_length_frame"] as! [String: Any]
        var dec = FrameDecoder()
        dec.append(hex(m["header_hex"] as! String))
        #expect(try dec.next() == nil)  // valid header, waits for payload
        dec.append(Data(count: m["payload_length"] as! Int))
        let f = try #require(try dec.next())
        #expect(Int(f.type) == m["type"] as! Int)
    }

    @Test func invalid() throws {
        for c in try load("frames.json")["invalid"] as! [[String: Any]] {
            let name = c["name"] as! String
            let data = hex(c["hex"] as! String)
            switch c["error"] as! String {
            case "invalid_length":
                #expect(throws: FrameError.invalidLength, "\(name)") { _ = try decodeAll(data) }
            case "truncated":
                #expect(throws: FrameError.truncated, "\(name)") { _ = try decodeAll(data) }
            case "invalid_payload":
                let f = try decodeAll(data)[0]
                #expect(throws: Message.PayloadError.self, "\(name)") { _ = try Message.object(fromPayload: f.payload) }
                #expect(Message.decode(payload: f.payload) == nil)
            default:
                Issue.record("unknown error kind in \(name)")
            }
        }
    }
}

@Suite struct MessageVectors {
    @Test func valid() throws {
        for c in try load("messages.json")["valid"] as! [[String: Any]] {
            let name = c["name"] as! String
            let msg = try #require(Message.decode(payload: Data((c["json"] as! String).utf8)), "\(name)")
            var expect = c["expect"] as! [String: Any]
            expect = expect.filter { !($0.value is NSNull) }
            #expect(NSDictionary(dictionary: msg.object).isEqual(to: expect), "\(name): \(msg.object)")
            // Round trip through our own encoder.
            #expect(Message.decode(payload: try msg.frame().payload) == msg, "round trip \(name)")
        }
    }

    @Test func tooLargeToSend() throws {
        let big = Message.clip(text: String(repeating: "a", count: Frame.maxLength))
        #expect(throws: FrameError.payloadTooLarge) { _ = try big.frame() }
        let fits = Message.clip(text: String(repeating: "a", count: Frame.maxLength - 1 - 30))
        #expect(try fits.frame().encoded().count <= 4 + Frame.maxLength)
    }

    @Test func ignored() throws {
        for c in try load("messages.json")["ignored"] as! [[String: Any]] {
            #expect(Message.decode(payload: Data((c["json"] as! String).utf8)) == nil, "\(c["name"]!)")
        }
    }
}

@Suite struct IdentityVectors {
    @Test func fingerprint() throws {
        let v = try load("fingerprint.json")
        let der = Data(base64Encoded: v["cert_der_base64"] as! String)!
        #expect(try Fingerprint.of(certificateDER: der) == v["fingerprint"] as! String)
        let spki = Data(base64Encoded: v["spki_der_base64"] as! String)!
        #expect(Fingerprint.of(spki: spki) == v["fingerprint"] as! String)
        for r in v["rejected"] as! [[String: Any]] {
            let der = Data(base64Encoded: r["cert_der_base64"] as! String)!
            #expect(throws: Fingerprint.FingerprintError.self, "\(r["name"]!)") { _ = try Fingerprint.of(certificateDER: der) }
        }
    }
}

@Suite struct PairingVectors {
    @Test func valid() throws {
        for c in try load("pairing_uri.json")["valid"] as! [[String: Any]] {
            let e = c["expect"] as! [String: Any]
            let p = try PairingURI.parse(c["uri"] as! String)
            #expect(p.fingerprint == e["fp"] as! String)
            #expect(p.token == e["token"] as! String)
            #expect(Int(p.port) == e["port"] as! Int)
            #expect(p.hosts == e["hosts"] as! [String])
            #expect(p.name == e["name"] as? String)
            #expect(try PairingURI.parse(p.string) == p, "round trip")
        }
    }

    @Test func invalid() throws {
        for c in try load("pairing_uri.json")["invalid"] as! [[String: Any]] {
            let expected: PairingURI.ParseError = (c["error"] as! String) == "unsupported" ? .unsupported : .invalid
            #expect(throws: expected, "\(c["name"]!)") { _ = try PairingURI.parse(c["uri"] as! String) }
        }
    }
}

@Suite struct FileVectors {
    @Test func names() throws {
        for c in try load("filenames.json")["cases"] as! [[String: Any]] {
            #expect(FileName.sanitize(c["in"] as! String) == c["out"] as! String, "\(c["in"]!)")
        }
    }

    private func receive(_ streamHex: String, chunk: Int) throws -> Data {
        let v = try load("filestream.json")
        let stream = hex(streamHex)
        var dec = FrameDecoder()
        var rx = FileStreamReceiver(size: Int64(v["size"] as! Int))
        var header: Message?
        var file = Data()
        var i = 0
        while i < stream.count {
            let piece = stream[i..<min(i + chunk, stream.count)]
            i += chunk
            if header == nil {
                dec.append(Data(piece))
                if let f = try dec.next() {
                    header = Message.decode(payload: f.payload)
                    file.append(try rx.consume(dec.takeRemaining()))
                }
            } else {
                file.append(try rx.consume(Data(piece)))
            }
        }
        try rx.finish()
        #expect(header == .fileOpen(id: v["id"] as! String, dir: .push))
        return file
    }

    @Test func stream() throws {
        let v = try load("filestream.json")
        for chunk in [1, 7, 4096, 1 << 20] {
            #expect(try receive(v["stream_hex"] as! String, chunk: chunk) == hex(v["data_hex"] as! String))
        }
        var s = FileStreamSender()
        s.update(hex(v["data_hex"] as! String))
        #expect(s.trailer() == hex(v["sha256_hex"] as! String))
    }

    @Test func tampered() throws {
        let v = try load("filestream.json")
        #expect(throws: FileStreamReceiver.StreamError.hashMismatch) {
            _ = try receive(v["tampered_hex"] as! String, chunk: 100)
        }
    }
}
