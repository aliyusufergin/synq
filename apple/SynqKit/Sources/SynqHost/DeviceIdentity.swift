import CryptoKit
import Foundation
import Security
import SynqProtocol

/// This device's long-lived key pair and self-signed certificate (PROTOCOL.md section 2).
///
/// Only the private key needs storing: the certificate is rebuilt from it on every launch.
/// Its signature differs each time, but the fingerprint covers only the public key, so it stays
/// the same.
public struct DeviceIdentity: @unchecked Sendable {
    public let privateKey: P256.Signing.PrivateKey
    public let certificateDER: Data
    public let fingerprint: String
    public let secIdentity: SecIdentity

    public enum IdentityError: Error { case certificate, key, identity }

    public init(privateKey: P256.Signing.PrivateKey) throws {
        self.privateKey = privateKey
        certificateDER = try SelfSignedCertificate.make(privateKey: privateKey)
        fingerprint = Fingerprint.of(spki: privateKey.publicKey.derRepresentation)
        guard let cert = SecCertificateCreateWithData(nil, certificateDER as CFData) else {
            throw IdentityError.certificate
        }
        let attrs: [CFString: Any] = [kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom,
                                      kSecAttrKeyClass: kSecAttrKeyClassPrivate]
        guard let key = SecKeyCreateWithData(privateKey.x963Representation as CFData, attrs as CFDictionary, nil)
        else { throw IdentityError.key }
        guard let identity = SecIdentityCreate(nil, cert, key) else { throw IdentityError.identity }
        secIdentity = identity
    }

    public static func generate() throws -> DeviceIdentity {
        try DeviceIdentity(privateKey: P256.Signing.PrivateKey())
    }
}

/// Minimal DER writer for the one certificate shape synq needs.
enum SelfSignedCertificate {
    private static let ecdsaWithSHA256: [UInt8] = [0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02]
    private static let commonName: [UInt8] = [0x06, 0x03, 0x55, 0x04, 0x03]
    private static let keyUsage: [UInt8] = [0x06, 0x03, 0x55, 0x1D, 0x0F]

    static func make(privateKey: P256.Signing.PrivateKey) throws -> Data {
        var serial = [UInt8](repeating: 0, count: 16)
        guard SecRandomCopyBytes(kSecRandomDefault, serial.count, &serial) == errSecSuccess else {
            throw DeviceIdentity.IdentityError.certificate
        }
        serial[0] = (serial[0] & 0x7F) | 0x01  // positive and minimal
        let algorithm = tlv(0x30, ecdsaWithSHA256)
        let name = tlv(0x30, tlv(0x31, tlv(0x30, commonName + tlv(0x0C, Array("synq".utf8)))))
        // Validity carries no meaning in synq; fixed dates keep the encoding simple (UTCTime).
        let validity = tlv(0x30, tlv(0x17, Array("250101000000Z".utf8)) + tlv(0x17, Array("491231235959Z".utf8)))
        // KeyUsage critical digitalSignature: TLS stacks check it against the ECDSA signature.
        let ku = tlv(0x30, keyUsage + [0x01, 0x01, 0xFF] + tlv(0x04, [0x03, 0x02, 0x07, 0x80]))
        let extensions = tlv(0xA3, tlv(0x30, ku))
        let tbs = tlv(0x30,
                      tlv(0xA0, [0x02, 0x01, 0x02]) + tlv(0x02, serial) + algorithm + name + validity + name
                          + Array(privateKey.publicKey.derRepresentation) + extensions)
        let signature = try privateKey.signature(for: Data(tbs)).derRepresentation
        return Data(tlv(0x30, tbs + algorithm + tlv(0x03, [0x00] + Array(signature))))
    }

    static func tlv(_ tag: UInt8, _ value: [UInt8]) -> [UInt8] {
        let n = value.count
        let length: [UInt8]
        if n < 0x80 { length = [UInt8(n)] }
        else if n <= 0xFF { length = [0x81, UInt8(n)] }
        else { length = [0x82, UInt8(n >> 8), UInt8(n & 0xFF)] }
        return [tag] + length + value
    }
}
