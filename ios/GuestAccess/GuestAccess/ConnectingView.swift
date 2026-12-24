import SwiftUI

/// How far the connection to the house has come.
enum ConnectionStage: Int, CaseIterable {
    case searching, proxyFound, negotiating, connected

    var title: String {
        switch self {
        case .searching: "Searching for the house"
        case .proxyFound: "Proxy found"
        case .negotiating: "Negotiating secure access"
        case .connected: "Connected"
        }
    }
}

/// Shows the radar and the stages until the house is connected.
struct ConnectingView: View {
    let stage: ConnectionStage
    var isDemo = false
    /// Called when the last stage has been visible for a moment.
    let onFinish: () -> Void

    /// Most stages take only a fraction of a second, so each one is shown for a
    /// short time.
    @State private var shown = ConnectionStage.searching

    var body: some View {
        VStack(spacing: 24) {
            RadarView(stage: shown)
                .frame(maxWidth: 380)
                .aspectRatio(1.5, contentMode: .fit)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 12) {
                ForEach(ConnectionStage.allCases, id: \.self) { row($0) }
            }
            Text(
                isDemo
                    ? "This is a demo. It does not use Bluetooth."
                    : "This works only at the house, with Bluetooth turned on.")
                .font(.footnote)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
        .padding()
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .task(id: stage) { await follow() }
    }

    private func row(_ row: ConnectionStage) -> some View {
        let isDone = row.rawValue < shown.rawValue || shown == .connected
        return HStack(spacing: 12) {
            Group {
                if isDone {
                    Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
                } else if row == shown {
                    ProgressView()
                } else {
                    Image(systemName: "circle").foregroundStyle(.tertiary)
                }
            }
            .frame(width: 24, height: 24)
            Text(row.title)
                .fontWeight(row == shown ? .semibold : .regular)
                .foregroundStyle(row.rawValue <= shown.rawValue ? .primary : .secondary)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(row.title)
        .accessibilityValue(isDone ? "Done" : row == shown ? "In progress" : "Not started")
    }

    private func follow() async {
        do {
            if stage.rawValue < shown.rawValue { shown = stage }
            while let next = ConnectionStage(rawValue: shown.rawValue + 1),
                  next.rawValue <= stage.rawValue {
                try await Task.sleep(for: .milliseconds(250))
                withAnimation { shown = next }
            }
            if shown == .connected {
                try await Task.sleep(for: .milliseconds(500))
                onFinish()
            }
        } catch {
            // The stage changed, or the view is gone.
        }
    }
}

/// A radar seen at an angle, with this device in the middle. The position of
/// the proxy is only a picture: Bluetooth does not tell the direction.
private struct RadarView: View {
    let stage: ConnectionStage

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private static let proxyAngle = -0.6
    private static let proxyDistance = 0.78

    var body: some View {
        TimelineView(.animation(paused: reduceMotion)) { timeline in
            let time = reduceMotion ? 0 : timeline.date.timeIntervalSinceReferenceDate
            Canvas { context, size in
                draw(in: context, plane: Plane(size: size), time: time)
            }
        }
    }

    /// Projects points on the radar disc to the screen.
    private struct Plane {
        let center: CGPoint
        let radius: Double

        init(size: CGSize) {
            center = CGPoint(x: size.width / 2, y: size.height * 0.56)
            radius = min(size.width * 0.42, size.height * 0.8)
        }

        /// Distance and height are relative to the radius of the disc.
        func point(_ angle: Double, _ distance: Double, height: Double = 0) -> CGPoint {
            let depth = distance * sin(angle)
            let scale = radius / (1 - 0.22 * depth)
            return CGPoint(
                x: center.x + distance * cos(angle) * scale,
                y: center.y + (depth * 0.45 - height) * scale)
        }

        func ring(_ distance: Double) -> Path {
            Path { path in
                path.addLines((0..<72).map { point(Double($0) / 72 * 2 * .pi, distance) })
                path.closeSubpath()
            }
        }

        func wedge(from start: Double, to end: Double) -> Path {
            Path { path in
                path.move(to: point(0, 0))
                for step in 0...4 {
                    path.addLine(to: point(start + (end - start) * Double(step) / 4, 1))
                }
                path.closeSubpath()
            }
        }
    }

