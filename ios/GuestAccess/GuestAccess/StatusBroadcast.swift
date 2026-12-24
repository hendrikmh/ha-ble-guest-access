import CommonCrypto
import CryptoKit
import Foundation

/// How to read this device's status broadcasts, as the house sends it.
struct BroadcastMessage: Decodable {
    /// One value in a packet: a choice from `values`, or a number that starts at
    /// `min` and has `count` possible values with `step` between them.
    struct Field: Decodable {
        let id: String
        let key: String
        let values: [String]?
        let min: Double?
        let step: Double?
        let count: Int?
    }

    let key: Data
    let fields: [Field]
}

/// Reads the states that the house broadcasts while there is no connection.
/// See "Status broadcasts" in protocol/PROTOCOL.md.
struct StatusReader {
    enum Value: Equatable {
        case text(String)
        case number(Double)
    }

    /// The values of one function by key; nil if the house does not know one.
    typealias Reading = [String: Value?]

    static let packetSize = 13

    private let fields: [BroadcastMessage.Field]
    private let encryptionKey: Data
    private let authenticationKey: SymmetricKey
    private var counter = 0

    init(_ message: BroadcastMessage) {
        fields = message.fields
        let key = SymmetricKey(data: message.key)
        encryptionKey = Self.derive("encryption", from: key)
        authenticationKey = SymmetricKey(data: Self.derive("authentication", from: key))
    }

    private static func derive(_ purpose: String, from key: SymmetricKey) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: Data(purpose.utf8), using: key))
    }

    /// AES-256 in counter mode, which CryptoKit does not offer.
    private func decrypt(_ states: ArraySlice<UInt8>, clear: ArraySlice<UInt8>) -> [UInt8]? {
        let block = Array(clear) + [UInt8](repeating: 0, count: kCCBlockSizeAES128 - clear.count)
        let input = Array(states)
        var output = [UInt8](repeating: 0, count: input.count)
        var cryptor: CCCryptorRef?
        let key = [UInt8](encryptionKey)
        guard CCCryptorCreateWithMode(
            CCOperation(kCCDecrypt), CCMode(kCCModeCTR), CCAlgorithm(kCCAlgorithmAES),
            CCPadding(ccNoPadding), block, key, key.count, nil, 0, 0,
            CCModeOptions(kCCModeOptionCTR_BE), &cryptor) == kCCSuccess
        else { return nil }
        defer { CCCryptorRelease(cryptor) }
        var written = 0
        guard CCCryptorUpdate(
            cryptor, input, input.count, &output, output.count, &written) == kCCSuccess,
            written == input.count
        else { return nil }
        return output
    }

    /// Returns the values by function, or nil if the packet is for another
    /// device, not from the house, or not newer than the last one.
    mutating func read(_ packet: Data) -> [String: Reading]? {
        let packet = [UInt8](packet)
        guard packet.count == Self.packetSize else { return nil }
        let expected = HMAC<SHA256>.authenticationCode(
            for: packet[..<9], using: authenticationKey)
        // The comparison need not take constant time: nobody learns its result.
        guard Array(expected.prefix(4)) == Array(packet[9...]) else { return nil }
        let counter = packet[..<2].reduce(0) { $0 << 8 | Int($1) }
        guard counter > self.counter,
              let readings = decrypt(packet[2..<9], clear: packet[..<2]).flatMap(unpack)
        else { return nil }
        self.counter = counter
        return readings
    }

    /// Splits one large number, in which every field has a digit with its own base.
    private func unpack(_ bytes: [UInt8]) -> [String: Reading]? {
        var number = bytes
        var result: [String: Reading] = [:]
        for field in fields.reversed() {
            let size = (field.values?.count ?? field.count ?? 0) + 1
            guard (2...1_000_000).contains(size) else { return nil }
            var digit = 0
            for index in number.indices {
                let part = digit << 8 | Int(number[index])
                number[index] = UInt8(part / size)
                digit = part % size
            }
            result[field.id, default: [:]].updateValue(
                digit == 0 ? nil : Self.value(digit - 1, of: field), forKey: field.key)
        }
        return number.allSatisfy { $0 == 0 } ? result : nil
    }

    private static func value(_ index: Int, of field: BroadcastMessage.Field) -> Value? {
        if let values = field.values { return .text(values[index]) }
        guard let low = field.min, let step = field.step else { return nil }
        // Without the rounding errors of steps such as 0.1.
        return .number(((low + Double(index) * step) * 1000).rounded() / 1000)
    }
}

extension HouseFunction {
    /// Scenes and scripts have no state that could be out of date.
    var hasState: Bool { kind != "scene" && kind != "script" }

    /// Returns the function with the values from a broadcast, or nil if the
    /// broadcast does not tell its state.
    func updated(with reading: StatusReader.Reading) -> HouseFunction? {
        guard let state = reading["state"] ?? nil else { return nil }
        let text = switch state {
        case .text(let text): text
        case .number(let number):
            number == number.rounded() ? String(Int(number)) : String(number)
        }
        func number(_ key: String, or old: Double?) -> Double? {
            guard let value = reading[key] else { return old }
            return if case .number(let number) = value { number } else { nil }
        }
        return HouseFunction(
            id: id, name: name, area: area, kind: kind, actions: actions, state: text,
            available: text != "unavailable", value: number("value", or: value),
            current: number("current", or: current), min: min, max: max, step: step, unit: unit,
            options: options)
    }
}
