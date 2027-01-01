import Foundation
import UIKit

/// One run of the check: the core in this ordinary app, a relay and a server at the other end, load.c in a VPN's place.
@MainActor
final class Check: ObservableObject {
    enum State: Equatable { case waiting, going, done(Bool) }

    /// Where the other end is: csqttcheck://run?peer=…&password=…&turn=…&user=…&pass=…&tunnel=…&past=…&port=…
    struct Place {
        let peer, password, turn, user, pass, tunnel, past: String
        let port: UInt16

        init?(_ text: String) {
            guard let parts = URLComponents(string: text.trimmingCharacters(in: .whitespacesAndNewlines)), parts.scheme == "csqttcheck" else { return nil }
            func value(_ name: String) -> String { parts.queryItems?.first { $0.name == name }?.value ?? "" }
            (peer, password, turn, user, pass) = (value("peer"), value("password"), value("turn"), value("user"), value("pass"))
            (tunnel, past, port) = (value("tunnel"), value("past"), UInt16(value("port")) ?? 2222)
            guard ![peer, password, turn, user, pass, tunnel, past].contains("") else { return nil }
        }
    }

    @Published private(set) var state = State.waiting
    @Published private(set) var step = ""
    @Published private(set) var rows: [String] = []
    @Published var place = UserDefaults.standard.string(forKey: "place") ?? "" { didSet { UserDefaults.standard.set(place, forKey: "place") } }

    static let counts = [20, 6, 3]  // 3: the fewest the core runs
    /// The runs begun so far: each opening of the app makes the next one.
    let turn = UserDefaults.standard.integer(forKey: "turn")
    var streams: Int { Check.counts[turn % Check.counts.count] }