    private func draw(in context: GraphicsContext, plane: Plane, time: Double) {
        let color: Color = stage == .connected ? .green : .accentColor
        context.fill(plane.ring(1), with: .color(color.opacity(0.08)))
        for distance in [0.25, 0.5, 0.75, 1] {
            context.stroke(
                plane.ring(distance), with: .color(color.opacity(0.35)), lineWidth: 1)
        }
        for angle in [0, Double.pi / 2] {
            let line = Path { path in
                path.move(to: plane.point(angle, 1))
                path.addLine(to: plane.point(angle + .pi, 1))
            }
            context.stroke(line, with: .color(color.opacity(0.2)), lineWidth: 1)
        }
        if stage == .searching {
            drawSweep(in: context, plane: plane, time: time, color: color)
        } else {
            drawProxy(in: context, plane: plane, time: time, color: color)
        }
        drawPhone(in: context, plane: plane)
    }

    private func drawSweep(
        in context: GraphicsContext, plane: Plane, time: Double, color: Color
    ) {
        let slices = 24
        let width = Double.pi / 2 / Double(slices)
        let front = time.remainder(dividingBy: 3) / 3 * 2 * .pi
        for slice in 0..<slices {
            let end = front - Double(slice) * width
            let opacity = 0.45 * (1 - Double(slice) / Double(slices))
            context.fill(
                plane.wedge(from: end - width, to: end), with: .color(color.opacity(opacity)))
        }
        let wave = (time / 2).truncatingRemainder(dividingBy: 1)
        context.stroke(
            plane.ring(max(wave, 0.01)), with: .color(color.opacity(1 - wave)), lineWidth: 2)
    }

    private func drawProxy(
        in context: GraphicsContext, plane: Plane, time: Double, color: Color
    ) {
        let foot = plane.point(Self.proxyAngle, Self.proxyDistance)
        let top = plane.point(Self.proxyAngle, Self.proxyDistance, height: 0.3)
        let hand = plane.point(0, 0, height: 0.2)
        let mast = Path { path in
            path.move(to: foot)
            path.addLine(to: top)
        }
        context.stroke(mast, with: .color(color), lineWidth: 2)

        let link = Path { path in
            path.move(to: hand)
            path.addLine(to: top)
        }
        let isSecure = stage == .connected
        context.stroke(
            link, with: .color(color.opacity(isSecure ? 1 : 0.4)),
            style: StrokeStyle(lineWidth: isSecure ? 3 : 2, dash: isSecure ? [] : [4, 4]))
        if stage == .negotiating {
            for offset in [0, 0.5] {
                // Dots run back and forth, like the messages of the handshake.
                let position = abs((time + offset * 2).truncatingRemainder(dividingBy: 2) - 1)
                let dot = CGPoint(
                    x: hand.x + (top.x - hand.x) * position,
                    y: hand.y + (top.y - hand.y) * position)
                context.fill(circle(at: dot, radius: 4), with: .color(color))
            }
        }

        let pulse = 1 + 0.15 * sin(time * 4)
        context.fill(circle(at: top, radius: 18 * pulse), with: .color(color.opacity(0.25)))
        context.fill(circle(at: top, radius: 13), with: .color(color))
        let symbol = switch stage {
        case .searching, .proxyFound: "antenna.radiowaves.left.and.right"
        case .negotiating: "key.fill"
        case .connected: "lock.fill"
        }
        draw(symbol, at: top, size: 14, color: .white, in: context)
    }

    private func drawPhone(in context: GraphicsContext, plane: Plane) {
        let foot = plane.point(0, 0)
        context.fill(
            Path(ellipseIn: CGRect(x: foot.x - 14, y: foot.y - 5, width: 28, height: 10)),
            with: .color(.black.opacity(0.25)))
        draw(
            "iphone", at: plane.point(0, 0, height: 0.14), size: 40, color: .primary, in: context)
    }

    private func circle(at center: CGPoint, radius: Double) -> Path {
        Path(ellipseIn: CGRect(
            x: center.x - radius, y: center.y - radius, width: 2 * radius, height: 2 * radius))
    }

    /// Draws an SF Symbol that fits into a square.
    private func draw(
        _ symbol: String, at center: CGPoint, size: Double, color: Color,
        in context: GraphicsContext
    ) {
        var image = context.resolve(Image(systemName: symbol))
        image.shading = .color(color)
        let scale = size / max(image.size.width, image.size.height)
        let width = image.size.width * scale, height = image.size.height * scale
        context.draw(
            image,
            in: CGRect(
                x: center.x - width / 2, y: center.y - height / 2, width: width, height: height))
    }
}

#Preview("Searching") { ConnectingView(stage: .searching) {} }
#Preview("Connected") { ConnectingView(stage: .connected) {} }
