import Foundation
import Network
import NetworkExtension

/// The trial's extension: our core between iOS and the calls. It writes its own numbers every 5 seconds.
final class PacketTunnelProvider: NEPacketTunnelProvider {
    private static weak var here: PacketTunnelProvider?
    private let queue = DispatchQueue(label: "tunnel")
    private var started: ((Error?) -> Void)?
    private var ending = false
    private var streams = 0, up = 0, down = 0
    private var lastNumbers = ""
    private var clock: DispatchSourceTimer?
    private let path = NWPathMonitor()
    private var online = true
    private static var running: URL { Journal.folder.appendingPathComponent("running") }

    override func startTunnel(options: [String: NSObject]?, completionHandler: @escaping (Error?) -> Void) {
        queue.async { self.start(completionHandler) }
    }

    private func start(_ completion: @escaping (Error?) -> Void) {
        PacketTunnelProvider.here = self
        started = completion
        let build = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? ""
        say("старт, сборка \(build), iOS \(ProcessInfo.processInfo.operatingSystemVersionString), \(numbers())")
        if let last = try? String(contentsOf: PacketTunnelProvider.running, encoding: .utf8) {
            say("⚠️ прошлый запуск кончился сам, не по команде; его последние числа: \(last)")
        }
        let given = (protocolConfiguration as? NETunnelProviderProtocol)?.providerConfiguration ?? [:]
        guard let link = Link(given["link"] as? String ?? "") else { return fail("ссылка не читается") }
        // asked of the system before the tunnel is up: the core asks public servers alone, which a network may not let through
        guard let address = PacketTunnelProvider.lookUp(link.host) else { return fail("адрес сервера не найден") }
        let chosen = (given["chosen"] as? String ?? "").split(whereSeparator: { ", \n".contains($0) }).map(String.init)
        guard let run = link.run(address: address, streams: given["streams"] as? Int ?? 6, device: given["device"] as? String ?? "", onlyChosen: chosen)
        else { return fail("в ссылке нет звонка, в который входят без аккаунта") }
        Core.onWords = { Journal.shared.write(link.hidden($0)) }
        Core.onEvent = { kind, body in PacketTunnelProvider.here?.heard(kind, body) }
        let code = Core.start(run.arguments, settings: run.settings) { _, packets, count in
            guard let packets, let flow = PacketTunnelProvider.here?.packetFlow else { return }
            autoreleasepool {
                var batch: [Data] = [], families: [NSNumber] = []
                batch.reserveCapacity(count); families.reserveCapacity(count)
                for packet in UnsafeBufferPointer(start: packets, count: count) where packet.length > 0 {
                    batch.append(Data(bytes: packet.bytes, count: packet.length))
                    families.append(NSNumber(value: packet.bytes[0] >> 4 == 6 ? AF_INET6 : AF_INET))
                }
                flow.writePackets(batch, withProtocols: families)
            }
        }
        guard code == 0 else { return fail("ядро не запустилось: \(code)") }
        Core.command(run.first)
        watchNetwork()
        let clock = DispatchSource.makeTimerSource(queue: queue)
        clock.schedule(deadline: .now() + 5, repeating: 5)
        clock.setEventHandler { [weak self] in self?.tick() }
        clock.resume()
        self.clock = clock
    }

    private func heard(_ kind: String, _ body: [String: Any]) {
        switch kind {
        case "CONFIG":
            if let given = Core.addresses(body) { queue.async { self.configure(given.address, given.dns) } }
        case "STATS":
            queue.async {
                self.streams = body["active"] as? Int ?? 0
                self.up = body["bytes_up"] as? Int ?? 0
                self.down = body["bytes_down"] as? Int ?? 0
            }
        case "EXIT":
            queue.async { self.ended(body["code"] as? Int ?? -1) }
        case "READY", "DOWN", "WORKERS", "PROGRESS", "NETWORK_SUSPECT", "ACTIVE_ZERO": say("событие \(kind) \(body)")
        // the rest by name alone: links, logins and the server's words are nobody's to read in a journal that is handed over
        default: say("событие \(kind)")
        }
    }

