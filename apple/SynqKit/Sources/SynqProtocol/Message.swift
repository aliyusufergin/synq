import Foundation

/// Messages from PROTOCOL.md section 7.
public enum Message: Equatable, Sendable {
    public enum FileDirection: String, Sendable { case push, pull }

    public struct Notification: Equatable, Sendable {
        public var key: String
        public var pkg: String
        public var app: String
        public var title: String?
        public var text: String?
        public var time: Int64

        public init(key: String, pkg: String, app: String, title: String?, text: String?, time: Int64) {
            self.key = key; self.pkg = pkg; self.app = app
            self.title = title; self.text = text; self.time = time
        }
    }

    case hello(v: Int64, name: String, platform: String)
    case ping(n: Int64)
    case pong(n: Int64)
    case error(code: String, msg: String?)
    case unpair
    case pairRequest(token: String, name: String, platform: String)
    case pairOk(name: String)
    case pairFail(reason: String?)
    case battery(level: Int, charging: Bool)
    case ring(on: Bool)
    case clip(text: String)
    case url(String)
    case notif(Notification)
    case notifGone(key: String)
    case notifDismiss(key: String)
    case fileOffer(id: String, name: String, size: Int64)
    case fileResult(id: String, ok: Bool, reason: String?)
    case fileCancel(id: String)
    case fileOpen(id: String, dir: FileDirection)

    public enum PayloadError: Error { case invalidPayload }

    /// Parses a type 0x01 frame payload into a JSON object.
    /// Throws when it is not UTF-8 JSON whose top level is an object.
    public static func object(fromPayload payload: Data) throws -> [String: Any] {
        // JSONSerialization also accepts UTF-16/32 and a BOM; synq payloads are UTF-8 objects,
        // so the first non-whitespace byte must be "{" and no byte may be NUL (a raw NUL is never
        // valid JSON, and its presence is how UTF-16 sneaks past the UTF-8 check).
        guard payload.first(where: { ![0x20, 0x09, 0x0A, 0x0D].contains($0) }) == UInt8(ascii: "{"),
              !payload.contains(0),
              String(data: payload, encoding: .utf8) != nil,
              let obj = try? JSONSerialization.jsonObject(with: payload),
              let dict = obj as? [String: Any]
        else { throw PayloadError.invalidPayload }
        return dict
    }

    /// Decodes a frame payload. Returns nil when the message must be ignored
    /// (invalid payload, unknown type, missing or wrongly typed field).
    public static func decode(payload: Data) -> Message? {
        guard let obj = try? object(fromPayload: payload) else { return nil }
        return decode(object: obj)
    }

    public static func decode(object o: [String: Any]) -> Message? {
        let f = Fields(o)
        guard let t = f.string("t") else { return nil }
        switch t {
        case "hello":
            guard let v = f.int("v"), let name = f.string("name"), let p = f.string("platform") else { return nil }
            return .hello(v: v, name: name, platform: p)
        case "ping":
            guard let n = f.int("n") else { return nil }
            return .ping(n: n)
        case "pong":
            guard let n = f.int("n") else { return nil }
            return .pong(n: n)
        case "error":
            guard let code = f.string("code"), let msg = f.optString("msg") else { return nil }
            return .error(code: code, msg: msg.value)
        case "pair.request":
            guard let token = f.string("token"), let name = f.string("name"), let p = f.string("platform") else { return nil }
            return .pairRequest(token: token, name: name, platform: p)
        case "pair.ok":
            guard let name = f.string("name") else { return nil }
            return .pairOk(name: name)
        case "pair.fail":
            guard let reason = f.optString("reason") else { return nil }
            return .pairFail(reason: reason.value)
        case "battery":
            guard let level = f.int("level"), (0...100).contains(level), let charging = f.bool("charging") else { return nil }
            return .battery(level: Int(level), charging: charging)
        case "ring":
            guard let on = f.bool("on") else { return nil }
            return .ring(on: on)
        case "clip":
            guard let text = f.string("text") else { return nil }
            return .clip(text: text)
        case "url":
            guard let url = f.string("url") else { return nil }
            return .url(url)
        case "notif":
            guard let key = f.string("key"), let pkg = f.string("pkg"), let app = f.string("app"),
                  let title = f.optString("title"), let text = f.optString("text"), let time = f.int("time")
            else { return nil }
            return .notif(Notification(key: key, pkg: pkg, app: app, title: title.value, text: text.value, time: time))
        case "notif.gone":
            guard let key = f.string("key") else { return nil }
            return .notifGone(key: key)
        case "unpair":
            return .unpair
        case "notif.dismiss":
            guard let key = f.string("key") else { return nil }
            return .notifDismiss(key: key)
        case "file.offer":
            guard let id = f.string("id"), let name = f.string("name"), let size = f.int("size"), size >= 0 else { return nil }
            return .fileOffer(id: id, name: name, size: size)
        case "file.result":
            guard let id = f.string("id"), let ok = f.bool("ok"), let reason = f.optString("reason") else { return nil }
            return .fileResult(id: id, ok: ok, reason: reason.value)
        case "file.cancel":
            guard let id = f.string("id") else { return nil }
            return .fileCancel(id: id)
        case "file.open":
            guard let id = f.string("id"), let d = f.string("dir"), let dir = FileDirection(rawValue: d) else { return nil }
            return .fileOpen(id: id, dir: dir)
        default:
            return nil
        }
    }

