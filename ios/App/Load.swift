import Foundation
import Network

/// The trial's load. The app's own traffic goes into the tunnel, so the app can make it by itself.
@MainActor
final class Load: ObservableObject {
    @Published private(set) var going = ""
    @Published private(set) var open = 0
    @Published private(set) var megabytes = 0.0
    private var connections: [NWConnection] = []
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
        connections = []; open = 0; going = ""
    }

    private func connect(_ host: String, up: Bool, reads: Bool, run: Int) {
        let connection = NWConnection(host: NWEndpoint.Host(host), port: 443, using: .tls)
        connections.append(connection)
        connection.stateUpdateHandler = { [weak self, weak connection] state in
            MainActor.assumeIsolated {
                guard let self, let connection, run == self.run else { return }
                switch state {
                case .ready:
                    self.open += 1
                    let size = 1_000_000_000
                    let words = up ? "POST /__up HTTP/1.1\r\nHost: \(host)\r\nContent-Length: \(size)\r\n\r\n" : "GET /__down?bytes=50000000 HTTP/1.1\r\nHost: \(host)\r\n\r\n"
                    connection.send(content: Data(words.utf8), completion: .contentProcessed { _ in })
                    if up { self.send(connection, run) } else if reads { self.receive(connection, run, left: 50_000_000) }
                case .failed(let error), .waiting(let error):
                    Journal.shared.write("[НАГРУЗКА] соединение: \(error)")
                    self.again(connection, host, up, reads, run)
                default: break
                }
            }
        }
        connection.start(queue: .main)
    }

    /// One that ended makes room for a new one, so the number stays.
    private func again(_ old: NWConnection, _ host: String, _ up: Bool, _ reads: Bool, _ run: Int) {
        guard let at = connections.firstIndex(where: { $0 === old }) else { return }
        connections.remove(at: at)
        if old.state == .ready { open -= 1 }
        old.stateUpdateHandler = nil
        old.cancel()
        Task {
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            if run == self.run { connect(host, up: up, reads: reads, run: run) }
        }
    }

    private func receive(_ connection: NWConnection, _ run: Int, left: Int) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, done, error in
            MainActor.assumeIsolated {
                guard let self, run == self.run else { return }
                let came = data?.count ?? 0
                self.bytes += came
                if done || error != nil || left <= came {
                    self.open -= 1
                    self.connections.removeAll { $0 === connection }
                    connection.stateUpdateHandler = nil
                    connection.cancel()
                    if case .hostPort(let host, _) = connection.endpoint { self.connect("\(host)", up: false, reads: true, run: run) }
                } else {
                    self.receive(connection, run, left: left - came)
                }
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

    private static let block = Data((0..<65536).map { _ in UInt8.random(in: 0...255) })
}
