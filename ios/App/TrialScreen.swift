import SwiftUI

/// The bare app of the trial: a link, «Подключить», the numbers, the load, the journal.
struct TrialScreen: View {
    @EnvironmentObject private var tunnel: Tunnel
    @StateObject private var load = Load()
    @AppStorage("load") private var host = "speed.cloudflare.com"
    @State private var journal: [URL]?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("csqtt://…", text: $tunnel.link, axis: .vertical)
                        .lineLimit(1...4).font(.footnote.monospaced()).autocorrectionDisabled().textInputAutocapitalization(.never)
                    if let link = tunnel.read {
                        LabeledContent("Сервер", value: "\(link.host):\(String(link.port))")
                        LabeledContent("Звонки", value: link.calls == "server" ? "с сервера" : link.links.isEmpty ? "нет без аккаунта" : "ссылок: \(link.links.count)")
                    } else if !tunnel.link.isEmpty {
                        Text("Ссылка не читается").foregroundStyle(.red)
                    }
                    LabeledContent("Потоки") {
                        Picker("Потоки", selection: $tunnel.streams) { ForEach([3, 6, 20], id: \.self) { Text("\($0)") } }
                            .pickerStyle(.segmented).fixedSize()
                    }
                    Toggle("Через туннель — только выбранные домены", isOn: $tunnel.onlyChosen)
                    if tunnel.onlyChosen { TextField("домены через запятую", text: $tunnel.chosen).textInputAutocapitalization(.never).autocorrectionDisabled() }
                } header: { Text("Подключение") }
                    .disabled(!tunnel.off)

                Section {
                    Button(action: tunnel.toggle) {
                        Text(tunnel.off ? "Подключить" : "Отключить").font(.headline).frame(maxWidth: .infinity)
                    }
                    .disabled(tunnel.off && tunnel.read == nil)
                    LabeledContent("Состояние", value: tunnel.words)
                    if !tunnel.numbers.isEmpty { Text(tunnel.numbers).font(.footnote.monospacedDigit()) }
                    if !tunnel.trouble.isEmpty { Text(tunnel.trouble).font(.footnote).foregroundStyle(.red) }
                }

                Section {
                    TextField("адрес", text: $host).textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("8 загрузок и 8 отправок") { load.begin("8 и 8", host: host, down: 8, up: 8) }
                    Button("100 соединений, 30 не читаются") { load.begin("100", host: host, down: 100, unread: 30) }
                    if !load.going.isEmpty {
                        LabeledContent("Идёт: \(load.going)", value: "открыто \(load.open), \(Int(load.megabytes)) МБ").font(.footnote)
                        Button("Остановить нагрузку", role: .destructive) { load.end() }
                    }
                } header: { Text("Нагрузка") }

                Section { Button("Поделиться журналом") { Journal.shared.finish(); journal = Journal.files } }
            }
            .navigationTitle("csqtt: проверка памяти")
            .navigationBarTitleDisplayMode(.inline)
        }
        .sheet(isPresented: Binding(get: { journal != nil }, set: { if !$0 { journal = nil } })) { ShareSheet(files: journal ?? []) }
    }
}
