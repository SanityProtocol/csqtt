import Foundation

/// The journal both the app and the extension write: two files of at most half a megabyte in the group's folder.
final class Journal {
    static let shared = Journal()
    private let queue = DispatchQueue(label: "journal")
    private let most = 512 * 1024
    private let time: DateFormatter = {
        let time = DateFormatter()
        time.locale = Locale(identifier: "en_US_POSIX"); time.dateFormat = "MM-dd HH:mm:ss"
        return time
    }()

    static var folder: URL {
        let group = Bundle.main.object(forInfoDictionaryKey: "AppGroup") as? String ?? ""
        // no group without signing: the simulator's app keeps a journal of its own
        return FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) ?? FileManager.default.temporaryDirectory
    }

    private let name = Bundle.main.bundlePath.hasSuffix(".appex") ? "tunnel" : "app"
    private var file: URL { Journal.folder.appendingPathComponent("\(name).log") }
    private var older: URL { Journal.folder.appendingPathComponent("\(name).1.log") }

    func write(_ words: String) {
        queue.async { [self] in
            autoreleasepool {
                let line = Data("\(time.string(from: Date())) \(words)\n".utf8)
                let size = (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? Int) ?? 0
                if size > most {
                    try? FileManager.default.removeItem(at: older)
                    try? FileManager.default.moveItem(at: file, to: older)
                }
                if let handle = try? FileHandle(forWritingTo: file) {
                    _ = try? handle.seekToEnd(); try? handle.write(contentsOf: line); try? handle.close()
                } else {
                    try? line.write(to: file, options: .completeFileProtectionUntilFirstUserAuthentication)
                }
            }
        }
    }

    /// Waits until everything said is in the file: the extension's process ends after it.
    func finish() { queue.sync {} }

    static var files: [URL] {
        ["tunnel.1.log", "tunnel.log", "app.1.log", "app.log"].map { folder.appendingPathComponent($0) }
            .filter { FileManager.default.fileExists(atPath: $0.path) }
    }
}
