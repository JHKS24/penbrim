import AVFoundation
import Foundation
import Speech

public enum MacTranscriber {
    public static func transcribe(_ url: URL, locale: Locale, progress: @escaping @Sendable (Double) -> Void) async throws -> FileTranscript {
        guard #available(macOS 26, *) else { throw TranscriptionError.unavailable }
        guard SpeechTranscriber.isAvailable else { throw TranscriptionError.unavailable }
        let requested = locale.identifier.replacingOccurrences(of: "_", with: "-")
        guard let supported = await SpeechTranscriber.supportedLocale(equivalentTo: locale),
              await SpeechTranscriber.installedLocales.contains(where: {
                  $0.identifier.replacingOccurrences(of: "_", with: "-").lowercased() == supported.identifier.replacingOccurrences(of: "_", with: "-").lowercased()
              }) else {
            throw TranscriptionError.modelMissing(requested)
        }
        let audio = try AVAudioFile(forReading: url)
        let duration = Double(audio.length) / audio.processingFormat.sampleRate
        guard duration > 0, duration.isFinite, duration <= Double(TranscriptionProtocol.maxMillis) / 1000 else { throw TranscriptionError.noSpeech }
        let transcriber = SpeechTranscriber(locale: supported, transcriptionOptions: [], reportingOptions: [], attributeOptions: [.audioTimeRange])
        let analyzer = SpeechAnalyzer(modules: [transcriber])
        return try await withTaskCancellationHandler {
            let collector = Task { () throws -> FileTranscript in
                var segments: [(start: Int, end: Int, text: String)] = []
                var count = 0
                for try await result in transcriber.results {
                    try Task.checkCancellation()
                    guard result.isFinal else { continue }
                    let text = String(result.text.characters).trimmingCharacters(in: .whitespacesAndNewlines)
                    if text.isEmpty { continue }
                    let start = CMTimeGetSeconds(result.range.start), end = CMTimeGetSeconds(CMTimeRangeGetEnd(result.range))
                    guard start.isFinite, end.isFinite, start >= 0, end >= start else { throw TranscriptionError.format }
                    count += text.utf16.count
                    guard segments.count < 20000, count <= 1_000_000, text.utf16.count <= 16000 else { throw TranscriptionError.format }
                    segments.append((Int((start * 1000).rounded()), Int((end * 1000).rounded()), text))
                    progress(min(0.99, end / duration))
                }
                guard !segments.isEmpty else { throw TranscriptionError.noSpeech }
                return FileTranscript(language: requested, segments: segments)
            }
            do {
                progress(0)
                if let end = try await analyzer.analyzeSequence(from: audio) {
                    try await analyzer.finalizeAndFinish(through: end)
                } else { await analyzer.cancelAndFinishNow() }
                let result = try await collector.value
                try Task.checkCancellation()
                progress(1)
                return result
            } catch {
                collector.cancel()
                await analyzer.cancelAndFinishNow()
                throw error
            }
        } onCancel: {
            Task { await analyzer.cancelAndFinishNow() }
        }
    }
}
