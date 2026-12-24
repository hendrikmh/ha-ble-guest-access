import CoreBluetooth
import Foundation

/// Listens for the broadcasts of the house. It never connects to anything.
///
/// Everything except `start` and `stop` runs on its own queue, because there can
/// be hundreds of advertisements per second around the device.
final class StatusReceiver: NSObject, @unchecked Sendable {
    /// Not the UUID that this device advertises.
    private static let service = CBUUID(string: "7D3A1004-5B1E-4C7A-9F2D-3E8C61B0A4D1")
    /// Packets are repeated many times. Several devices may have one on air.
    private static let remembered = 16

    private let queue = DispatchQueue(label: "status receiver")
    private let onPacket: @MainActor @Sendable (Data) -> Void
    private var manager: CBCentralManager?
    private var isWanted = false
    private var seen: [Data] = []

    /// Calls `onPacket` once for each different packet, also for other devices'.
    init(onPacket: @escaping @MainActor @Sendable (Data) -> Void) {
        self.onPacket = onPacket
    }

    func start() {
        queue.async { [self] in
            guard !isWanted else { return }
            isWanted = true
            seen = []
            // A new one each time, because the device may have slept since. It
            // reports its state, and then the scan starts.
            manager = CBCentralManager(
                delegate: self, queue: queue,
                options: [CBCentralManagerOptionShowPowerAlertKey: false])
        }
    }

    func stop() {
        queue.async { [self] in
            guard isWanted else { return }
            isWanted = false
            if manager?.state == .poweredOn { manager?.stopScan() }
            manager = nil
        }
    }

    private func scan() {
        guard isWanted, let manager, manager.state == .poweredOn else { return }
        // iOS would otherwise report the house only once.
        manager.scanForPeripherals(
            withServices: nil, options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
    }
}

extension StatusReceiver: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        scan()
    }

    func centralManager(
        _ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any], rssi: NSNumber
    ) {
        guard isWanted,
              let services = advertisementData[CBAdvertisementDataServiceDataKey]
                as? [CBUUID: Data],
              let packet = services[Self.service], packet.count == StatusReader.packetSize,
              !seen.contains(packet)
        else { return }
        seen.append(packet)
        if seen.count > Self.remembered { seen.removeFirst() }
        Task { @MainActor [onPacket] in onPacket(packet) }
    }
}
