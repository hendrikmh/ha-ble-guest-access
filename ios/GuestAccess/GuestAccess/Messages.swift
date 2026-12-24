import Foundation

/// The JSON messages of protocol/PROTOCOL.md.
struct Hello: Encodable {
    var v = 1
    let device: String
    /// Only until the house has accepted the invitation.
    let invitation: Data?
}

/// The value of a command.
enum CommandValue: Encodable {
    case number(Double)
    case text(String)

    func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .number(let number): try container.encode(number)
        case .text(let text): try container.encode(text)
        }
    }
}

struct Command: Encodable {
    var t = "command"
    let id: Int
    let function: String
    let action: String
    let value: CommandValue?
}

/// Tells the house that the app closes, because iOS cannot disconnect.
struct Goodbye: Encodable {
    var t = "bye"
}

/// One part of a device that this client may see or control.
struct HouseFunction: Decodable, Identifiable, Equatable {
    let id: String
    let name: String
    let area: String?
    let kind: String
    let actions: [String]
    let state: String
    let available: Bool
    let value: Double?
    let current: Double?
    let min: Double?
    let max: Double?
    let step: Double?
    let unit: String?
    let options: [String]?

    func allows(_ action: String) -> Bool { actions.contains(action) }
}

enum HouseMessage: Decodable {
    case welcome(client: String, expires: Date?)
    case functions([HouseFunction])
    case result(id: Int, error: String?)
    /// How well the house hears this device in dBm, nil if it does not know.
    case signal(rssi: Int?)
    /// How to read the states without a connection.
    case broadcast(BroadcastMessage)
    case bye(reason: String)
    case unknown

    private enum Key: String, CodingKey {
        case t, client, expires, functions, id, error, rssi, reason
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: Key.self)
        switch try container.decode(String.self, forKey: .t) {
        case "welcome":
            let expires = try container.decodeIfPresent(String.self, forKey: .expires)
            self = .welcome(
                client: try container.decode(String.self, forKey: .client),
                expires: expires.flatMap(Self.date))
        case "functions":
            self = .functions(try container.decode([HouseFunction].self, forKey: .functions))
        case "result":
            self = .result(
                id: try container.decode(Int.self, forKey: .id),
                error: try container.decodeIfPresent(String.self, forKey: .error))
        case "signal":
            self = .signal(rssi: try container.decodeIfPresent(Int.self, forKey: .rssi))
        case "broadcast":
            self = .broadcast(try BroadcastMessage(from: decoder))
        case "bye":
            self = .bye(reason: try container.decode(String.self, forKey: .reason))
        default:
            self = .unknown
        }
    }

    /// The house sends fractions of a second only if there are any.
    private static func date(_ text: String) -> Date? {
        let formatter = ISO8601DateFormatter()
        if let date = formatter.date(from: text) { return date }
        // The formatter reads three digits, the house sends six.
        let shortened = text.replacing(#/\.(\d{3})\d*/#) { ".\($0.1)" }
        formatter.formatOptions.insert(.withFractionalSeconds)
        return formatter.date(from: shortened)
    }
}
