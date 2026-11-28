import CryptoKit
import Foundation
import Testing
@testable import SynqHost
import SynqProtocol

@Suite struct DeviceIdentityTests {
    @Test func certificateCarriesTheKey() throws {
        let id = try DeviceIdentity.generate()
        #expect(try Fingerprint.of(certificateDER: id.certificateDER) == id.fingerprint)
        #expect(id.fingerprint.count == 43)
    }

    @Test func fingerprintIsStableAcrossLaunches() throws {
        let key = P256.Signing.PrivateKey()
        let a = try DeviceIdentity(privateKey: key)
        let b = try DeviceIdentity(privateKey: key)
        #expect(a.fingerprint == b.fingerprint)
        #expect(a.certificateDER != b.certificateDER)  // new serial and signature
    }

    @Test func constantTimeCompare() {
        #expect(constantTimeEqual(Data([1, 2, 3]), Data([1, 2, 3])))
        #expect(!constantTimeEqual(Data([1, 2, 3]), Data([1, 2, 4])))
        #expect(!constantTimeEqual(Data([1, 2]), Data([1, 2, 3])))
    }
}
