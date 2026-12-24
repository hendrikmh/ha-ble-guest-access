import SwiftUI

/// Explains the app and what happens to the user's data. It must work without
/// an internet connection, so the text is part of the app.
struct AboutView: View {
    /// The privacy policy on the web. App Review requires this link; set it
    /// before the app is uploaded.
    private static let privacyPolicy: URL? = nil

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text(
                        "Guest Access lets you control the lights, heating and other devices that your host has shared with you. It works over Bluetooth at the house, without Wi-Fi or an account."
                    )
                    LabeledContent("Version", value: version)
                }
                Section("Your privacy") {
                    Text("The developer of this app receives no data. There are no ads and no tracking.")
                    Text(
                        "The house receives the type of your device (such as iPhone), a key that identifies it and the commands you send. It also measures the strength of the Bluetooth signal."
                    )
                    Text(
                        "Between connections, the app can receive the status of your devices from the house over Bluetooth, encrypted. It ignores and does not store what other devices nearby send."
                    )
                    Text(
                        "The host's Home Assistant system stores your access and records your commands. Ask your host to delete them."
                    )
                    Text(
                        "The camera is used only to scan the QR code. No pictures are stored. The key stays on this device; “Remove access” deletes it."
                    )
                    if let url = Self.privacyPolicy {
                        Link("Privacy policy", destination: url)
                    }
                }
            }
            .navigationTitle("About")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { dismiss() } }
        }
    }

    private var version: String {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? ""
        let build = info?["CFBundleVersion"] as? String ?? ""
        return "\(version) (\(build))"
    }
}

#Preview { AboutView() }
