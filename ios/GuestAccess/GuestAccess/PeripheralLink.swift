import CoreBluetooth
import Foundation
import OSLog

@MainActor
protocol PeripheralLinkDelegate: AnyObject {
    func linkDidChange(_ availability: PeripheralLink.Availability)
    func linkDidOpen(_ central: UUID)
    func linkDidReceive(_ message: Data, from central: UUID)
    /// Also called when the central broke the packet format.
    func linkDidClose(_ central: UUID)
}

/// Offers the Bluetooth service that Home Assistant connects to, and carries
/// whole messages. It knows nothing about their content.
///
/// Anyone nearby can connect, so there can be more than one central until the
/// house has proved its identity.
@MainActor
final class PeripheralLink: NSObject {
    enum Availability: Equatable {
        case starting
        case ready
        case unavailable(String)
    }

    private struct Peer {
        let central: CBCentral
        var outgoing: [Data] = []
        var reassembler = Framing.Reassembler()
    }

    /// Room for strangers next to the house.
    private static let maximumPeers = 4
    private static let service = CBUUID(string: "7D3A1001-5B1E-4C7A-9F2D-3E8C61B0A4D1")
    private static let toHouse = CBUUID(string: "7D3A1002-5B1E-4C7A-9F2D-3E8C61B0A4D1")
    private static let toPhone = CBUUID(string: "7D3A1003-5B1E-4C7A-9F2D-3E8C61B0A4D1")

    weak var delegate: PeripheralLinkDelegate?

    private var availability = Availability.starting {
        didSet { delegate?.linkDidChange(availability) }
    }

    private static let log = Logger(subsystem: "GuestAccess", category: "link")

    private var manager: CBPeripheralManager?
    private var toHouseCharacteristic: CBMutableCharacteristic?
    private var serviceAdded = false
    private var wantsConnection = false
    private var peers: [UUID: Peer] = [:]

    /// Becomes connectable. The first call asks for the Bluetooth permission.
    func open() {
        wantsConnection = true
        if manager == nil {
            manager = CBPeripheralManager(delegate: self, queue: .main)
        } else {
            // Bluetooth may still be off since the last time.
            delegate?.linkDidChange(availability)
        }
        advertise()
    }

    /// Forgets the Bluetooth manager, so that `open` starts with a new one. After
    /// the device has slept, the old one may no longer advertise.
    func reset() {
        manager?.delegate = nil
        manager?.stopAdvertising()
        manager = nil
        toHouseCharacteristic = nil
        serviceAdded = false
        peers = [:]
        availability = .starting
    }

    /// Stops being connectable. iOS offers no way to disconnect a central, so an
    /// existing connection is only ignored until the house drops it.
    func close() {
        wantsConnection = false
        manager?.stopAdvertising()
        peers = [:]
    }

    /// Ignores one central from now on.
    func drop(_ central: UUID) {
        peers[central] = nil
    }

    func send(_ message: Data, to central: UUID) {
        guard let peer = peers[central] else { return }
        peers[central]?.outgoing += Framing.split(
            message, packetSize: peer.central.maximumUpdateValueLength)
        transmit()
    }

    private func transmit() {
        guard let manager, let toHouseCharacteristic else { return }
        for (identifier, peer) in peers {
            for packet in peer.outgoing {
                // If the queue is full, peripheralManagerIsReady continues here.
                guard manager.updateValue(
                    packet, for: toHouseCharacteristic, onSubscribedCentrals: [peer.central])
                else { return }
                peers[identifier]?.outgoing.removeFirst()
            }
        }
    }

    /// Also runs during a connection: proxies can only measure the signal
    /// strength of advertisements.
    private func advertise() {
        Self.log.notice("""
            advertise: wanted \(self.wantsConnection), service \(self.serviceAdded), \
            state \(self.manager?.state.rawValue ?? -1), \
            already \(self.manager?.isAdvertising ?? false)
            """)
        guard let manager, manager.state == .poweredOn, serviceAdded, wantsConnection,
              !manager.isAdvertising
        else { return }
        manager.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [Self.service]])
    }

    private func remove(_ central: UUID) {
        guard peers.removeValue(forKey: central) != nil else { return }
        delegate?.linkDidClose(central)
    }

    private func addService() {
        guard let manager else { return }
        let toHouse = CBMutableCharacteristic(
            type: Self.toHouse, properties: .notify, value: nil, permissions: .readable)
        let toPhone = CBMutableCharacteristic(
            type: Self.toPhone, properties: .write, value: nil, permissions: .writeable)
        let service = CBMutableService(type: Self.service, primary: true)
        service.characteristics = [toHouse, toPhone]
        toHouseCharacteristic = toHouse
        manager.removeAllServices()
        manager.add(service)
    }
}

// CoreBluetooth calls these on the main queue, as requested above.
extension PeripheralLink: CBPeripheralManagerDelegate {
    nonisolated func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        MainActor.assumeIsolated {
            Self.log.notice("Bluetooth state \(peripheral.state.rawValue)")
            serviceAdded = false
            for central in peers.keys { remove(central) }
            switch peripheral.state {
            case .poweredOn: addService()
            case .poweredOff: availability = .unavailable("Turn on Bluetooth.")
            case .unauthorized:
                availability = .unavailable("Allow Bluetooth for this app in Settings.")
            case .unsupported:
                availability = .unavailable("This device does not support Bluetooth.")
            default: availability = .starting
            }
        }
    }

    nonisolated func peripheralManager(
        _ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?
    ) {
        MainActor.assumeIsolated {
            if let error {
                availability = .unavailable(error.localizedDescription)
                return
            }
            serviceAdded = true
            availability = .ready
            advertise()
        }
    }

    nonisolated func peripheralManagerDidStartAdvertising(
        _ peripheral: CBPeripheralManager, error: Error?
    ) {
        MainActor.assumeIsolated {
            if let error {
                Self.log.error("advertising failed: \(error.localizedDescription)")
                availability = .unavailable(error.localizedDescription)
            } else {
                Self.log.notice("advertising")
            }
        }
    }

    nonisolated func peripheralManager(
        _ peripheral: CBPeripheralManager, central: CBCentral,
        didSubscribeTo characteristic: CBCharacteristic
    ) {
        MainActor.assumeIsolated {
            // The same central again: it lost the connection unnoticed.
            // The delegate may close the link now.
            remove(central.identifier)
            guard wantsConnection, peers.count < Self.maximumPeers else { return }
            peers[central.identifier] = Peer(central: central)
            delegate?.linkDidOpen(central.identifier)
        }
    }

    nonisolated func peripheralManager(
        _ peripheral: CBPeripheralManager, central: CBCentral,
        didUnsubscribeFrom characteristic: CBCharacteristic
    ) {
        MainActor.assumeIsolated {
            remove(central.identifier)
            advertise()
        }
    }

    nonisolated func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        MainActor.assumeIsolated { transmit() }
    }

    nonisolated func peripheralManager(
        _ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]
    ) {
        MainActor.assumeIsolated {
            guard let first = requests.first else { return }
            // The packets are complete writes, never parts at an offset.
            guard requests.allSatisfy({ $0.offset == 0 }) else {
                peripheral.respond(to: first, withResult: .invalidOffset)
                return
            }
            peripheral.respond(to: first, withResult: .success)
            for request in requests {
                let central = request.central.identifier
                do {
                    if let message = try peers[central]?.reassembler.feed(request.value ?? Data()) {
                        delegate?.linkDidReceive(message, from: central)
                    }
                } catch {
                    remove(central)
                }
            }
        }
    }
}
