import CryptoKit
import OSLog
import SwiftUI

/// The state of the app: who we are, whether the house accepts us, and what we
/// may control.
@MainActor
final class HouseConnection: ObservableObject {
    enum Status: Equatable {
        case noInvitation
        case unavailable(String)
        case searching
        case connected
        /// The connection ended. The last known states stay visible.
        case resting
        /// Connecting again after a rest, with the last known states.
        case reconnecting
        /// The house ended the session. The user can try again.
        case stopped(String)
        /// The key is no longer valid. Only a new QR code helps.
        case accessLost(String)

        /// The functions are visible, though maybe not up to date.
        var showsFunctions: Bool {
            switch self {
            case .connected, .resting, .reconnecting: true
            default: false
            }
        }
    }

    /// A command that the user gave while there was no connection.
    private struct WaitingCommand {
        let function: HouseFunction
        let action: String
        let value: CommandValue?
        let touched: ContinuousClock.Instant
    }

    /// Only times and events, nothing about the user or the house.
    private static let log = Logger(subsystem: "GuestAccess", category: "connection")

    private enum Session {
        case handshake(Noise.Handshake)
        case secure(sending: Noise.Cipher, receiving: Noise.Cipher)
    }

    /// The house allows a device ten seconds.
    private static let commandTimeout: Duration = .seconds(12)
    private static let reconnectTimeout: Duration = .seconds(15)
    /// The house sends a new packet every 20 seconds, even without a change.
    private static let liveTimeout: Duration = .seconds(45)

    @Published private(set) var status: Status {
        didSet { listenIfResting() }
    }
    /// How far the connection has come; useful while the status is searching.
    @Published private(set) var stage = ConnectionStage.searching
    @Published private(set) var clientName: String?
    @Published private(set) var expires: Date?
    @Published private(set) var functions: [HouseFunction] = []
    /// How well the house hears this device in dBm, nil if unknown.
    @Published private(set) var signal: Int?
    /// Functions whose state is up to date without a connection.
    @Published private(set) var live: Set<String> = []
    /// Functions with a command that has not been answered yet.
    @Published private(set) var busy: Set<String> = []
    @Published var errorMessage: String?
    /// Set while the user tries the app without a house.
    @Published private var demo: DemoHouse?

    var isDemo: Bool { demo != nil }

    private let link = PeripheralLink()
    private var credentials: Credentials?
    /// By central. Anyone can connect, but only the house can finish the handshake.
    private var sessions: [UUID: Session] = [:]
    /// The session in which the house has proved its identity.
    private var active: UUID?
    private var pending: [Int: String] = [:]
    /// When the user gave each pending command.
    private var touches: [Int: ContinuousClock.Instant] = [:]
    private var nextCommandID = 1
    private var demoStart: Task<Void, Never>?
    private var waiting: WaitingCommand?
    private var reconnectLimit: Task<Void, Never>?
    private lazy var receiver = StatusReceiver { [weak self] in self?.receive(packet: $0) }
    /// Reads the broadcasts after this connection, if the house sends any.
    private var reader: StatusReader?
    private var liveLimit: Task<Void, Never>?
    private var wasSuspended = false

    init() {
        credentials = Credentials.load()
        status = credentials == nil ? .noInvitation : .searching
        link.delegate = self
    }

    /// Connects if possible: when the app opens or the user tries again.
    func resume() {
        guard credentials != nil else { return }
        Self.log.notice("resume: \(self.statusName), was suspended \(self.wasSuspended)")
        if wasSuspended {
            wasSuspended = false
            link.reset()
        }
        switch status {
        case .connected, .resting, .reconnecting, .accessLost: return
        default: break
        }
        status = .searching
        link.open()
    }

    /// Connects again while the last known states stay visible. During a
    /// connection, this ends it first.
    func reconnect() {
        if status == .connected, !isDemo {
            sessions.keys.forEach { transmit(Goodbye(), to: $0) }
            // After our goodbye, the house does not broadcast.
            reader = nil
            rest()
        }
        guard status == .resting else { return }
        Self.log.notice("reconnect")
        status = .reconnecting
        link.open()
        reconnectLimit = Task { [weak self] in
            try? await Task.sleep(for: Self.reconnectTimeout)
            guard !Task.isCancelled, let self, status == .reconnecting else { return }
            sessions.keys.forEach { self.transmit(Goodbye(), to: $0) }
            rest()
            errorMessage = "The house was not found. Move closer and try again."
        }
    }

    /// Ends the connection but keeps the functions on the screen.
    private func rest() {
        link.close()
        sessions = [:]
        let last = (functions, live, reader)
        clearHouse()
        (functions, live, reader) = last
        status = .resting
    }

    /// Only listens while the list rests; a broadcast never starts a connection.
    private func listenIfResting() {
        if status == .resting, reader != nil {
            receiver.start()
        } else {
            receiver.stop()
        }
    }

