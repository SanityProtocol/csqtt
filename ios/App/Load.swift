import Foundation
import Network

/// The trial's load. The app's own traffic goes into the tunnel, so the app can make it by itself.
@MainActor
final class Load: ObservableObject {
    @Published private(set) var going = ""
    @Published private(set) var open = 0
    @Published private(set) var megabytes = 0.0
    private var connections: [NWConnection] = []
    private var ready: Set<ObjectIdentifier> = []
    private var bytes = 0
    private var run = 0

    /// Downloads and uploads without an end; the first `unread` of them ask and then read nothing.
    func begin(_ name: String, host: String, down: Int, up: Int = 0, unread: Int = 0) {
        end()
        going = name; bytes = 0; megabytes = 0
        Journal.shared.write("[НАГРУЗКА] \(name): \(host), вниз \(down), вверх \(up), не читаются \(unread)")
        for i in 0..<(down + up) { connect(host, up: i >= down, reads: i >= unread, run: run) }
        let now = run
        Task {
            while now == run {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard now == run else { return }
                megabytes = Double(bytes) / 1_000_000
            }
        }
    }

    func end() {
        if !going.isEmpty { Journal.shared.write("[НАГРУЗКА] конец: \(going), \(bytes / 1_000_000) МБ, открыто \(open)") }
        run += 1
        connections.forEach { $0.cancel() }
        connections = []; ready = []; open = 0; going = ""
    }

    private func connect(_ host: String, up: Bool, reads: Bool, run: Int) {
        let connection = NWConnection(host: NWEndpoint.Host(host), port: 443, using: .tls)
        connections.append(connection)
        let again: (Double) -> Void = { [weak self, weak connection] pause in
            if let self, let connection { self.replace(connection, after: pause) { self.connect(host, up: up, reads: reads, run: run) } }
        }
        connection.stateUpdateHandler = { [weak self, weak connection] state in
            MainActor.assumeIsolated {
                guard let self, let connection, run == self.run else { return }
                switch state {
                case .ready:
                    self.ready.insert(ObjectIdentifier(connection))
                    self.open = self.ready.count
                    let words = up ? "POST /__up HTTP/1.1\r\nHost: \(host)\r\nContent-Length: 1000000000\r\n\r\n"
                        : "GET /__down?bytes=\(Load.size) HTTP/1.1\r\nHost: \(host)\r\n\r\n"
                    connection.send(content: Data(words.utf8), completion: .contentProcessed { _ in })
                    if up { self.send(connection, run) } else if reads { self.receive(connection, run, left: Load.size, again) }
                case .failed(let error), .waiting(let error):
                    Journal.shared.write("[НАГРУЗКА] соединение: \(error)")
                    again(1)
                default: break
                }
            }
        }
        connection.start(queue: .main)
    }

    /// One that ended makes room for a new one, so the number stays. Whoever sees the end first says it; the second finds it gone.
    private func replace(_ old: NWConnection, after pause: Double, _ make: @escaping @MainActor () -> Void) {
        guard let at = connections.firstIndex(where: { $0 === old }) else { return }
        connections.remove(at: at)
        ready.remove(ObjectIdentifier(old))
        open = ready.count
        old.stateUpdateHandler = nil
        old.cancel()
        let now = run
        Task {
            try? await Task.sleep(nanoseconds: UInt64(pause * 1e9))
            if now == run { make() }
        }
    }

    private func receive(_ connection: NWConnection, _ run: Int, left: Int, _ again: @escaping (Double) -> Void) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, done, error in
            MainActor.assumeIsolated {
                guard let self, run == self.run else { return }
                let came = data?.count ?? 0
                self.bytes += came
                if error != nil { again(1) } else if done || left <= came { again(0) } else { self.receive(connection, run, left: left - came, again) }
            }
        }
    }

    private func send(_ connection: NWConnection, _ run: Int) {
        connection.send(content: Load.block, completion: .contentProcessed { [weak self] error in
            MainActor.assumeIsolated {
                guard let self, run == self.run, error == nil else { return }
                self.bytes += Load.block.count
                self.send(connection, run)
            }
        })
    }

    private static let size = 50_000_000
    private static let block = Data((0..<65536).map { _ in UInt8.random(in: 0...255) })
}
