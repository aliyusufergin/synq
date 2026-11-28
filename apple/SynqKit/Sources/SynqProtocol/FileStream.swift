import CryptoKit
import Foundation

/// Receives the raw part of a data connection (PROTOCOL.md section 8): exactly `size` bytes,
/// then their 32-byte SHA-256. Feed bytes with `consume`; file bytes come back to be written.
public struct FileStreamReceiver {
    public enum StreamError: Error, Equatable { case hashMismatch, truncated, tooMuchData }

    public let size: Int64
    public private(set) var received: Int64 = 0
    private var hasher = SHA256()
    private var trailer = Data()

    public init(size: Int64) { self.size = size }

    public var isComplete: Bool { received == size && trailer.count == 32 }

    /// Returns the part of `data` that belongs to the file. Throws `hashMismatch` when the trailer
    /// is complete and wrong, `tooMuchData` when bytes arrive after the trailer.
    public mutating func consume(_ data: Data) throws -> Data {
        var rest = data[...]
        var fileBytes = Data()
        if received < size {
            let n = Int(min(Int64(rest.count), size - received))
            fileBytes = Data(rest.prefix(n))
            hasher.update(data: fileBytes)
            received += Int64(n)
            rest = rest.dropFirst(n)
        }
        if !rest.isEmpty {
            let need = 32 - trailer.count
            guard rest.count <= need else { throw StreamError.tooMuchData }
            trailer.append(contentsOf: rest)
            if trailer.count == 32, Data(hasher.finalize()) != trailer { throw StreamError.hashMismatch }
        }
        return fileBytes
    }

    /// Call when the connection ends.
    public func finish() throws {
        guard isComplete else { throw StreamError.truncated }
    }
}

/// Produces the 32-byte trailer for a sent file.
public struct FileStreamSender {
    private var hasher = SHA256()
    public init() {}
    public mutating func update(_ data: Data) { hasher.update(data: data) }
    public func trailer() -> Data { Data(hasher.finalize()) }
}