    private func receive(packet: Data) {
        guard status == .resting, let readings = reader?.read(packet) else { return }
        var live: Set<String> = []
        functions = functions.map { function in
            guard function.hasState else {
                live.insert(function.id)
                return function
            }
            guard let reading = readings[function.id],
                  let updated = function.updated(with: reading)
            else { return function }
            live.insert(function.id)
            return updated
        }
        self.live = live
        liveLimit?.cancel()
        liveLimit = Task { [weak self] in
            try? await Task.sleep(for: Self.liveTimeout)
            guard !Task.isCancelled else { return }
            self?.live = []
        }
    }

    /// For the log, without the texts that some states carry.
    private var statusName: String {
        String(describing: status).components(separatedBy: "(")[0]
    }

    func suspend() {
        Self.log.notice("suspend: \(self.statusName)")
        guard status != .noInvitation, !isDemo else { return }
        disconnect()
        wasSuspended = true
        if status.showsFunctions { status = .searching }
    }

    func accept(qrCode: String) {
        if qrCode == DemoHouse.qrCode { return startDemo() }
        do {
            let new = try Credentials(qrCode: qrCode)
            try new.save()
            forgetHouse()
            credentials = new
            status = .searching
            link.open()
        } catch Credentials.Failure.notAnInvitation {
            errorMessage = "This is not an invitation from Home Assistant."
        } catch {
            errorMessage = "The key could not be saved."
        }
    }

    /// Deletes the key from this device.
    func leaveHouse() {
        Credentials.delete()
        forgetHouse()
        status = .noInvitation
    }

    /// Shows a made-up house, with the same steps as a real connection.
    func startDemo() {
        guard credentials == nil else {
            errorMessage = "Remove your access first to open the demo."
            return
        }
        let demo = DemoHouse()
        self.demo = demo
        stage = .searching
        status = .searching
        demoStart = Task { [weak self] in
            for stage in ConnectionStage.allCases.dropFirst() {
                try? await Task.sleep(for: .seconds(1))
                guard !Task.isCancelled, let self else { return }
                self.stage = stage
            }
            guard let self else { return }
            clientName = DemoHouse.clientName
            expires = demo.expires
            signal = DemoHouse.signal
            functions = demo.functions
            status = .connected
        }
    }

    func leaveDemo() {
        demoStart?.cancel()
        demo = nil
        clientName = nil
        expires = nil
        clearHouse()
        status = .noInvitation
    }

    func send(_ action: String, to function: HouseFunction, value: CommandValue? = nil) {
        if status == .resting || status == .reconnecting {
            // Only the last touch counts, so that nothing piles up.
            waiting = WaitingCommand(
                function: function, action: action, value: value, touched: .now)
            busy = [function.id]
            return reconnect()
        }
        guard status == .connected else { return }
        if isDemo { return sendToDemo(action, to: function, value: value) }
        transmitCommand(action, to: function, value: value, touched: .now)
    }

    private func transmitCommand(
        _ action: String, to function: HouseFunction, value: CommandValue?,
        touched: ContinuousClock.Instant
    ) {
        guard let active else { return }
        let command = Command(
            id: nextCommandID, function: function.id, action: action, value: value)
        nextCommandID += 1
        pending[command.id] = function.id
        touches[command.id] = touched
        busy.insert(function.id)
        transmit(command, to: active)
        Task { [weak self] in
            try? await Task.sleep(for: Self.commandTimeout)
            self?.finish(command.id, error: "timeout")
        }
    }

