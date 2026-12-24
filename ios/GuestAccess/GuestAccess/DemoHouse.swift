import Foundation

/// A made-up house for people who want to try the app without an invitation,
/// such as App Review. Nothing is sent over Bluetooth.
struct DemoHouse {
    /// The content of the QR code that opens the demo.
    static let qrCode = "BLEGUEST-DEMO"
    static let clientName = "Demo house"
    static let signal = -64

    let expires = Date.now.addingTimeInterval(3 * 24 * 60 * 60)

    private(set) var functions = [
        HouseFunction(
            demo: "ceiling", name: "Ceiling light", area: "Guest room", kind: "light",
            actions: ["on", "off", "brightness"], state: "on", value: 60),
        HouseFunction(
            demo: "blind", name: "Blind", area: "Guest room", kind: "cover",
            actions: ["open", "close", "stop"], state: "open"),
        HouseFunction(
            demo: "heating", name: "Heating", area: "Guest room", kind: "climate",
            actions: ["temperature"], state: "heat", value: 21, current: 20.5,
            min: 17, max: 24, step: 0.5, unit: "°C"),
        HouseFunction(
            demo: "good-night", name: "Good night", area: "Guest room", kind: "scene",
            actions: ["activate"], state: ""),
        HouseFunction(
            demo: "mirror", name: "Mirror light", area: "Guest bath", kind: "switch",
            actions: ["on", "off"], state: "off"),
        HouseFunction(
            demo: "fan", name: "Fan", area: "Guest bath", kind: "fan",
            actions: ["on", "off"], state: "off"),
        HouseFunction(
            demo: "humidity", name: "Humidity", area: "Guest bath", kind: "sensor",
            actions: [], state: "48", unit: "%"),
        HouseFunction(
            demo: "front-door", name: "Front door", area: "Hall", kind: "lock",
            actions: ["lock", "unlock"], state: "locked"),
        HouseFunction(
            demo: "music", name: "Music", area: "Living room", kind: "select",
            actions: ["select"], state: "Off", options: ["Off", "Jazz", "Classical", "Radio"]),
        HouseFunction(
            demo: "terrace", name: "Terrace lights", area: "Terrace", kind: "switch",
            actions: ["on", "off"], state: "unavailable", available: false),
    ]

    /// Changes the made-up devices the way real ones would.
    mutating func perform(_ action: String, on id: String, value: CommandValue?) {
        switch (action, value) {
        case ("on", _), ("off", _):
            update(id, state: action)
        case ("brightness", .number(let brightness)):
            update(id, state: "on", value: brightness)
        case ("temperature", .number(let temperature)):
            update(id, value: temperature)
        case ("select", .text(let option)):
            update(id, state: option)
        case ("open", _):
            update(id, state: "open")
        case ("close", _):
            update(id, state: "closed")
        case ("lock", _):
            update(id, state: "locked")
        case ("unlock", _):
            update(id, state: "unlocked")
        case ("activate", _):
            // The only scene is "Good night".
            for light in ["ceiling", "mirror"] { update(light, state: "off") }
            update("blind", state: "closed")
        default:
            break
        }
    }

    private mutating func update(_ id: String, state: String? = nil, value: Double? = nil) {
        guard let index = functions.firstIndex(where: { $0.id == id }) else { return }
        let old = functions[index]
        functions[index] = HouseFunction(
            id: old.id, name: old.name, area: old.area, kind: old.kind, actions: old.actions,
            state: state ?? old.state, available: old.available, value: value ?? old.value,
            current: old.current, min: old.min, max: old.max, step: old.step, unit: old.unit,
            options: old.options)
    }
}

extension HouseFunction {
    /// Leaves out what most functions do not have.
    fileprivate init(
        demo id: String, name: String, area: String, kind: String, actions: [String], state: String,
        available: Bool = true, value: Double? = nil, current: Double? = nil, min: Double? = nil, max: Double? = nil,
        step: Double? = nil, unit: String? = nil, options: [String]? = nil
    ) {
        self.init(
            id: id, name: name, area: area, kind: kind, actions: actions, state: state,
            available: available, value: value, current: current, min: min, max: max, step: step,
            unit: unit, options: options)
    }
}
