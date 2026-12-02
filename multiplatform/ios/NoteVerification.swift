#if NOTE_VERIFY
import Foundation

@MainActor
func verifyNote(_ note: NoteModel) async {
    guard let phase = ProcessInfo.processInfo.arguments.last else { return }
    let endpoint = "http://127.0.0.1:8080/note"
    let success: Bool
    switch phase {
    case "--check-offline":
        note.insert("I", at: "0")
        success = note.text == "I" && note.status.isEmpty
    case "--check-merge", "--check-merge-all":
        let restored = note.text == "I"
        await note.sync(endpoint: endpoint)
        let expected = phase == "--check-merge-all" ? "ADI" : "DI"
        let converged = String(note.text.sorted()) == expected
        let merged = note.text
        await note.sync(endpoint: endpoint)
        success = restored && converged && note.text == merged && note.status.isEmpty
    case "--check-removal", "--check-removal-all":
        await note.sync(endpoint: endpoint)
        let expected = phase == "--check-removal-all" ? "AI" : "I"
        success = String(note.text.sorted()) == expected && note.status.isEmpty
    default:
        return
    }
    let result = success ? note.text : "Ошибка: \(note.text) \(note.status)"
    try? Data(result.utf8).write(to: URL.documentsDirectory.appending(path: phase), options: .atomic)
}
#endif
