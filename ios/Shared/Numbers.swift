import Foundation

/// What iOS counts of this process.
struct Numbers {
    var footprint = 0, most = 0, left = 0
    var files = 0, tcp = 0, threads = 0

    static func now(files: Bool = true) -> Numbers {
        var numbers = Numbers()
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<natural_t>.size)
        let got = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) { task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count) }
        }
        if got == KERN_SUCCESS {
            numbers.footprint = Int(info.phys_footprint)
            numbers.most = Int(info.ledger_phys_footprint_peak)
        }
        numbers.left = Int(os_proc_available_memory())
        guard files else { return numbers }
        for file in 0..<min(fileLimit, 4096) where fcntl(Int32(file), F_GETFD) != -1 {
            numbers.files += 1
            var kind: Int32 = 0, size = socklen_t(4)
            if getsockopt(Int32(file), SOL_SOCKET, SO_TYPE, &kind, &size) == 0, kind == SOCK_STREAM {
                var peer = sockaddr_storage(), length = socklen_t(MemoryLayout<sockaddr_storage>.size)
                let connected = withUnsafeMutablePointer(to: &peer) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getpeername(Int32(file), $0, &length) }
                }
                if connected == 0, peer.ss_family == UInt8(AF_INET) || peer.ss_family == UInt8(AF_INET6) { numbers.tcp += 1 }
            }
        }
        var list: thread_act_array_t?, threads: mach_msg_type_number_t = 0
        if task_threads(mach_task_self_, &list, &threads) == KERN_SUCCESS, let list {
            numbers.threads = Int(threads)
            for i in 0..<Int(threads) { mach_port_deallocate(mach_task_self_, list[i]) }
            vm_deallocate(mach_task_self_, vm_address_t(UInt(bitPattern: list)), vm_size_t(Int(threads) * MemoryLayout<thread_act_t>.stride))
        }
        return numbers
    }

    /// How many files iOS lets this process open now.
    static var fileLimit: Int {
        var limit = rlimit()
        return getrlimit(RLIMIT_NOFILE, &limit) == 0 ? Int(min(limit.rlim_cur, 1 << 20)) : -1
    }

    static func mb(_ bytes: Int) -> String { String(format: "%.1f", Double(bytes) / 1048576) }
}

func randomHex(_ bytes: Int) -> String { (0..<bytes).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined() }
