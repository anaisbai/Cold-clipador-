package com.coldclipador

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Remuxa segmentos MP4 gravados em sequência para uma única linha do tempo.
 * Não decodifica/re-encoda: preserva os pacotes H.264/AAC originais.
 */
object Mp4SegmentMerger {
    private fun hasVideo(file: File): Boolean {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            (0 until ex.trackCount).any {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (_: Exception) {
            false
        } finally {
            try { ex.release() } catch (_: Exception) { }
        }
    }

    fun merge(segments: List<File>, destination: File) {
        // Ignora segmentos vazios ou quebrados (sem faixa de vídeo).
        val inputs = segments.filter { it.exists() && it.length() > 0L && hasVideo(it) }
        require(inputs.isNotEmpty()) { "Ainda não há vídeo válido no buffer. Espere alguns segundos e tente de novo." }
        destination.parentFile?.mkdirs()

        val first = MediaExtractor()
        var muxer: MediaMuxer? = null
        val extractors = mutableListOf<MediaExtractor>()
        try {
            first.setDataSource(inputs.first().absolutePath)
            val trackFormats = mutableListOf<MediaFormat>()
            val trackMimes = mutableListOf<String>()
            for (i in 0 until first.trackCount) {
                val format = first.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    trackFormats.add(format)
                    trackMimes.add(mime)
                }
            }
            require(trackFormats.any { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }) {
                "Os segmentos não contêm vídeo."
            }

            muxer = MediaMuxer(destination.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outputTracks = trackFormats.map { muxer.addTrack(it) }
            muxer.start()
            val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var timelineOffsetUs = 0L

            for (file in inputs) {
                val extractor = MediaExtractor()
                extractors.add(extractor)
                extractor.setDataSource(file.absolutePath)

                // A linha do tempo entre segmentos deve seguir o vídeo, não o áudio:
                // a duração AAC pode ultrapassar a do vídeo por causa de padding.
                var declaredVideoDurationUs = 0L
                var fallbackFrameUs = 33_333L
                val inputVideoTracks = mutableSetOf<Int>()
                for (trackIndex in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(trackIndex)
                    if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        inputVideoTracks.add(trackIndex)
                        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            val frameRate = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0)
                            if (frameRate > 0) fallbackFrameUs = 1_000_000L / frameRate
                        }
                        if (format.containsKey(MediaFormat.KEY_DURATION)) {
                            declaredVideoDurationUs = maxOf(
                                declaredVideoDurationUs,
                                runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
                            )
                        }
                    }
                }

                // Associa cada faixa de entrada à faixa correspondente do primeiro segmento.
                // A leitura abaixo percorre todas as faixas juntas, em ordem de PTS,
                // evitando despejar primeiro todo o vídeo e só depois todo o áudio.
                val inputToOutput = mutableMapOf<Int, Int>()
                val usedOutputTracks = mutableSetOf<Int>()
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    val outputIndex = trackMimes.indices.firstOrNull { trackMimes[it] == mime && it !in usedOutputTracks }
                        ?: continue
                    inputToOutput[i] = outputTracks[outputIndex]
                    usedOutputTracks.add(outputIndex)
                }

                inputToOutput.keys.forEach { extractor.selectTrack(it) }
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

                var lastVideoSampleTimeUs = -1L
                while (extractor.sampleTrackIndex >= 0) {
                    val inputTrack = extractor.sampleTrackIndex
                    val outputTrack = inputToOutput[inputTrack]
                    val pts = extractor.sampleTime
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    if (outputTrack != null && pts >= 0L) {
                        info.set(0, size, pts + timelineOffsetUs, extractor.sampleFlags)
                        muxer.writeSampleData(outputTrack, buffer, info)
                        if (inputTrack in inputVideoTracks) lastVideoSampleTimeUs = maxOf(lastVideoSampleTimeUs, pts)
                    }
                    if (!extractor.advance()) break
                }

                // Usa a duração real do frame (inclusive 16,6 ms em 60 FPS)
                // quando KEY_DURATION não estiver disponível.
                val observedVideoDurationUs = if (lastVideoSampleTimeUs >= 0L) lastVideoSampleTimeUs + fallbackFrameUs else 0L
                val segmentDurationUs = maxOf(declaredVideoDurationUs, observedVideoDurationUs)
                timelineOffsetUs += segmentDurationUs
            }

            muxer.stop()
            muxer.release()
            muxer = null
        } catch (error: Exception) {
            destination.delete()
            throw error
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
            extractors.forEach { try { it.release() } catch (_: Exception) { } }
            first.release()
        }
        check(destination.exists() && destination.length() > 0L) {
            "A junção dos segmentos não gerou um MP4 válido."
        }
    }
}