    private func configure(_ address: String, _ dns: String) {
        let settings = NEPacketTunnelNetworkSettings(tunnelRemoteAddress: "127.0.0.1")
        settings.mtu = 1500
        settings.ipv4Settings = NEIPv4Settings(addresses: [address], subnetMasks: ["255.255.255.255"])
        settings.ipv4Settings?.includedRoutes = [.default()]
        // into the tunnel and lost there: past it, IPv6 would show the phone's own address
        settings.ipv6Settings = NEIPv6Settings(addresses: ["fd00:6373::2"], networkPrefixLengths: [128])
        settings.ipv6Settings?.includedRoutes = [.default()]
        settings.dnsSettings = NEDNSSettings(servers: [dns])
        setTunnelNetworkSettings(settings) { error in
            self.queue.async {
                if let error { return self.fail("iOS не приняла настройки сети: \(error.localizedDescription)") }
                self.say("подключено, \(self.numbers())")
                guard let started = self.started else { return }  // new addresses in the middle of a run
                self.started = nil
                self.read()
                started(nil)
            }
        }
    }

    private func read() {
        packetFlow.readPackets { [weak self] packets, _ in
            autoreleasepool {
                let held = packets.map { $0 as NSData }
                withExtendedLifetime(held) {
                    let batch = held.map { csqtt_packet(bytes: $0.bytes.assumingMemoryBound(to: UInt8.self), length: $0.length) }
                    csqtt_packets_in(batch, batch.count)
                }
            }
            self?.read()
        }
    }

    private func tick() {
        lastNumbers = numbers()
        say(lastNumbers)
        try? lastNumbers.write(to: PacketTunnelProvider.running, atomically: false, encoding: .utf8)
    }

    private func numbers() -> String {
        let n = Numbers.now()
        return "память \(Numbers.mb(n.footprint)) МБ, осталось \(Numbers.mb(n.left)), наибольшая \(Numbers.mb(n.most)); потоков \(streams), мимо туннеля \(n.tcp); "
            + "файлов \(n.files) из \(Numbers.fileLimit), нитей \(n.threads); ↑\(up / 1_000_000) ↓\(down / 1_000_000) МБ"
    }

    private func watchNetwork() {
        path.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let online = path.status != .unsatisfied
            self.say("сеть: \(online ? path.availableInterfaces.first.map { "\($0.type)" } ?? "есть" : "нет")")
            if online != self.online {
                self.online = online
                Core.command(online ? "RESUME" : "PAUSE")
            }
        }
        path.start(queue: queue)
    }

    override func sleep(completionHandler: @escaping () -> Void) {
        say("сон")
        Core.command("DIM")
        completionHandler()
    }

    override func wake() {
        say("проснулся")
        Core.command("WAKE")
    }

    override func handleAppMessage(_ message: Data, completionHandler: ((Data?) -> Void)?) {
        queue.async { completionHandler?(Data(self.numbers().utf8)) }
    }

    override func stopTunnel(with reason: NEProviderStopReason, completionHandler: @escaping () -> Void) {
        queue.async {
            self.ending = true
            self.say("стоп, причина \(reason.rawValue), \(self.numbers())")
            let code = csqtt_stop(5000)
            self.say("ядро кончило: \(code), \(self.numbers())")
            self.leave(completionHandler)
        }
    }

    /// The core ended by itself: a refusal, or a fault.
    private func ended(_ code: Int) {
        guard !ending else { return }
        fail("ядро кончило само, код \(code)")
    }

    private func fail(_ why: String) {
        guard !ending else { return }
        ending = true
        say("⚠️ \(why)")
        let error = NSError(domain: "csqtt", code: 1, userInfo: [NSLocalizedDescriptionKey: why])
        leave {
            if let started = self.started { started(error) } else { self.cancelTunnelWithError(error) }
        }
    }

    /// One run per process (rust-client/face.rs): the next start is a fresh one.
    private func leave(_ goodbye: () -> Void) {
        clock?.cancel()
        path.cancel()
        try? FileManager.default.removeItem(at: PacketTunnelProvider.running)
        Journal.shared.finish()
        goodbye()
        queue.asyncAfter(deadline: .now() + 0.5) { exit(0) }
    }

    private func say(_ words: String) { Journal.shared.write("[РАСШИРЕНИЕ] \(words)") }

    private static func lookUp(_ host: String) -> String? {
        var hints = addrinfo(), list: UnsafeMutablePointer<addrinfo>?
        hints.ai_family = AF_INET; hints.ai_socktype = SOCK_DGRAM
        guard getaddrinfo(host, nil, &hints, &list) == 0, let list else { return nil }
        defer { freeaddrinfo(list) }
        var name = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        guard getnameinfo(list.pointee.ai_addr, list.pointee.ai_addrlen, &name, socklen_t(name.count), nil, 0, NI_NUMERICHOST) == 0 else { return nil }
        return String(cString: name)
    }
}
