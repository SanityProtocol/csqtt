import Foundation
import NetworkExtension

/// The one VPN profile of the trial, and what its extension says.
@MainActor
final class Tunnel: ObservableObject {
    @Published var link = UserDefaults.standard.string(forKey: "link") ?? "" { didSet { UserDefaults.standard.set(link, forKey: "link") } }
    @Published var streams = UserDefaults.standard.object(forKey: "streams") as? Int ?? 6 { didSet { UserDefaults.standard.set(streams, forKey: "streams") } }
    @Published var onlyChosen = false
    @Published var chosen = UserDefaults.standard.string(forKey: "chosen") ?? "ifconfig.me" { didSet { UserDefaults.standard.set(chosen, forKey: "chosen") } }
    @Published private(set) var state = NEVPNStatus.disconnected
    @Published private(set) var numbers = ""
    @Published private(set) var trouble = ""
    private var manager: NETunnelProviderManager?

    init() {
        NotificationCenter.default.addObserver(forName: .NEVPNStatusDidChange, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.look() }
        }
        Task {
            manager = try? await NETunnelProviderManager.loadAllFromPreferences().first
            look()
            while true {
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                ask()
            }
        }
    }

    var read: Link? { Link(link) }
    var off: Bool { state == .disconnected || state == .invalid }

    var words: String {
        switch state {
        case .connecting: return "подключается…"
        case .connected: return "подключено"
        case .reasserting: return "переподключается…"
        case .disconnecting: return "отключается…"
        default: return "отключено"
        }
    }

    private func look() {
        state = manager?.connection.status ?? .disconnected
        if off { numbers = "" }
    }

    private func ask() {
        guard state == .connected, let session = manager?.connection as? NETunnelProviderSession else { return }
        try? session.sendProviderMessage(Data("?".utf8)) { answer in
            guard let answer else { return }
            Task { @MainActor in self.numbers = String(decoding: answer, as: UTF8.self) }
        }
    }

    func toggle() {
        guard off else { manager?.connection.stopVPNTunnel(); return }
        trouble = ""
        Task {
            do {
                let manager = self.manager ?? NETunnelProviderManager()
                let settings = NETunnelProviderProtocol()
                settings.providerBundleIdentifier = (Bundle.main.bundleIdentifier ?? "") + ".tunnel"
                settings.serverAddress = read?.host ?? ""
                settings.providerConfiguration = ["link": link, "streams": streams, "device": device, "chosen": onlyChosen ? chosen : ""]
                manager.protocolConfiguration = settings
                manager.localizedDescription = "csqtt"
                manager.isEnabled = true
                try await manager.saveToPreferences()
                try await manager.loadFromPreferences()  // a profile just made starts only after it is read back
                self.manager = manager
                Journal.shared.write("[ПРИЛОЖЕНИЕ] подключить: потоков \(streams), \(onlyChosen ? "только выбранные домены" : "всё через туннель")")
                try manager.connection.startVPNTunnel()
            } catch {
                trouble = error.localizedDescription
                Journal.shared.write("[ПРИЛОЖЕНИЕ] ⚠️ \(error)")
            }
            look()
        }
    }

    private var device: String {
        if let kept = UserDefaults.standard.string(forKey: "device") { return kept }
        let made = randomHex(16)
        UserDefaults.standard.set(made, forKey: "device")
        return made
    }
}
