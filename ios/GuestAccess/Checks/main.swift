// Checks the app's encryption and message handling against protocol/vectors.json.
// Run on a Mac, from the folder ios/GuestAccess:
//   swiftc -o /tmp/checks Checks/main.swift GuestAccess/{Noise,Framing,Messages,StatusBroadcast}.swift
//   /tmp/checks ../../protocol/vectors.json
import CryptoKit
import Foundation

struct Vectors: Decodable {
    struct Step: Decodable { let from, payload, message: String }
    struct Transport: Decodable { let from, plaintext, ciphertext: String }
    let house_static_public, phone_static_private, phone_ephemeral_private: String
    let handshake: [Step]
    let transport: [Transport]
    let broadcast: Broadcast
}

struct Broadcast: Decodable {
    struct Item: Decodable {
        let id, key: String
        let text: String?
        let number: Double?

        private enum Key: String, CodingKey { case id, key, value }

        init(from decoder: Decoder) throws {
            let container = try decoder.container(keyedBy: Key.self)
            id = try container.decode(String.self, forKey: .id)
            key = try container.decode(String.self, forKey: .key)
            text = try? container.decode(String.self, forKey: .value)
            number = try? container.decode(Double.self, forKey: .value)
        }
    }
    let message: BroadcastMessage
    let packet: String
    let values: [Item]
}

func bytes(_ hex: String) -> Data {
    let digits = Array(hex)
    return Data(stride(from: 0, to: digits.count, by: 2).map {
        UInt8(String(digits[$0...$0 + 1]), radix: 16)!
    })
}

func check(_ condition: Bool, _ name: String) {
    print(condition ? "ok    " : "FAILED", name)
    if !condition { exit(1) }
}

let vectors = try JSONDecoder().decode(
    Vectors.self, from: Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1])))

func handshake() throws -> Noise.Handshake {
    Noise.Handshake(
        phoneKey: try .init(rawRepresentation: bytes(vectors.phone_static_private)),
        houseKey: try .init(rawRepresentation: bytes(vectors.house_static_public)),
        ephemeralKey: try .init(rawRepresentation: bytes(vectors.phone_ephemeral_private)))
}

var phone = try handshake()
check(try phone.start() == bytes(vectors.handshake[0].message), "handshake message 1")
let result = try phone.finish(
    bytes(vectors.handshake[1].message), payload: bytes(vectors.handshake[2].payload))
check(result.message == bytes(vectors.handshake[2].message), "handshake message 3")

var (sending, receiving) = (result.sending, result.receiving)
for item in vectors.transport {
    if item.from == "phone" {
        check(try sending.encrypt(bytes(item.plaintext)) == bytes(item.ciphertext), "encrypt")
    } else {
        check(try receiving.decrypt(bytes(item.ciphertext)) == bytes(item.plaintext), "decrypt")
    }
}
let replayed = bytes(vectors.transport.last { $0.from == "house" }!.ciphertext)
check((try? receiving.decrypt(replayed)) == nil, "refuses a replayed message")

var tampered = try handshake()
_ = try tampered.start()
var forged = bytes(vectors.handshake[1].message)
forged[40] ^= 1
check((try? tampered.finish(forged, payload: Data())) == nil, "refuses a fake house")

for size in [1, 19, 20, 21, 1000] {
    let message = Data((0..<size).map { UInt8(truncatingIfNeeded: $0) })
    var reassembler = Framing.Reassembler()
    var joined: Data?
    for packet in Framing.split(message, packetSize: 20) {
        check(joined == nil && packet.count <= 20, "packet of \(size) bytes")
        joined = try reassembler.feed(packet)
    }
    check(joined == message, "framing of \(size) bytes")
}

func decode(_ json: String) throws -> HouseMessage {
    try JSONDecoder().decode(HouseMessage.self, from: Data(json.utf8))
}
for time in ["2027-01-02T11:00:00+00:00", "2027-01-02T11:00:00.123456+00:00"] {
    if case .welcome(_, let expires) = try decode(
        #"{"t":"welcome","client":"A","expires":"\#(time)"}"#) {
        check(abs((expires?.timeIntervalSince1970 ?? 0) - 1_798_887_600) < 1, "expiry \(time)")
    } else {
        check(false, "welcome")
    }
}
if case .welcome(_, let expires) = try decode(#"{"t":"welcome","client":"A","expires":null}"#) {
    check(expires == nil, "never expires")
}
if case .unknown = try decode(#"{"t":"later version"}"#) {} else { check(false, "unknown type") }
let hello = try JSONSerialization.jsonObject(
    with: JSONEncoder().encode(Hello(device: "iPhone", invitation: Data(count: 16)))) as! [String: Any]
check(hello["invitation"] as? String == Data(count: 16).base64EncodedString(), "hello")

let packet = bytes(vectors.broadcast.packet)
var reader = StatusReader(vectors.broadcast.message)
for index in [0, 1, 5, 11] {
    var forged = packet
    forged[index] ^= 1
    check(reader.read(forged) == nil, "refuses a forged broadcast (byte \(index))")
}
check(reader.read(packet.dropLast()) == nil, "refuses a short broadcast")
// A tag that fits by chance, with the highest counter and states that make no sense.
func authenticationCode(_ data: Data, _ key: Data) -> Data {
    Data(HMAC<SHA256>.authenticationCode(for: data, using: SymmetricKey(data: key)))
}
let nonsense = Data([0xFF, 0xFF] + [UInt8](repeating: 0, count: 7))
let tagKey = authenticationCode(Data("authentication".utf8), vectors.broadcast.message.key)
check(reader.read(nonsense + authenticationCode(nonsense, tagKey).prefix(4)) == nil,
      "refuses a broadcast without valid states")
let readings = reader.read(packet) ?? [:]
for item in vectors.broadcast.values {
    let expected = item.text.map(StatusReader.Value.text) ?? item.number.map(StatusReader.Value.number)
    check(readings[item.id]?[item.key] == .some(expected), "broadcast \(item.id) \(item.key)")
}
check(reader.read(packet) == nil, "refuses a replayed broadcast")

func function(_ id: String, _ kind: String) throws -> HouseFunction {
    try JSONDecoder().decode(HouseFunction.self, from: Data(
        #"{"id":"\#(id)","name":"N","kind":"\#(kind)","actions":[],"state":"old","available":false,"unit":"°C"}"#
            .utf8))
}
let light = try function("a1", "light").updated(with: readings["a1"]!)
check(light?.state == "on" && light?.value == 42 && light?.available == true, "light is updated")
let heating = try function("b2", "climate").updated(with: readings["b2"]!)
check(heating?.value == 21.5 && heating?.current == 20.3, "heating is updated")
let sensor = try function("c3", "sensor").updated(with: readings["c3"]!)
check(sensor?.state == "-3.7" && sensor?.unit == "°C", "sensor is updated")
check(try function("d4", "cover").updated(with: readings["d4"]!) == nil, "unknown state is not updated")
if case .broadcast = try decode(#"{"t":"broadcast","key":"AAAA","fields":[]}"#) {} else {
    check(false, "broadcast message")
}
print("All checks passed")
