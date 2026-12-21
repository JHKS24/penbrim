import Foundation

actor ReaderGate {
    static let shared = ReaderGate()
    struct Permit: Sendable { let scope: String; let background: Bool }
    struct Yield: Error {}
    @TaskLocal static var permit: Permit?
    @TaskLocal static var publishing = false
    @TaskLocal static var parallelTransfer = false
    private struct Waiter { let foreground: Bool; let resume: CheckedContinuation<Void, Never> }
    private var busy: Set<String> = []
    private var waiters: [String: [Waiter]] = [:]
    private func enter(_ scope: String, foreground: Bool) async {
        if busy.insert(scope).inserted { return }
        await withCheckedContinuation { waiters[scope, default: []].append(Waiter(foreground: foreground, resume: $0)) }
    }
    private func leave(_ scope: String) {
        guard var queue = waiters[scope], !queue.isEmpty else { busy.remove(scope); return }
        let index = queue.firstIndex { $0.foreground } ?? 0
        let next = queue.remove(at: index); waiters[scope] = queue; next.resume.resume()
    }
    static func checkpoint() async throws {
        try Task.checkCancellation()
        guard let permit, permit.background else { return }
        if parallelTransfer { return }
        if publishing { await shared.handoff(permit.scope); try Task.checkCancellation() }
        else if await shared.shouldYield(permit.scope) { throw Yield() }
    }
    private func handoff(_ scope: String) async {
        guard shouldYield(scope) else { return }
        await withCheckedContinuation { continuation in
            waiters[scope]!.insert(Waiter(foreground: false, resume: continuation), at: 0)
            leave(scope)
        }
    }
    private func shouldYield(_ scope: String) -> Bool { waiters[scope]?.contains { $0.foreground } == true }
    static func run<T: Sendable>(scope: String, background: Bool, _ body: @Sendable () async throws -> T) async throws -> T {
        if permit?.scope == scope { return try await body() }
        while true {
            await shared.enter(scope, foreground: !background)
            do {
                let result = try await $permit.withValue(Permit(scope: scope, background: background)) { try Task.checkCancellation(); return try await body() }
                await shared.leave(scope); return result
            } catch is Yield where background {
                await shared.leave(scope)
            } catch { await shared.leave(scope); throw error }
        }
    }
}
