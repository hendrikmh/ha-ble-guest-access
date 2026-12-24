import CryptoKit
import Foundation

/// The phone's side of Noise_XK_25519_ChaChaPoly_SHA256.
/// See protocol/PROTOCOL.md and https://noiseprotocol.org/noise.html
enum Noise {
    static let protocolName = Data("Noise_XK_25519_ChaChaPoly_SHA256".utf8) // exactly 32 bytes
    static let prologue = Data("ble-guest-access/1".utf8)
    static let keySize = 32
    static let tagSize = 16

    enum Failure: Error {
        case malformedMessage
    }

    /// One direction of an encrypted channel.
    struct Cipher {
        private let key: SymmetricKey
        private var counter: UInt64 = 0

        init(key: SymmetricKey) {
            self.key = key
        }

        private mutating func nextNonce() throws -> ChaChaPoly.Nonce {
            var nonce = Data(count: 4)
            withUnsafeBytes(of: counter.littleEndian) { nonce.append(contentsOf: $0) }
            counter += 1
            return try ChaChaPoly.Nonce(data: nonce)
        }

        mutating func encrypt(_ plaintext: Data, authenticating: Data = Data()) throws -> Data {
            let box = try ChaChaPoly.seal(
                plaintext, using: key, nonce: nextNonce(), authenticating: authenticating)
            return box.ciphertext + box.tag
        }

        /// Throws if the message was forged, replayed or reordered.
        mutating func decrypt(_ message: Data, authenticating: Data = Data()) throws -> Data {
            guard message.count >= tagSize else { throw Failure.malformedMessage }
            let box = try ChaChaPoly.SealedBox(
                nonce: nextNonce(), ciphertext: message.dropLast(tagSize),
                tag: message.suffix(tagSize))
            return try ChaChaPoly.open(box, using: key, authenticating: authenticating)
        }
    }

    struct Handshake {
        private let phoneKey: Curve25519.KeyAgreement.PrivateKey
        private let ephemeralKey: Curve25519.KeyAgreement.PrivateKey
        private let houseKey: Curve25519.KeyAgreement.PublicKey
        private var chainingKey = protocolName
        private var hash = protocolName
        private var cipher = Cipher(key: SymmetricKey(size: .bits256))

        /// `ephemeralKey` is for test vectors only.
        init(
            phoneKey: Curve25519.KeyAgreement.PrivateKey,
            houseKey: Curve25519.KeyAgreement.PublicKey,
            ephemeralKey: Curve25519.KeyAgreement.PrivateKey = .init()
        ) {
            self.phoneKey = phoneKey
            self.houseKey = houseKey
            self.ephemeralKey = ephemeralKey
            mixHash(prologue)
            mixHash(houseKey.rawRepresentation)
        }

        /// Message 1: e, es
        mutating func start() throws -> Data {
            let ephemeral = ephemeralKey.publicKey.rawRepresentation
            mixHash(ephemeral)
            try mixKey(ephemeralKey, houseKey)
            return ephemeral + (try encrypt(Data()))
        }

        /// Reads message 2 (e, ee) and returns message 3 (s, se) and the ciphers.
        /// Throws if the other side does not hold the house's private key.
        mutating func finish(
            _ message: Data, payload: Data
        ) throws -> (message: Data, sending: Cipher, receiving: Cipher) {
            guard message.count >= keySize + tagSize else { throw Failure.malformedMessage }
            let remote = Data(message.prefix(keySize))
            let remoteKey = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: remote)
            mixHash(remote)
            try mixKey(ephemeralKey, remoteKey)
            _ = try decrypt(Data(message.dropFirst(keySize)))

            var reply = try encrypt(phoneKey.publicKey.rawRepresentation)
            try mixKey(phoneKey, remoteKey)
            reply += try encrypt(payload)

            let (first, second) = Self.hkdf(chainingKey, Data())
            return (
                reply, Cipher(key: SymmetricKey(data: first)),
                Cipher(key: SymmetricKey(data: second))
            )
        }

        private mutating func mixHash(_ data: Data) {
            hash = Data(SHA256.hash(data: hash + data))
        }

        private mutating func mixKey(
            _ privateKey: Curve25519.KeyAgreement.PrivateKey,
            _ publicKey: Curve25519.KeyAgreement.PublicKey
        ) throws {
            let shared = try privateKey.sharedSecretFromKeyAgreement(with: publicKey)
            let (next, key) = Self.hkdf(chainingKey, shared.withUnsafeBytes { Data($0) })
            chainingKey = next
            cipher = Cipher(key: SymmetricKey(data: key))
        }

        private mutating func encrypt(_ plaintext: Data) throws -> Data {
            let ciphertext = try cipher.encrypt(plaintext, authenticating: hash)
            mixHash(ciphertext)
            return ciphertext
        }

        private mutating func decrypt(_ ciphertext: Data) throws -> Data {
            let plaintext = try cipher.decrypt(ciphertext, authenticating: hash)
            mixHash(ciphertext)
            return plaintext
        }

        private static func hkdf(_ chainingKey: Data, _ material: Data) -> (Data, Data) {
            func hmac(_ key: Data, _ data: Data) -> Data {
                Data(HMAC<SHA256>.authenticationCode(for: data, using: SymmetricKey(data: key)))
            }
            let temporary = hmac(chainingKey, material)
            let first = hmac(temporary, Data([1]))
            return (first, hmac(temporary, first + Data([2])))
        }
    }
}
