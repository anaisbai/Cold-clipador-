package com.coldclipador

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Recorta a janela final de um MP4 já finalizado.
 *
 * O início é alinhado ao keyframe de vídeo anterior ao limite solicitado,
 * pois um MP4 H.264 não pode começar corretamente em qualquer frame.
 */
object Mp4ClipTrimmer {
    fun trimLastWindow(source: File, destination: File, windowUs: Long = 30_000_000L, endOffsetFromEndUs: Long = 0L) {
        require(windowUs > 0L) { "A duração do clipe precisa ser positiva." }
        require(source.exists() && source.length() > 0L) { "Arquivo de origem vazio." }
        destination.parentFile?.mkdirs()

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(source.absolutePath)
            val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: throw IllegalStateException("O arquivo não contém vídeo.")

            // A duração do clipe deve vir da faixa de vídeo. A faixa AAC pode
            // terminar alguns milissegundos depois por padding do encoder.
            val videoFormat = extractor.getTrackFormat(videoTrack)
            val durationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                runCatching { videoFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            } else 0L
            require(durationUs > 0L) { "Não foi possível identificar a duração do vídeo." }

            require(endOffsetFromEndUs >= 0L) { "O deslocamento final não pode ser negativo." }
            require(durationUs >= windowUs + endOffsetFromEndUs) {
                "O buffer ainda não contém 30 segundos completos até o instante do toque."
            }
            val requestedEndUs = (durationUs - endOffsetFromEndUs).coerceIn(1L, durationUs)
            val requestedStartUs = requestedEndUs - windowUs
            extractor.selectTrack(videoTrack)
            extractor.seekTo(requestedStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val clipStartUs = extractor.sampleTime
            extractor.unselectTrack(videoTrack)
            require(clipStartUs >= 0L) { "Não foi possível localizar o início do clipe." }

            muxer = MediaMuxer(destination.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = mutableListOf<Pair<Int, Int>>()
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    trackMap.add(index to muxer.addTrack(format))
                }
            }
            require(trackMap.any { (input, _) -> input == videoTrack }) {
                "Não foi possível preparar a faixa de vídeo."
            }
            muxer.start()

            val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            // Seleciona todas as faixas e copia as amostras em ordem temporal.
            // Isso preserva o áudio junto com o vídeo no MP4 final.
            trackMap.forEach { (inputTrack, _) -> extractor.selectTrack(inputTrack) }
            extractor.seekTo(clipStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            while (extractor.sampleTrackIndex >= 0) {
                val inputTrack = extractor.sampleTrackIndex
                val outputTrack = trackMap.firstOrNull { it.first == inputTrack }?.second
                    ?: throw IllegalStateException("Faixa sem destino durante o recorte.")
                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs >= requestedEndUs) break
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                if (sampleTimeUs >= clipStartUs) {
                    info.set(0, sampleSize, sampleTimeUs - clipStartUs, extractor.sampleFlags)
                    muxer.writeSampleData(outputTrack, buffer, info)
                }
                if (!extractor.advance()) break
            }
            muxer.stop()
            muxer.release()
            muxer = null
        } catch (error: Exception) {
            destination.delete()
            throw error
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
            extractor.release()
        }
        check(destination.exists() && destination.length() > 0L) {
            "O recorte não gerou um arquivo válido."
        }
    }
}
