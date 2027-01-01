import Foundation

/// The core's C calls (rust-client/ios/csqtt_core.h). One run per process: after its end the process goes too.
enum Core {
    /// An event line without its mark: "READY", "{…}".
    static var onEvent: (String, [String: Any]) -> Void = { _, _ in }
    static var onWords: (String) -> Void = { _ in }

    static func start(_ arguments: [String], settings: [String: String], packets: @escaping csqtt_packets_callback) -> Int32 {
        let line: csqtt_line_callback = { _, kind, text, length in
            // the core's own threads have no pool of Apple's: without one here what is made here would stay
            autoreleasepool {
                let words = String(decoding: UnsafeBufferPointer(start: text, count: length), as: UTF8.self)
                let mark = "__CSQTT_EVENT__|"
                guard kind == 1, words.hasPrefix(mark) else { return Core.onWords(words) }
                let parts = words.dropFirst(mark.count).split(separator: "|", maxSplits: 1)
                let body = parts.count > 1 ? try? JSONSerialization.jsonObject(with: Data(parts[1].utf8)) : nil
                Core.onEvent(parts.first.map(String.init) ?? "", body as? [String: Any] ?? [:])
            }
        }
        return texts(arguments) { arguments, count in
            texts(settings.map { "\($0)=\($1)" }) { settings, settingCount in
                csqtt_start(arguments, count, settings, settingCount, nil, line, packets)
            }
        }
    }

    @discardableResult
    static func command(_ line: String) -> Int32 { csqtt_command(line) }

    private static func texts<R>(_ items: [String], _ body: (UnsafePointer<UnsafePointer<CChar>?>?, Int) -> R) -> R {
        let copies = items.map { strdup($0) }
        defer { copies.forEach { free($0) } }
        return copies.map { UnsafePointer($0) }.withUnsafeBufferPointer { body($0.baseAddress, $0.count) }
    }

    /// "TUNCONF:10.66.66.2:1.1.1.1…": the address and the DNS the server gave.
    static func addresses(_ event: [String: Any]) -> (address: String, dns: String)? {
        guard let config = event["config"] as? String, config.hasPrefix("TUNCONF:") else { return nil }
        let fields = config.dropFirst(8).split(separator: ":", omittingEmptySubsequences: false)
        func field(_ at: Int) -> String { fields.count > at ? String(fields[at].prefix { $0.isNumber || $0 == "." }) : "" }
        return field(0).isEmpty ? nil : (field(0), field(1).isEmpty ? "1.1.1.1" : field(1))
    }
}
