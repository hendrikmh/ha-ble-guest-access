import AVFoundation
import SwiftUI

/// Shows the camera and reports the first QR code it sees.
struct ScannerView: UIViewControllerRepresentable {
    let onCode: (String) -> Void

    func makeUIViewController(context: Context) -> ScannerViewController {
        ScannerViewController(onCode: onCode)
    }

    func updateUIViewController(_ controller: ScannerViewController, context: Context) {}
}

final class ScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    private let onCode: (String) -> Void
    private let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "scanner")
    private var preview: AVCaptureVideoPreviewLayer?
    private var rotation: AVCaptureDevice.RotationCoordinator?
    private var finished = false
    private let messageLabel = UILabel()

    init(onCode: @escaping (String) -> Void) {
        self.onCode = onCode
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        addMessageLabel()
        observeSession()
        guard let camera = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: camera), session.canAddInput(input)
        else { return show("The camera could not be opened.") }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else {
            return show("The camera cannot read QR codes.")
        }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]

        let preview = AVCaptureVideoPreviewLayer(session: session)
        preview.videoGravity = .resizeAspectFill
        view.layer.insertSublayer(preview, at: 0)
        self.preview = preview
        rotation = AVCaptureDevice.RotationCoordinator(device: camera, previewLayer: preview)
        sessionQueue.async { [session] in session.startRunning() }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.frame = view.bounds
        if let angle = rotation?.videoRotationAngleForHorizonLevelPreview,
           let connection = preview?.connection, connection.isVideoRotationAngleSupported(angle) {
            connection.videoRotationAngle = angle
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        sessionQueue.async { [session] in session.stopRunning() }
    }

    private func addMessageLabel() {
        messageLabel.textColor = .white
        messageLabel.font = .preferredFont(forTextStyle: .body)
        messageLabel.adjustsFontForContentSizeCategory = true
        messageLabel.textAlignment = .center
        messageLabel.numberOfLines = 0
        messageLabel.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(messageLabel)
        let margins = view.layoutMarginsGuide
        NSLayoutConstraint.activate([
            messageLabel.leadingAnchor.constraint(equalTo: margins.leadingAnchor),
            messageLabel.trailingAnchor.constraint(equalTo: margins.trailingAnchor),
            messageLabel.centerYAnchor.constraint(equalTo: margins.centerYAnchor),
        ])
    }

    /// The session reports problems on any thread; the selectors switch to the main thread.
    private func observeSession() {
        let center = NotificationCenter.default
        center.addObserver(
            self, selector: #selector(sessionWasInterrupted),
            name: AVCaptureSession.wasInterruptedNotification, object: session)
        center.addObserver(
            self, selector: #selector(sessionFailed),
            name: AVCaptureSession.runtimeErrorNotification, object: session)
        for name in [
            AVCaptureSession.interruptionEndedNotification,
            AVCaptureSession.didStartRunningNotification,
        ] {
            center.addObserver(
                self, selector: #selector(sessionIsBack), name: name, object: session)
        }
    }

    @objc private nonisolated func sessionWasInterrupted(_ notification: Notification) {
        let value = notification.userInfo?[AVCaptureSessionInterruptionReasonKey] as? Int
        let inUse = value == AVCaptureSession.InterruptionReason
            .videoDeviceInUseByAnotherClient.rawValue
        DispatchQueue.main.async { [weak self] in
            self?.show(
                inUse
                    ? "The camera is in use by another app or by iPhone Mirroring."
                    : "The camera is paused.")
        }
    }

    @objc private nonisolated func sessionFailed(_ notification: Notification) {
        DispatchQueue.main.async { [weak self] in
            self?.show("The camera stopped working. Close the scanner and try again.")
        }
    }

    @objc private nonisolated func sessionIsBack(_ notification: Notification) {
        DispatchQueue.main.async { [weak self] in self?.show(nil) }
    }

    private func show(_ message: String?) {
        messageLabel.text = message
    }

    func metadataOutput(
        _ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject],
        from connection: AVCaptureConnection
    ) {
        guard !finished,
              let code = objects.first as? AVMetadataMachineReadableCodeObject,
              let text = code.stringValue
        else { return }
        finished = true
        onCode(text)
    }
}
