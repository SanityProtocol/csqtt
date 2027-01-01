import SwiftUI

@main
struct CsqttApp: App {
    @StateObject private var tunnel = Tunnel()
    var body: some Scene {
        WindowGroup {
            TrialScreen().environmentObject(tunnel).onOpenURL { tunnel.link = $0.absoluteString }
        }
    }
}
