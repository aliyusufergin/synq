import Foundation

/// A frame as defined in PROTOCOL.md section 5.
public struct Frame: Equatable, Sendable {
    public static let jsonType: UInt8 = 0x01
    /// Largest valid value of the length field (type byte + 1 MiB payload).
    public static let maxLength = 1 + 1024 * 1024

    public var type: UInt8
    public var payload: Data

    public init(type: UInt8, payload: Data) {
        self.type = type
        self.payload = payload
    }

    public func encoded() -> Data {
        precondition(payload.count + 1 <= Frame.maxLength, "frame payload too large")
        var out = Data(capacity: 5 + payload.count)
        let length = UInt32(1 + payload.count)
        out.append(UInt8(length >> 24))
        out.append(UInt8((length >> 16) & 0xFF))
        out.append(UInt8((length >> 8) & 0xFF))
        out.append(UInt8(length & 0xFF))
        out.append(type)
        out.append(payload)
        return out
    }
}

public enum FrameError: Error, Equatable {
    /// Length field is 0 or above `Frame.maxLength`. The connection must be closed.
    case invalidLength
    /// The stream ended inside a frame.
    case truncated
    /// A message is too large to send in one frame. Nothing was sent.
    case payloadTooLarge
}

/// Incremental frame decoder. Feed bytes as they arrive with `append`, then call `next`
/// until it returns nil.
public struct FrameDecoder: Sendable {
    private var buffer = Data()

    public init() {}

    public mutating func append(_ data: Data) {
        buffer.append(data)
    }

    /// Number of buffered bytes not yet returned as frames.
    public var bufferedCount: Int { buffer.count }

    /// Returns the next complete frame, or nil if more bytes are needed.
    /// Throws `invalidLength` as soon as a bad header is seen, without waiting for the payload.
    public mutating func next() throws -> Frame? {
        guard buffer.count >= 4 else { return nil }
        let start = buffer.startIndex
        let length = Int(buffer[start]) << 24 | Int(buffer[start + 1]) << 16
            | Int(buffer[start + 2]) << 8 | Int(buffer[start + 3])
        guard length >= 1, length <= Frame.maxLength else { throw FrameError.invalidLength }
        guard buffer.count >= 4 + length else { return nil }
        let type = buffer[start + 4]
        let payload = Data(buffer[(start + 5)..<(start + 4 + length)])
        buffer = Data(buffer[(start + 4 + length)...])
        return Frame(type: type, payload: payload)
    }

    /// Call when the stream has ended. Throws `truncated` if a partial frame is buffered.
    public func finish() throws {
        if !buffer.isEmpty { throw FrameError.truncated }
    }

    /// Removes and returns all buffered bytes (used on a data connection after the header frame).
    public mutating func takeRemaining() -> Data {
        defer { buffer = Data() }
        return buffer
    }
}
