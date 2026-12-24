import SwiftUI

/// A rating of the signal strength. The limits are estimates; adjust them after
/// tests in the house.
enum SignalLevel {
    case good, fair, weak

    init(rssi: Int) {
        switch rssi {
        case (-70)...: self = .good
        case (-82)...: self = .fair
        default: self = .weak
        }
    }

    var name: String {
        switch self {
        case .good: "Good"
        case .fair: "Fair"
        case .weak: "Weak"
        }
    }

    var bars: Double {
        switch self {
        case .good: 1
        case .fair: 0.5
        case .weak: 0.25
        }
    }
}

/// Signal bars for the toolbar.
struct SignalView: View {
    let rssi: Int?

    var body: some View {
        let level = rssi.map(SignalLevel.init)
        Image(systemName: "cellularbars", variableValue: level?.bars ?? 0)
            .foregroundStyle(level == .weak ? Color.orange : Color.primary)
            .accessibilityLabel("Bluetooth signal")
            .accessibilityValue(level?.name ?? "Unknown")
    }
}
