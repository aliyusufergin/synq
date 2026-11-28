import CryptoKit
import Foundation
import Security

public enum Base64URL {
    public static func encode(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// Strict decode: only base64url characters, no padding.
    public static func decode(_ s: String) -> Data? {
        let allowed = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_")
        guard s.allSatisfy({ allowed.contains($0) }), s.count % 4 != 1 else { return nil }
        var b = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while b.count % 4 != 0 { b.append("=") }
        return Data(base64Encoded: b)
    }
}

/// Device fingerprints, PROTOCOL.md section 2.
public enum Fingerprint {
    public enum FingerprintError: Error { case badCertificate, unsupportedKey }

    /// base64url(SHA-256(SubjectPublicKeyInfo DER)) of a P-256 certificate.
    public static func of(certificateDER der: Data) throws -> String {
        guard let cert = SecCertificateCreateWithData(nil, der as CFData) else { throw FingerprintError.badCertificate }
        return try of(certificate: cert)
    }

    public static func of(certificate cert: SecCertificate) throws -> String {
        guard let key = SecCertificateCopyKey(cert),
              let raw = SecKeyCopyExternalRepresentation(key, nil) as Data?,
              let pub = try? P256.Signing.PublicKey(x963Representation: raw)
        else { throw FingerprintError.unsupportedKey }
        return of(spki: pub.derRepresentation)
    }

    public static func of(spki: Data) -> String {
        Base64URL.encode(Data(SHA256.hash(data: spki)))
    }
}