    nonisolated static var report: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("memory-check.txt")
    }

    private var address = ""
    private var ready = 0, active = 0
    private var ended: Int?
    private var base = 0
    private let sampler = Sampler()

    private func say(_ words: String) {
        rows.append(words)
        Check.write(words)
    }

    nonisolated private static let file = DispatchQueue(label: "report")
    nonisolated private static func write(_ words: String) {
        file.async {
            autoreleasepool {
                let line = Data("\(ISO8601DateFormatter().string(from: Date())) \(words)\n".utf8)
                if let handle = try? FileHandle(forWritingTo: report) {
                    _ = try? handle.seekToEnd()
                    try? handle.write(contentsOf: line)
                    try? handle.close()
                } else {
                    try? line.write(to: report)
                }
            }
        }
    }

    func begin() {
        guard state == .waiting, let place = Place(place) else { return }
        state = .going
        UIApplication.shared.isIdleTimerDisabled = true
        if (UserDefaults.standard.string(forKey: "going") ?? "") != "" {
            Check.write("The run before this one ended by itself: iOS closed the app, or it fell")
        }
        UserDefaults.standard.set("yes", forKey: "going")
        Task {
            let right = await run(place)
            if right { UserDefaults.standard.set(turn + 1, forKey: "turn") }
            UserDefaults.standard.set("", forKey: "going")
            Check.write(right ? "Run done" : "Run done, with trouble")
            Check.file.sync {}
            step = ""
            state = .done(right)
            UIApplication.shared.isIdleTimerDisabled = false
        }
    }

    private func rest(_ seconds: Double) async { try? await Task.sleep(nanoseconds: UInt64(seconds * 1e9)) }

    private func wait(_ seconds: Double, for what: () -> Bool) async -> Bool {
        let until = Date().addingTimeInterval(seconds)
        while !what() {
            if Date() > until { return false }
            await rest(0.1)
        }
        return true
    }

    private func run(_ place: Place) async -> Bool {
        var model = utsname()
        uname(&model)
        let name = withUnsafeBytes(of: &model.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
        say("\(streams) streams. \(name), iOS \(UIDevice.current.systemVersion), memory in pages of \(getpagesize() / 1024) KB")
        // the load's own memory and this screen's are there before the core: what is counted from here on is the core's
        _ = load_address("10.0.0.1")
        step = "The app alone"
        for _ in 0..<10 {
            rows.append("…")
            await rest(1)
            rows.removeLast()
        }
        let alone = Numbers.now()
        base = alone.footprint
        say("App alone: \(Numbers.mb(base)) MB, \(alone.threads) threads. iOS lets it open \(Numbers.fileLimit) files")
        sampler.start()

        Core.onWords = { Check.write("core: \($0)") }
        Core.onEvent = { [weak self] kind, body in
            let address = Core.addresses(body)?.address, active = body["active"] as? Int, code = body["code"] as? Int
            Task { @MainActor in
                guard let self else { return }
                switch kind {
                case "CONFIG": self.address = address ?? self.address
                case "READY": self.ready += 1
                case "STATS": self.active = active ?? 0
                case "EXIT": self.ended = code ?? -1
                default: break
                }
            }
        }
        step = "Connecting"
        let arguments = ["--peer", place.peer, "-n", "\(streams)", "--exact-workers", "--listen", "127.0.0.1:0",
                         "--gen", "\(Int(Date().timeIntervalSince1970 * 1000))", "--salt", randomHex(8),
                         "--vk-hash-mode", "server", "--vk-auth-mode", "server", "--ip-routing", "--direct-ips", place.past]
        let settings = ["CSQTT_EVENTS": "1", "CSQTT_OWNER_CONTROLS": "1", "CSQTT_PASSWORD": place.password, "CSQTT_DEVICE_KEY": device]
        let code = Core.start(arguments, settings: settings, packets: load_packets)
        guard code == 0 else {
            say("STOPPED: the core did not start (\(code))")
            return false
        }
        // the relay goes in as the logins an app keeps from its server: no call, no account
        let login: [String: Any] = ["u": place.user, "p": place.pass, "a": ["turn:\(place.turn)?transport=udp"], "e": Int(Date().timeIntervalSince1970) + 86400]
        let logins: [String: Any] = ["v": 1, "streams": 100, "groups": [[[String: Any]]](repeating: [login], count: 10)]
        Core.command("TURN_LOGINS_BOOTSTRAP:" + ((try? JSONSerialization.data(withJSONObject: logins)) ?? Data()).base64EncodedString())
        guard await wait(40, for: { ready > 0 && address != "" || ended != nil }), ended == nil else {
            say("STOPPED: no connection to the other end" + (ended.map { " (the core ended with \($0))" } ?? ""))
            _ = await stop()
            return false
        }
        _ = load_address(address)
        let all = await wait(30, for: { active >= streams })
        if !all { say("Only \(active) of \(streams) streams are up") }
        step = "At rest"
        sampler.restart()
        await rest(10)
        note("At rest")

        var right = all
        for row in Row.all where ended == nil {
            let fine = await load(row, place)
            right = right && fine
        }
        if let ended {
            say("STOPPED: the core ended by itself with \(ended)")
            return false
        }
        step = "At rest again"
        sampler.restart()
        await rest(10)
        note("At rest again")
        let stopped = await stop()
        return stopped && right
    }

    private struct Row {
        let name: String, kind: Int, connections: Int, megabytes: Int, past: Bool, seconds: Double
        static let all = [
            Row(name: "Tunnel, 8 downloads", kind: LOAD_DOWN, connections: 8, megabytes: 40, past: false, seconds: 90),
            Row(name: "Tunnel, 32 downloads", kind: LOAD_DOWN, connections: 32, megabytes: 60, past: false, seconds: 90),
            Row(name: "Tunnel, 8 uploads", kind: LOAD_UP, connections: 8, megabytes: 20, past: false, seconds: 90),
            Row(name: "Past it, 8 downloads", kind: LOAD_DOWN, connections: 8, megabytes: 100, past: true, seconds: 90),
            Row(name: "Past it, 32 downloads", kind: LOAD_DOWN, connections: 32, megabytes: 100, past: true, seconds: 90),
            Row(name: "Past it, 100 downloads", kind: LOAD_DOWN, connections: 100, megabytes: 200, past: true, seconds: 120),
            Row(name: "Past it, 32 nobody reads", kind: LOAD_UNREAD, connections: 32, megabytes: 128, past: true, seconds: 12),
            Row(name: "Past it, 100 nobody reads", kind: LOAD_UNREAD, connections: 100, megabytes: 400, past: true, seconds: 15),
        ]
    }

    private func load(_ row: Row, _ place: Place) async -> Bool {
        step = row.name
        sampler.restart()
        let each = UInt64(row.megabytes * 1_000_000 / row.connections)
        guard load_begin(row.past ? place.past : place.tunnel, place.port, Int32(row.kind), Int32(row.connections), each) == 0 else {
            say("\(row.name): the load did not start")
            return false
        }
        _ = await wait(row.seconds) { load_state(nil) == 0 || ended != nil }
        let files = Numbers.now()
        var result = load_result()
        load_end(&result)
        let right = result.opened == result.asked && result.wrong == 0 && result.refused == 0
            && (row.kind == LOAD_UNREAD || result.finished == result.asked)
        let speed = result.seconds > 0 ? Double(result.bytes) * 8 / 1e6 / result.seconds : 0
        let words = right ? "ok" : "⚠️ opened \(result.opened) of \(result.asked), finished \(result.finished), refused \(result.refused), silent \(result.silent), wrong \(result.wrong)"
        note(row.name, files, words + String(format: ", %.0f s, %.0f Mbit/s, longest pause %.1f s", result.seconds, speed, result.slowest_gap))
        await rest(3)
        return right
    }

    /// The highest since the step began, and the core's part of it.
    private func note(_ name: String, _ files: Numbers = Numbers.now(), _ words: String = "") {
        let most = sampler.most
        say("\(name): core \(Numbers.mb(most - base)) MB (with the app \(Numbers.mb(most))), \(files.files) files" + (words.isEmpty ? "" : "; \(words)"))
    }

    private func stop() async -> Bool {
        step = "Stopping"
        let began = Date()
        let code = await Task.detached { csqtt_stop(8000) }.value
        let after = Numbers.now()
        say(String(format: "Stop: code %d after %.1f s. Still held: ", code, Date().timeIntervalSince(began))
            + "\(Numbers.mb(after.footprint - base)) MB, \(after.files) files, \(after.threads) threads")
        let again = Core.start([], settings: [:], packets: load_packets)
        say("A second start in one process is refused: \(again == -1 ? "yes" : "NO (\(again))")")
        sampler.stop()
        return code == 0 && again == -1
    }

    private var device: String {
        if let kept = UserDefaults.standard.string(forKey: "device") { return kept }
        let made = randomHex(16)
        UserDefaults.standard.set(made, forKey: "device")
        return made
    }
}

/// Reads the footprint ten times a second.
private final class Sampler: @unchecked Sendable {
    private let lock = NSLock()
    private var highest = 0, timer: DispatchSourceTimer?

    var most: Int { lock.withLock { highest } }

    func restart() {
        lock.withLock { highest = 0 }
        look()
    }

    private func look() {
        let now = Numbers.now(files: false).footprint
        lock.withLock { highest = max(highest, now) }
    }

    func start() {
        let timer = DispatchSource.makeTimerSource(queue: DispatchQueue(label: "sampler"))
        timer.schedule(deadline: .now(), repeating: 0.1)
        timer.setEventHandler { [weak self] in self?.look() }
        timer.resume()
        self.timer = timer
    }

    func stop() {
        timer?.cancel()
        timer = nil
    }
}
