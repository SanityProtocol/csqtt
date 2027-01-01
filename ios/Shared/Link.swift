import CryptoKit
import Foundation

/// A csqtt:// link, plain or sealed: what the bare app needs of it. The Android app's reader is UiUtils.kt, parseCsqttLink.
struct Link {
    var host = "", port = 0, password = "", calls = ""
    var links: [String] = []  // VK Teams' and Dion's: a guest enters those without an account

    init?(_ raw: String) {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.lowercased().hasPrefix("csqtt://") else { return nil }
        var body = String(text.dropFirst(8))
        if !Link.open(body) {
            guard let plain = Link.unsealed(body) else { return nil }
            body = plain.lowercased().hasPrefix("csqtt://") ? String(plain.dropFirst(8)) : plain
            if !Link.open(body), body.contains("host=") { body = "connect?" + body }
        }
        guard body.lowercased().hasPrefix("connect?") ? query(String(body.dropFirst(8))) : old(body) else { return nil }
        guard !host.isEmpty, !host.contains(where: \.isWhitespace), (1...65535).contains(port), !password.isEmpty else { return nil }
    }

    private static func open(_ body: String) -> Bool { body.lowercased().hasPrefix("connect?") || body.contains("@") }

    private static func unsealed(_ body: String) -> String? {
        var text = body.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/").filter { !$0.isWhitespace }
        while text.count % 4 != 0 { text += "=" }
        guard let bytes = Data(base64Encoded: text), bytes.count >= 28, let box = try? AES.GCM.SealedBox(combined: bytes) else { return nil }
        let key = SymmetricKey(data: SHA256.hash(data: Data("csqtt-chiper-key".utf8)))
        return (try? AES.GCM.open(box, using: key)).map { String(decoding: $0, as: UTF8.self) }
    }

    private mutating func query(_ query: String) -> Bool {
        var fields: [String: String] = [:]
        for part in query.split(separator: "&") {
            let pair = part.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard pair.count == 2 else { continue }
            if fields.updateValue(String(pair[1]), forKey: String(pair[0])) != nil { return false }
        }
        func value(_ name: String) -> String { fields[name]?.removingPercentEncoding ?? "" }
        guard value("v") == "2" else { return false }
        host = value("host"); port = Int(value("peer")) ?? 0; password = value("password"); calls = value("calls")
        links = ["teams", "dion"].flatMap { (fields[$0] ?? "").split(separator: "+").compactMap { String($0).removingPercentEncoding } }
            .filter { $0.hasPrefix("https://") }
        return true
    }

    /// password@host:port
    private mutating func old(_ body: String) -> Bool {
        guard let at = body.lastIndex(of: "@"), let colon = body.lastIndex(of: ":"), colon > at else { return false }
        password = String(body[..<at]).removingPercentEncoding ?? ""
        host = body[body.index(after: at)..<colon].trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        port = Int(body[body.index(after: colon)...]) ?? 0
        return true
    }

    /// The core's words without what gives the way in: the journal is handed over.
    func hidden(_ words: String) -> String {
        (links + links.compactMap { $0.split(separator: "/").last.map(String.init) } + [password]).filter { $0.count > 3 }
            .reduce(words) { $0.replacingOccurrences(of: $1, with: "…") }
    }

    /// How the core is started, and the first line it waits for. nil: the trial has no way in, for no account is in it.
    func run(address: String, streams: Int, device: String, onlyChosen: [String]) -> (arguments: [String], settings: [String: String], first: String)? {
        let byServer = calls == "server"
        guard byServer || !links.isEmpty else { return nil }
        var arguments = ["--peer", "\(address):\(port)", "-n", "\(streams)", "--exact-workers", "--listen", "127.0.0.1:0",
                         "--gen", "\(Int(Date().timeIntervalSince1970 * 1000))", "--salt", randomHex(8)]
        var settings = ["CSQTT_EVENTS": "1", "CSQTT_OWNER_CONTROLS": "1", "CSQTT_PASSWORD": password, "CSQTT_DEVICE_KEY": device,
                        "CSQTT_LOCALES": Locale.preferredLanguages.joined(separator: ",")]
        if !onlyChosen.isEmpty { arguments += ["--domain-routing", "--domain-whitelist", "--direct-domains", onlyChosen.joined(separator: ",")] }
        if byServer {
            arguments += ["--vk-hash-mode", "server", "--vk-auth-mode", "server"]
            return (arguments, settings, "TURN_LOGINS_BOOTSTRAP:")
        }
        arguments += ["--vk-hash-mode", "manual", "--vk-auth-mode", "account", "--vk-identity", "guest"]
        if !links.contains(where: { !$0.contains("dion.vc") }) { arguments += ["--provider", "dion"] }
        settings["CSQTT_VK_HASHES"] = links.joined(separator: ",")
        let bootstrap = #"{"token":"","device_id":"\#(device)"}"#
        return (arguments, settings, "VK_JS_BOOTSTRAP:" + Data(bootstrap.utf8).base64EncodedString())
    }
}
