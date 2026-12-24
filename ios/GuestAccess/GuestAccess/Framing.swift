import Foundation

/// Splits messages into Bluetooth packets. Each packet starts with one byte:
/// 1 if more packets follow, 0 for the last one.
enum Framing {
    static let maximumMessageSize = 32 * 1024

    enum Failure: Error {
        case malformedPacket
        case messageTooLong
    }

    static func split(_ message: Data, packetSize: Int) -> [Data] {
        let bytes = [UInt8](message)
        let chunk = packetSize - 1
        return stride(from: 0, to: bytes.count, by: chunk).map { start in
            let end = min(start + chunk, bytes.count)
            return Data([end == bytes.count ? 0 : 1] + bytes[start..<end])
        }
    }

    struct Reassembler {
        private var buffer = Data()

        /// Returns the message once its last packet has arrived.
        mutating func feed(_ packet: Data) throws -> Data? {
            guard packet.count >= 2, let marker = packet.first, marker <= 1 else {
                throw Failure.malformedPacket
            }
            buffer += packet.dropFirst()
            guard buffer.count <= maximumMessageSize else { throw Failure.messageTooLong }
            guard marker == 0 else { return nil }
            defer { buffer = Data() }
            return buffer
        }
    }
}
