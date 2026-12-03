import Foundation
import Replicanto
import SwiftUI

@main
struct ReplicantoNoteApp: App {
    var body: some Scene {
        WindowGroup { NoteView() }
    }
}

@MainActor
final class NoteModel: ObservableObject {
    @Published private(set) var text = ""
    @Published var status = ""
    @Published private(set) var syncing = false

    private var replicaId: String?
    private var session: OfflineTextSession?
    private let directory = URL.documentsDirectory

    init() {
        do {
            let identity = directory.appending(path: "replica-id")
            let snapshot = directory.appending(path: "note.json")
            let exists = FileManager.default.fileExists(atPath: snapshot.path)
            let id: String
            if FileManager.default.fileExists(atPath: identity.path) {
                id = try String(contentsOf: identity, encoding: .utf8)
            } else {
                guard !exists else { throw NoteError.missingIdentity }
                id = UUID().uuidString
                try Data(id.utf8).write(to: identity, options: .atomic)
            }
            let saved = exists ? try String(contentsOf: snapshot, encoding: .utf8) : nil
            let restored = try OfflineTextSession(replicaId: id, saved: saved)
            replicaId = id
            session = restored
            text = restored.read()
        } catch {
            status = error.localizedDescription
        }
    }

    func insert(_ value: String, at index: String) {
        change { try $0.insert(index: Self.position(index), text: value) }
    }

    func remove(from: String, until: String) {
        change { try $0.remove(from: Self.position(from), until: Self.position(until)) }
    }

    func sync(endpoint: String) async {
        guard let session, !syncing else { return }
        guard let url = URL(string: endpoint), ["http", "https"].contains(url.scheme ?? ""), url.host != nil else {
            status = "Некорректный URL"
            return
        }
        syncing = true
        defer { syncing = false }
        do {
#if NOTE_VERIFY
            let timeout: TimeInterval = 60
#else
            let timeout: TimeInterval = 5
#endif
            var request = URLRequest(url: url, timeoutInterval: timeout)
            request.httpMethod = "PUT"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = Data(session.snapshot().utf8)
            let (body, response) = try await URLSession.shared.data(for: request)
            guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw NoteError.exchangeFailed }
            guard let remote = String(data: body, encoding: .utf8) else { throw NoteError.exchangeFailed }
            change { try $0.receive(source: remote) }
        } catch {
            status = error.localizedDescription
        }
    }

    private func change(_ edit: (OfflineTextSession) throws -> Void) {
        guard let replicaId, let session else { return }
        do {
            let candidate = try OfflineTextSession(replicaId: replicaId, saved: session.snapshot())
            try edit(candidate)
            try Data(candidate.snapshot().utf8).write(to: directory.appending(path: "note.json"), options: .atomic)
            self.session = candidate
            text = candidate.read()
            status = ""
        } catch {
            status = error.localizedDescription
        }
    }

    private static func position(_ input: String) throws -> Int32 {
        guard let value = Int32(input), value >= 0 else { throw NoteError.invalidPosition }
        return value
    }
}

private enum NoteError: LocalizedError {
    case missingIdentity, invalidPosition, exchangeFailed

    var errorDescription: String? {
        switch self {
        case .missingIdentity: "Снимок без идентификатора реплики"
        case .invalidPosition: "Введите неотрицательную позицию"
        case .exchangeFailed: "Обмен снимками не удался"
        }
    }
}

private struct NoteView: View {
    @StateObject private var note = NoteModel()
    @State private var from = "0"
    @State private var until = "0"
    @State private var insertion = ""
    @State private var endpoint = "http://127.0.0.1:8080/note"

    var body: some View {
        Form {
            Text(note.text).font(.title2).textSelection(.enabled)
            TextField("Позиция / начало", text: $from).keyboardType(.numberPad)
            TextField("Конец удаления", text: $until).keyboardType(.numberPad)
            TextField("Текст для вставки", text: $insertion)
            Button("Вставить") { note.insert(insertion, at: from) }
            Button("Удалить") { note.remove(from: from, until: until) }
            TextField("URL обмена", text: $endpoint).keyboardType(.URL).textInputAutocapitalization(.never)
            Button("Синхронизировать") { Task { await note.sync(endpoint: endpoint) } }
                .disabled(note.syncing)
            if !note.status.isEmpty { Text(note.status).foregroundStyle(.secondary) }
        }
        #if NOTE_VERIFY
        .task { await verifyNote(note) }
        #endif
    }
}
