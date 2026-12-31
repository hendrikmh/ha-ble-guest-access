import SwiftUI

/// Explains the app and what happens to the user's data. It must work without
/// an internet connection, so the text is part of the app.
struct AboutView: View {
    /// The privacy policy on the web. App Review requires this link.
    private static let privacyPolicy = URL(
        string: "https://github.com/hendrikmh/ha-ble-guest-access/blob/main/PRIVACY.md")!

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text(
                        "Guest Access lets you control the lights, heating and other devices that your host has shared with you. It works over Bluetooth at the house, without Wi-Fi or an account."
                    )
                    Text("This app is not affiliated with or endorsed by Home Assistant.")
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
                    Link("Privacy policy", destination: Self.privacyPolicy)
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