    /// The message as a JSON object; absent optionals are left out.
    public var object: [String: Any] {
        var o: [String: Any]
        switch self {
        case let .hello(v, name, platform): o = ["t": "hello", "v": v, "name": name, "platform": platform]
        case let .ping(n): o = ["t": "ping", "n": n]
        case let .pong(n): o = ["t": "pong", "n": n]
        case let .error(code, msg): o = ["t": "error", "code": code]; o["msg"] = msg
        case .unpair: o = ["t": "unpair"]
        case let .pairRequest(token, name, platform): o = ["t": "pair.request", "token": token, "name": name, "platform": platform]
        case let .pairOk(name): o = ["t": "pair.ok", "name": name]
        case let .pairFail(reason): o = ["t": "pair.fail"]; o["reason"] = reason
        case let .battery(level, charging): o = ["t": "battery", "level": level, "charging": charging]
        case let .ring(on): o = ["t": "ring", "on": on]
        case let .clip(text): o = ["t": "clip", "text": text]
        case let .url(url): o = ["t": "url", "url": url]
        case let .notif(n):
            o = ["t": "notif", "key": n.key, "pkg": n.pkg, "app": n.app, "time": n.time]
            o["title"] = n.title; o["text"] = n.text
        case let .notifGone(key): o = ["t": "notif.gone", "key": key]
        case let .notifDismiss(key): o = ["t": "notif.dismiss", "key": key]
        case let .fileOffer(id, name, size): o = ["t": "file.offer", "id": id, "name": name, "size": size]
        case let .fileResult(id, ok, reason): o = ["t": "file.result", "id": id, "ok": ok]; o["reason"] = reason
        case let .fileCancel(id): o = ["t": "file.cancel", "id": id]
        case let .fileOpen(id, dir): o = ["t": "file.open", "id": id, "dir": dir.rawValue]
        }
        return o
    }

    /// UTF-8 JSON payload for a type 0x01 frame.
    public func payload() -> Data {
        // Only strings, integers and booleans are ever stored, so this cannot fail.
        try! JSONSerialization.data(withJSONObject: object, options: [.withoutEscapingSlashes, .sortedKeys])
    }

    /// Throws `FrameError.payloadTooLarge` when the message does not fit in one frame.
    public func frame() throws -> Frame {
        let p = payload()
        guard p.count + 1 <= Frame.maxLength else { throw FrameError.payloadTooLarge }
        return Frame(type: Frame.jsonType, payload: p)
    }
}

/// Strict field access on a JSONSerialization object.
private struct Fields {
    let o: [String: Any]
    init(_ o: [String: Any]) { self.o = o }

    /// Wrapper so "present and valid (maybe null)" differs from "wrongly typed".
    struct Opt<T> { let value: T? }

    func string(_ k: String) -> String? { o[k] as? String }

    func optString(_ k: String) -> Opt<String>? {
        guard let v = o[k], !(v is NSNull) else { return Opt(value: nil) }
        guard let s = v as? String else { return nil }
        return Opt(value: s)
    }

    func bool(_ k: String) -> Bool? {
        guard let n = o[k] as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID() else { return nil }
        return n.boolValue
    }

    func int(_ k: String) -> Int64? {
        guard let n = o[k] as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
              !CFNumberIsFloatType(n) else { return nil }
        // Large literals arrive as NSDecimalNumber or UInt64; int64Value would wrap them.
        let d = n.decimalValue
        guard d >= Decimal(Int64.min), d <= Decimal(Int64.max) else { return nil }
        let v = n.int64Value
        guard Decimal(v) == d else { return nil }
        return v
    }
}
