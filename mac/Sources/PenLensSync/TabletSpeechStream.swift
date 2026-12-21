import AVFoundation
import Foundation
import Network
import Speech

enum PeerFrames {
    static func send(_ data: Data, binary: Bool = false, on connection: NWConnection) async throws {
        let frame = NWProtocolWebSocket.Metadata(opcode: binary ? .binary : .text)
        let context = NWConnection.ContentContext(identifier: "penbrim", metadata: [frame])
        try await withCheckedThrowingContinuation { (result: CheckedContinuation<Void, Error>) in
            connection.send(content: data, contentContext: context, isComplete: true, completion: .contentProcessed { error in
                if let error { result.resume(throwing: error) } else { result.resume() }
            })
        }
    }

    static func receive(_ connection: NWConnection) async throws -> (Data, Bool) {
        try await withCheckedThrowingContinuation { result in
            connection.receiveMessage { data, context, _, error in
                if let error { result.resume(throwing: error); return }
                let metadata = context?.protocolMetadata(definition: NWProtocolWebSocket.definition) as? NWProtocolWebSocket.Metadata
                guard let data, metadata?.opcode == .binary || metadata?.opcode == .text else {
                    result.resume(throwing: TranscriptionError.format)
                    return
                }
                result.resume(returning: (data, metadata?.opcode == .binary))
            }
        }
    }

}

@available(macOS 26, *)
enum TabletSpeechStream {
    private struct Event: Encodable {
        let kind: String
        var text: String?
        var start: Int?
        var end: Int?
    }

    private static func send(_ event: Event, on connection: NWConnection) async throws {
        let data = try JSONEncoder().encode(event)
        try await PeerFrames.send(data, on: connection)
    }

    static func serve(_ connection: NWConnection, ready: @MainActor () -> Void) async {
        defer { connection.cancel() }
        do {
            let (start, binary) = try await PeerFrames.receive(connection)
            let tag = String(decoding: start, as: UTF8.self)
            guard !binary, ["ko-KR", "en-US"].contains(tag) else { throw TranscriptionError.format }
            guard let locale = await SpeechTranscriber.supportedLocale(equivalentTo: Locale(identifier: tag)),
                  await SpeechTranscriber.installedLocales.contains(locale) else {
                try await send(Event(kind: "model"), on: connection)
                return
            }
            let transcriber = SpeechTranscriber(locale: locale, transcriptionOptions: [], reportingOptions: [.volatileResults, .fastResults], attributeOptions: [.audioTimeRange])
            let analyzer = SpeechAnalyzer(modules: [transcriber])
            guard let format = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16000, channels: 1, interleaved: false) else {
                throw TranscriptionError.unavailable
            }
            try await analyzer.prepareToAnalyze(in: format)
            let stream = AsyncThrowingStream<AnalyzerInput, Error>(unfolding: {
                let (data, binary) = try await PeerFrames.receive(connection)
                if !binary && data == Data("end".utf8) { return nil }
                guard binary, !data.isEmpty, data.count.isMultiple(of: 2),
                      let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(data.count / 2)),
                      let channel = buffer.int16ChannelData?[0] else { throw TranscriptionError.format }
                buffer.frameLength = buffer.frameCapacity
                data.copyBytes(to: UnsafeMutableRawBufferPointer(start: channel, count: data.count))
                return AnalyzerInput(buffer: buffer)
            })
            try await send(Event(kind: "ready"), on: connection)
            await ready()
            let results = Task {
                for try await result in transcriber.results {
                    let text = String(result.text.characters).trimmingCharacters(in: .whitespacesAndNewlines)
                    if text.isEmpty { continue }
                    let start = CMTimeGetSeconds(result.range.start)
                    let end = CMTimeGetSeconds(CMTimeRangeGetEnd(result.range))
                    guard start.isFinite, end.isFinite else { throw TranscriptionError.format }
                    try await send(Event(kind: result.isFinal ? "final" : "partial", text: text,
                                         start: Int(start * 1000), end: Int(end * 1000)), on: connection)
                }
            }
            do {
                if let last = try await analyzer.analyzeSequence(stream) {
                    try await analyzer.finalizeAndFinish(through: last)
                } else { await analyzer.cancelAndFinishNow() }
                try await results.value
            } catch {
                results.cancel()
                await analyzer.cancelAndFinishNow()
                throw error
            }
            try await send(Event(kind: "end"), on: connection)
        } catch {
            try? await send(Event(kind: "error"), on: connection)
        }
    }
}
