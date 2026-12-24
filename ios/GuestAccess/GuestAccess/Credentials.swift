import CryptoKit
import Foundation
import Security

/// What this device needs to prove its identity to one house.
struct Credentials: Codable {
    enum Failure: Error {
        case notAnInvitation
        case keychain(OSStatus)
    }

    let houseKey: Data
    let privateKey: Data
    /// The secret from the QR code, until the house has accepted it.
    var invitation: Data?

    /// Creates a new key for the scanned invitation.
    init(qrCode: String) throws {
        let prefix = "BLEGUEST1:"
        let base64 = qrCode.dropFirst(prefix.count)
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        guard qrCode.hasPrefix(prefix), let data = Data(base64Encoded: base64), data.count == 48
        else { throw Failure.notAnInvitation }
        houseKey = Data(data.prefix(32))
        invitation = Data(data.suffix(16))
        privateKey = Curve25519.KeyAgreement.PrivateKey().rawRepresentation
    }

    private static let query: [CFString: Any] = [
        kSecClass: kSecClassGenericPassword,
        kSecAttrService: "house",
        kSecAttrAccount: "credentials",
    ]

    static func load() -> Credentials? {
        var result: CFTypeRef?
        let query = query.merging([kSecReturnData: true]) { $1 }
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data
        else { return nil }
        return try? JSONDecoder().decode(Credentials.self, from: data)
    }

    func save() throws {
        Self.delete()
        // "ThisDeviceOnly" keeps the key out of backups and iCloud.
        let attributes: [CFString: Any] = [
            kSecValueData: try JSONEncoder().encode(self),
            kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
        ]
        let status = SecItemAdd(Self.query.merging(attributes) { $1 } as CFDictionary, nil)
        guard status == errSecSuccess else { throw Failure.keychain(status) }
    }

    static func delete() {
        SecItemDelete(query as CFDictionary)
    }
}