    private func sendToDemo(_ action: String, to function: HouseFunction, value: CommandValue?) {
        let id = nextCommandID
        nextCommandID += 1
        pending[id] = function.id
        busy.insert(function.id)
        Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(300))
            // The user may have left the demo meanwhile.
            guard let self, pending[id] != nil else { return }
            demo?.perform(action, on: function.id, value: value)
            functions = demo?.functions ?? []
            finish(id, error: nil)
        }
    }

    private func disconnect() {
        sessions.keys.forEach { transmit(Goodbye(), to: $0) }
        link.close()
        endSessions()
    }

    private func forgetHouse() {
        disconnect()
        credentials = nil
        clientName = nil
        expires = nil
    }

    private func endSessions() {
        sessions = [:]
        clearHouse()
    }

    /// Forgets what only a connected house can tell.
    private func clearHouse() {
        active = nil
        stage = .searching
        functions = []
        live = []
        reader = nil
        signal = nil
        pending = [:]
        touches = [:]
        busy = []
        waiting = nil
        reconnectLimit?.cancel()
    }

    private static func milliseconds(since start: ContinuousClock.Instant) -> Int {
        Int((ContinuousClock.now - start) / .milliseconds(1))
    }

    private func finish(_ id: Int, error: String?) {
        guard let function = pending.removeValue(forKey: id) else { return }
        if let touched = touches.removeValue(forKey: id) {
            Self.log.notice("touch to result: \(Self.milliseconds(since: touched)) ms")
        }
        if !pending.values.contains(function) { busy.remove(function) }
        switch error {
        case nil: break
        case "not_allowed": errorMessage = "You do not have access to this."
        case "invalid_value": errorMessage = "This value is not allowed."
        case "unavailable": errorMessage = "The device is not available."
        case "timeout": errorMessage = "The house did not answer."
        default: errorMessage = "The device did not respond."
        }
    }

    private func transmit(_ message: some Encodable, to central: UUID) {
        guard case .secure(var sending, let receiving) = sessions[central] else { return }
        do {
            link.send(try sending.encrypt(JSONEncoder().encode(message)), to: central)
            sessions[central] = .secure(sending: sending, receiving: receiving)
        } catch {
            fail(central)
        }
    }

    private func handle(_ message: HouseMessage, from central: UUID) {
        guard central == active else { return }
        switch message {
        case .welcome(let client, let expires):
            clientName = client
            self.expires = expires
            live = []
            reader = nil
            status = .connected
            stage = .connected
            reconnectLimit?.cancel()
            if credentials?.invitation != nil {
                credentials?.invitation = nil
                try? credentials?.save()
            }
            if let waiting {
                self.waiting = nil
                busy = []
                Self.log.notice(
                    "touch to welcome: \(Self.milliseconds(since: waiting.touched)) ms")
                transmitCommand(
                    waiting.action, to: waiting.function, value: waiting.value,
                    touched: waiting.touched)
            }
        case .functions(let functions):
            self.functions = functions
        case .signal(let rssi):
            signal = rssi
        case .broadcast(let message):
            reader = StatusReader(message)
        case .bye(reason: "idle") where status == .connected:
            rest()
        case .bye(let reason):
            endSessions()
            link.close()
            switch reason {
            case "idle": status = .stopped("Disconnected to save power.")
            case "expired": status = .stopped("Your access has expired.")
            case "paused": status = .stopped("Your access is paused.")
            case "unknown", "revoked": status = .accessLost("Your access has ended.")
            case "invitation_invalid":
                status = .accessLost("This invitation has expired or was already used.")
            default: status = .stopped("The house ended the connection.")
            }
        case .result(let id, let error):
            finish(id, error: error)
        case .unknown:
            break
        }
    }

    private func drop(_ central: UUID) {
        link.drop(central)
        sessions[central] = nil
    }

    /// Gives up on a connection that is not what it claims to be. Another
    /// connection that works is not affected.
    private func fail(_ central: UUID) {
        if let active, active != central { return drop(central) }
        // Probably a stranger; the house may still come before the time limit.
        if active == nil, status == .reconnecting { return drop(central) }
        link.close()
        endSessions()
        status = .stopped("The connection could not be secured.")
    }
}

extension HouseConnection: PeripheralLinkDelegate {
    func linkDidChange(_ availability: PeripheralLink.Availability) {
        guard !isDemo else { return }
        switch (availability, status) {
        case (.unavailable(let reason), .searching), (.unavailable(let reason), .connected),
            (.unavailable(let reason), .reconnecting):
            // A command must not run by surprise when Bluetooth is back.
            waiting = nil
            busy = []
            status = .unavailable(reason)
        case (.ready, .unavailable):
            status = .searching
        default:
            break
        }
    }

    func linkDidOpen(_ central: UUID) {
        // The house is already connected, so this is someone else.
        guard active == nil else { return link.drop(central) }
        guard let credentials,
              let phoneKey = try? Curve25519.KeyAgreement.PrivateKey(
                rawRepresentation: credentials.privateKey),
              let houseKey = try? Curve25519.KeyAgreement.PublicKey(
                rawRepresentation: credentials.houseKey)
        else { return fail(central) }
        do {
            var handshake = Noise.Handshake(phoneKey: phoneKey, houseKey: houseKey)
            let message = try handshake.start()
            sessions[central] = .handshake(handshake)
            stage = .proxyFound
            link.send(message, to: central)
        } catch {
            fail(central)
        }
    }

    func linkDidReceive(_ message: Data, from central: UUID) {
        do {
            switch sessions[central] {
            case nil:
                break
            case .handshake(var handshake):
                let hello = Hello(
                    device: UIDevice.current.model, invitation: credentials?.invitation)
                let result = try handshake.finish(message, payload: JSONEncoder().encode(hello))
                sessions[central] = .secure(sending: result.sending, receiving: result.receiving)
                // The house has proved its identity, so all others can go.
                stage = .negotiating
                active = central
                sessions.keys.filter { $0 != central }.forEach(drop)
                link.send(result.message, to: central)
            case .secure(let sending, var receiving):
                let plaintext = try receiving.decrypt(message)
                sessions[central] = .secure(sending: sending, receiving: receiving)
                handle(try JSONDecoder().decode(HouseMessage.self, from: plaintext), from: central)
            }
        } catch {
            fail(central)
        }
    }

    func linkDidClose(_ central: UUID) {
        sessions[central] = nil
        if active == nil, sessions.isEmpty { stage = .searching }
        guard central == active else { return }
        Self.log.notice("connection lost")
        if status == .connected {
            // Not sent again, because the house may have done it already.
            let isUnanswered = !pending.isEmpty
            rest()
            if isUnanswered {
                errorMessage = "The connection was lost. Check whether your last change worked."
            }
            return
        }
        // The connection broke before the house welcomed us; keep trying.
        active = nil
        stage = .searching
    }
}
