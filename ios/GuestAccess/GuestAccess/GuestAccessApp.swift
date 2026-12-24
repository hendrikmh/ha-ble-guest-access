import SwiftUI

@main
struct GuestAccessApp: App {
    @StateObject private var house = HouseConnection()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(house)
                #if DEBUG
                .task {
                    // For screenshots in the simulator, which has no camera.
                    if CommandLine.arguments.contains("-demo") { house.startDemo() }
                }
                #endif
        }
        .onChange(of: scenePhase) { _, phase in
            switch phase {
            case .active: house.resume()
            case .background: house.suspend()
            default: break
            }
        }
    }
}
