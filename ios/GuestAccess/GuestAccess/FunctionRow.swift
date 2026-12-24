import SwiftUI

/// One function with the controls that the house allows.
struct FunctionRow: View {
    @EnvironmentObject private var house: HouseConnection
    let function: HouseFunction
    /// The slider position while the user drags it.
    @State private var draggedBrightness: Double?

    var body: some View {
        VStack(alignment: .leading) {
            HStack {
                Text(function.name)
                Spacer()
                if house.busy.contains(function.id) { ProgressView() }
                if function.available {
                    control
                } else {
                    Text("Not available").foregroundStyle(.secondary)
                }
            }
            if function.available, function.allows("brightness") { brightness }
        }
        .buttonStyle(.bordered)
    }

    @ViewBuilder private var control: some View {
        if function.allows("on"), function.allows("off") {
            Toggle(
                function.name,
                isOn: Binding(
                    get: { function.state == "on" },
                    set: { house.send($0 ? "on" : "off", to: function) })
            )
            .labelsHidden()
        } else if function.kind == "climate" {
            climate
        } else if function.allows("select") {
            Picker(
                function.name,
                selection: Binding(
                    get: { function.state },
                    set: { house.send("select", to: function, value: .text($0)) })
            ) {
                // The current state may not be one of the options.
                if !(function.options ?? []).contains(function.state) {
                    Text("Choose").tag(function.state)
                }
                ForEach(function.options ?? [], id: \.self) { Text($0).tag($0) }
            }
            .labelsHidden()
        } else {
            if function.kind != "scene", function.kind != "script" {
                Text(stateText).foregroundStyle(.secondary)
            }
            ForEach(function.actions.filter { $0 != "brightness" }, id: \.self) { action in
                Button {
                    house.send(action, to: function)
                } label: {
                    label(for: action)
                }
            }
        }
    }

    private var brightness: some View {
        // Without a step, because iOS 26 and later draw a mark for each one.
        Slider(
            value: Binding(
                get: { draggedBrightness ?? function.value ?? 1 },
                set: { draggedBrightness = $0 }),
            in: 1...100
        ) {
            Text("Brightness")
        } onEditingChanged: { isEditing in
            // Send only the final position, not every step on the way.
            guard !isEditing, let value = draggedBrightness else { return }
            house.send("brightness", to: function, value: .number(value.rounded()))
            draggedBrightness = nil
        }
    }

    @ViewBuilder private var climate: some View {
        let unit = function.unit ?? ""
        if let current = function.current {
            Text("\(current.formatted()) \(unit)").foregroundStyle(.secondary).padding(.trailing, 8)
        }
        if function.allows("temperature"), let target = function.value, let low = function.min,
           let high = function.max {
            let step = function.step ?? 0.5
            Stepper {
                Text("\(target.formatted()) \(unit)").monospacedDigit()
                    .accessibilityLabel("\(function.name), \(target.formatted()) \(unit)")
            } onIncrement: {
                set(temperature: min(target + step, high), from: target)
            } onDecrement: {
                set(temperature: max(target - step, low), from: target)
            }
            .fixedSize()
        }
    }

    private func set(temperature: Double, from current: Double) {
        guard temperature != current else { return }
        house.send("temperature", to: function, value: .number(temperature))
    }

    private var stateText: String {
        let state = function.state.replacingOccurrences(of: "_", with: " ").capitalized
        guard let unit = function.unit else { return state }
        return "\(function.state) \(unit)"
    }

    @ViewBuilder private func label(for action: String) -> some View {
        switch action {
        case "open": Label("Open", systemImage: "arrow.up").labelStyle(.iconOnly)
        case "close": Label("Close", systemImage: "arrow.down").labelStyle(.iconOnly)
        case "stop": Label("Stop", systemImage: "stop.fill").labelStyle(.iconOnly)
        case "on": Text("On")
        case "off": Text("Off")
        case "lock": Text("Lock")
        case "unlock": Text("Unlock")
        default: Text("Start")
        }
    }
}
