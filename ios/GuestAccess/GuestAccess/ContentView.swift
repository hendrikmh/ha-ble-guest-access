import AVFoundation
import SwiftUI

struct ContentView: View {
    @EnvironmentObject private var house: HouseConnection
    @State private var isScanning = false
    @State private var cameraDenied = false
    @State private var confirmsLeaving = false
    @State private var showsAbout = false
    /// The last stage of the connection has been shown.
    @State private var hasArrived = false

    var body: some View {
        NavigationStack {
            content
                .navigationTitle(house.clientName ?? "Guest Access")
                .toolbar {
                    if house.status == .connected {
                        ToolbarItem(placement: .topBarLeading) { SignalView(rssi: house.signal) }
                    }
                    ToolbarItem(placement: .topBarTrailing) {
                        Menu("More", systemImage: "ellipsis.circle") {
                            if house.isDemo {
                                Button(
                                    "Leave demo", systemImage: "xmark.circle",
                                    action: house.leaveDemo)
                            } else if house.status != .noInvitation {
                                if house.status == .connected {
                                    Button(
                                        "Reconnect", systemImage: "arrow.clockwise",
                                        action: house.reconnect)
                                }
                                Button("Scan new QR code", systemImage: "qrcode", action: scan)
                                Button("Remove access", systemImage: "trash", role: .destructive) {
                                    confirmsLeaving = true
                                }
                            }
                            Button("About and privacy", systemImage: "info.circle") {
                                showsAbout = true
                            }
                        }
                    }
                }
        }
        .onChange(of: house.status) { _, status in
            if !status.showsFunctions { hasArrived = false }
            if status == .resting { hasArrived = true }
        }
        .sheet(isPresented: $isScanning) {
            NavigationStack {
                ScannerView { code in
                    isScanning = false
                    house.accept(qrCode: code)
                }
                .ignoresSafeArea(edges: .bottom)
                .navigationTitle("Scan the QR code")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { Button("Cancel") { isScanning = false } }
            }
        }
        .sheet(isPresented: $showsAbout) { AboutView() }
        .confirmationDialog(
            "Remove access from this device?", isPresented: $confirmsLeaving,
            titleVisibility: .visible
        ) {
            Button("Remove access", role: .destructive) { house.leaveHouse() }
        } message: {
            Text("You will need a new QR code to use it again.")
        }
        .alert("Camera access is off", isPresented: $cameraDenied) {
            Button("Open Settings") {
                if let url = URL(string: UIApplication.openSettingsURLString) {
                    UIApplication.shared.open(url)
                }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Allow the camera in Settings to scan the QR code.")
        }
        .alert(
            house.errorMessage ?? "",
            isPresented: Binding(
                get: { house.errorMessage != nil },
                set: { if !$0 { house.errorMessage = nil } })
        ) {}
    }

    @ViewBuilder private var content: some View {
        switch house.status {
        case .noInvitation:
            message("Welcome", "Ask your host for a QR code to control the house.", "house") {
                Button("Scan QR code", action: scan)
                Button("Try the demo", action: house.startDemo).buttonStyle(.bordered)
            }
        case .accessLost(let reason):
            message(reason, "Ask your host for a new QR code.", "person.crop.circle.badge.xmark") {
                Button("Scan QR code", action: scan)
            }
        case .unavailable(let reason):
            message("Bluetooth is not ready", reason, "antenna.radiowaves.left.and.right.slash") {}
        case .stopped(let reason):
            message("Not connected", reason, "pause.circle") {
                Button("Connect") { house.resume() }
            }
        case .resting, .reconnecting:
            FunctionList()
        case .searching, .connected:
            if house.status == .connected && hasArrived {
                FunctionList()
            } else {
                ConnectingView(stage: house.stage, isDemo: house.isDemo) { hasArrived = true }
            }
        }
    }

    private func message(
        _ title: String, _ description: String, _ icon: String,
        @ViewBuilder actions: () -> some View
    ) -> some View {
        ContentUnavailableView {
            Label(title, systemImage: icon)
        } description: {
            Text(description)
        } actions: {
            actions().buttonStyle(.borderedProminent)
        }
    }

    private func scan() {
        Task {
            if await AVCaptureDevice.requestAccess(for: .video) {
                isScanning = true
            } else {
                cameraDenied = true
            }
        }
    }
}

private struct FunctionList: View {
    @EnvironmentObject private var house: HouseConnection
    @State private var width: CGFloat = 0

    /// On a wide iPad, a name and its switch would be too far apart.
    private static let maximumWidth: CGFloat = 700

    /// Centres the list; nil keeps the system's margins on narrow screens and on every
    /// iPhone, where a margin would replace the space for the camera in landscape.
    private var margin: CGFloat? {
        guard UIDevice.current.userInterfaceIdiom == .pad, width > Self.maximumWidth + 40
        else { return nil }
        return (width - Self.maximumWidth) / 2
    }

    /// The areas in the order in which the house sends them; others come last.
    private var areas: [(name: String, functions: [HouseFunction])] {
        let groups = Dictionary(grouping: house.functions) { $0.area ?? "" }
        return groups.map { (name: $0.key, functions: $0.value) }
            .sorted {
                if $0.name.isEmpty != $1.name.isEmpty { return $1.name.isEmpty }
                return $0.name.localizedStandardCompare($1.name) == .orderedAscending
            }
    }

    private func isCurrent(_ function: HouseFunction) -> Bool {
        house.status == .connected || house.live.contains(function.id)
    }

    var body: some View {
        List {
            if house.isDemo {
                Section {
                    Label(
                        "This is a demo. It does not control real devices.",
                        systemImage: "info.circle")
                    Button("Leave demo", action: house.leaveDemo)
                }
            }
            if house.status == .resting {
                Section {
                    if house.live.isEmpty {
                        Label(
                            "Not connected. The states may be out of date.",
                            systemImage: "antenna.radiowaves.left.and.right.slash")
                    } else {
                        Label(
                            house.live.count == house.functions.count
                                ? "The states are up to date."
                                : "The states are up to date, except the dimmed ones.",
                            systemImage: "dot.radiowaves.left.and.right")
                    }
                    Button("Reconnect", action: house.reconnect)
                }
            } else if house.status == .reconnecting {
                Section {
                    HStack(spacing: 12) {
                        ProgressView()
                        Text("Reconnecting")
                    }
                }
            }
            if let signal = house.signal, SignalLevel(rssi: signal) == .weak {
                Label(
                    "Weak connection. Another spot in the room may work better.",
                    systemImage: "exclamationmark.triangle")
            }
            ForEach(areas, id: \.name) { area in
                Section(area.name.isEmpty ? "Other" : area.name) {
                    ForEach(area.functions) {
                        FunctionRow(function: $0)
                            .opacity(isCurrent($0) ? 1 : 0.5)
                    }
                }
            }
            Section {
                LabeledContent("Bluetooth signal") {
                    if let signal = house.signal {
                        Text("\(SignalLevel(rssi: signal).name) (\(signal) dBm)")
                    } else {
                        Text("Unknown")
                    }
                }
                if let expires = house.expires {
                    LabeledContent("Access until") {
                        Text(expires, format: .dateTime.day().month().hour().minute())
                    }
                }
            }
        }
        .contentMargins(.horizontal, margin, for: .scrollContent)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { width = $0 }
        .overlay {
            if house.functions.isEmpty {
                ContentUnavailableView(
                    "Nothing to control yet", systemImage: "square.dashed",
                    description: Text("Your host has not added any functions."))
            }
        }
    }
}
