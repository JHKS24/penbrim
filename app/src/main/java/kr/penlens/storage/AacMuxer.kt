package kr.penlens.storage

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kr.penlens.assist.AdtsIndex

internal object AacMuxer {
    fun write(index: AdtsIndex, from: Int, to: Int, out: File) {
        if (to <= from || index.sampleRate <= 0) throw IOException("녹음 구간이 비어 있어요.")
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, index.sampleRate, index.channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(index.audioSpecificConfig()))
            setInteger(MediaFormat.KEY_AAC_PROFILE, index.profile + 1)
        }
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = muxer.addTrack(format)
            muxer.start()
            val buffer = ByteBuffer.allocateDirect(8192)
            val info = MediaCodec.BufferInfo()
            index.payloads(from, to) { i, data ->
                buffer.clear(); buffer.put(data); buffer.flip()
                info.set(0, data.size, (i - from).toLong() * AdtsIndex.SAMPLES * 1_000_000L / index.sampleRate, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(track, buffer, info)
            }
            muxer.stop()
        } catch (e: IOException) { out.delete(); throw e }
        catch (e: RuntimeException) { out.delete(); throw IOException("녹음을 M4A로 옮기지 못했어요.", e) }
        finally { runCatching { muxer.release() } }
    }

    fun finish(stream: File, target: File): File {
        val index = AdtsIndex(stream)
        if (index.refresh() == 0) throw IOException("녹음된 소리가 없어요.")
        val parent = target.absoluteFile.parentFile ?: throw IOException()
        val temp = File(parent, ".${target.name}.part")
        try {
            write(index, 0, index.count, temp)
            synchronized(NotebookChanges.lock) {
                NotebookChanges.willChange(parent.parentFile!!.parentFile!!, parent.name, "audio/${target.name}")
                if (target.exists() || !temp.renameTo(target)) throw IOException("녹음 파일을 저장하지 못했어요.")
                NotebookChanges.changed(parent.parentFile!!.parentFile!!, parent.name, "audio/${target.name}")
            }
        } finally { temp.delete() }
        return target
    }
}
