import SwiftUI

@main
struct MemoryCheckApp: App {
    @StateObject private var check = Check()
    var body: some Scene {
        WindowGroup { CheckScreen().environmentObject(check).onOpenURL { check.place = $0.absoluteString } }
    }
}

struct CheckScreen: View {
    @EnvironmentObject private var check: Check
    @State private var sharing = false

    private var number: Int { check.turn % Check.counts.count + 1 }

    private var next: String {
        guard case .done(true) = check.state else {
            return "Tap Share Results. To try this run again, close the app in the app switcher and open it."
        }
        return number < Check.counts.count
            ? "Now close this app: swipe it up in the app switcher. Then open it again for the next run."
            : "That was the last run. Tap Share Results."
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    switch check.state {
                    case .waiting:
                        if Check.Place(check.place) == nil {
                            Text("Point the iPhone's Camera at the QR code, then tap the yellow label.")
                            TextField("csqttcheck://…", text: $check.place)
                                .font(.footnote.monospaced()).autocorrectionDisabled().textInputAutocapitalization(.never)
                        } else {
                            Text("Ready. A run takes about 5 minutes. Leave this screen open.")
                            Button("Start") { check.begin() }.font(.headline)
                        }
                    case .going:
                        HStack {
                            ProgressView()
                            Text(check.step).padding(.leading, 8)
                        }
                    case .done(let right):
                        Text(right ? "Done" : "Done, with trouble").font(.headline)
                        Text(next)
                    }
                }
                if !check.rows.isEmpty {
                    Section {
                        ForEach(Array(check.rows.enumerated()), id: \.offset) { Text($0.element).font(.footnote.monospacedDigit()) }
                    }
                }
                if check.state != .going, FileManager.default.fileExists(atPath: Check.report.path) {
                    Section { Button("Share Results") { sharing = true } }
                }
            }
            .navigationTitle("Run \(number) of \(Check.counts.count)")
            .onAppear { if UserDefaults.standard.bool(forKey: "start") { check.begin() } }  // simulator.sh's: -start YES
        }
        .sheet(isPresented: $sharing) { ShareSheet(files: [Check.report]) }
    }
}
