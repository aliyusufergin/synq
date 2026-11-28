import Foundation

/// The pairing URI shown as a QR code, PROTOCOL.md section 6.
public struct PairingURI: Equatable, Sendable {
    public var fingerprint: String
    public var token: String
    public var port: UInt16
    public var hosts: [String]
    public var name: String?

    public enum ParseError: Error, Equatable { case invalid, unsupported }

    public init(fingerprint: String, token: String, port: UInt16, hosts: [String], name: String?) {
        self.fingerprint = fingerprint; self.token = token; self.port = port
        self.hosts = hosts; self.name = name
    }

    public static func parse(_ string: String) throws -> PairingURI {
        guard let c = URLComponents(string: string), c.scheme == "synq", c.host == "pair",
              c.path.isEmpty || c.path == "/", let items = c.queryItems
        else { throw ParseError.invalid }
        var q: [String: String] = [:]
        for item in items where q[item.name] == nil { q[item.name] = item.value ?? "" }

        guard let v = q["v"], let vi = Int(v), String(vi) == v else { throw ParseError.invalid }
        guard vi == 1 else { throw ParseError.unsupported }
        guard let fp = q["fp"], fp.count == 43, Base64URL.decode(fp)?.count == 32,
              let t = q["t"], t.count == 22, Base64URL.decode(t)?.count == 16,
              let p = q["p"], p.allSatisfy(\.isASCII), p.allSatisfy(\.isNumber), let port = UInt16(p), port > 0,
              let h = q["h"]
        else { throw ParseError.invalid }
        let hosts = h.split(separator: ",", omittingEmptySubsequences: false).map(String.init)
        guard !hosts.isEmpty, hosts.allSatisfy({ !$0.isEmpty }) else { throw ParseError.invalid }
        return PairingURI(fingerprint: fp, token: t, port: port, hosts: hosts, name: q["n"])
    }

    public var string: String {
        var c = URLComponents()
        c.scheme = "synq"
        c.host = "pair"
        var items = [
            URLQueryItem(name: "v", value: "1"),
            URLQueryItem(name: "fp", value: fingerprint),
            URLQueryItem(name: "t", value: token),
            URLQueryItem(name: "p", value: String(port)),
            URLQueryItem(name: "h", value: hosts.joined(separator: ",")),
        ]
        if let name { items.append(URLQueryItem(name: "n", value: name)) }
        c.queryItems = items
        // URLComponents leaves some characters (e.g. "'") unescaped; that is valid in a query.
        return c.string!
    }
}
