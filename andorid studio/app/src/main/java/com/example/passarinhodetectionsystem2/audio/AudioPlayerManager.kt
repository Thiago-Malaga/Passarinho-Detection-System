package com.example.passarinhodetectionsystem2.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AudioPlayerManager {

    private var mediaPlayer: MediaPlayer? = null
    private var audioTrack: AudioTrack? = null
    private var jobTrack: Job? = null

    /**
     * Toca um arquivo .wav localizado em assets/banco/<nomeArquivo> (com fallback para outras amostras da espécie).
     */
    /**
     * Toca o áudio de referência único da espécie localizado em assets/referencias/.
     * Aceita nomes como "0_bem_te_vi.wav", "0.wav", "0_bem_te_vi.mp3", etc.
     */
    fun tocarReferenciaEspecie(
        context: Context,
        especieId: Int,
        especieNome: String,
        onStatus: (String) -> Unit
    ) {
        pararTudo()

        val arquivos = context.assets.list("referencias") ?: emptyArray()
        val escolhido = arquivos.firstOrNull { nome ->
            val base = nome.substringBeforeLast('.')
            base.equals(especieNome, ignoreCase = true) ||
                    base == especieId.toString() ||
                    base.startsWith("${especieId}_")
        }

        if (escolhido == null) {
            onStatus("Referência não encontrada em assets/referencias/ para $especieNome")
            return
        }

        try {
            val afd = context.assets.openFd("referencias/$escolhido")
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                setOnCompletionListener {
                    pararTudo()
                    onStatus("Reprodução concluída ($escolhido)")
                }
                prepare()
                start()
            }
            mediaPlayer = mp
            onStatus("Tocando referência: $escolhido")
        } catch (e: Exception) {
            pararTudo()
            onStatus("Erro ao tocar referência: ${e.message}")
        }
    }

    /**
     * Toca o FloatArray gravado em memória pelo microfone (44.100 Hz, mono).
     */
    fun tocarBufferGravado(
        scope: CoroutineScope,
        sinal: FloatArray,
        sampleRate: Int = 44100,
        onStatus: (String) -> Unit
    ) {
        pararTudo()
        if (sinal.isEmpty()) return

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 8192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = track
        track.play()
        onStatus(String.format("Tocando gravação (%.1f s)...", sinal.size.toFloat() / sampleRate))

        jobTrack = scope.launch(Dispatchers.IO) {
            try {
                var offset = 0
                val chunkSize = 4096
                while (offset < sinal.size && audioTrack != null) {
                    val count = minOf(chunkSize, sinal.size - offset)
                    val escritos = track.write(sinal, offset, count, AudioTrack.WRITE_BLOCKING)
                    if (escritos <= 0) break
                    offset += escritos
                }
            } finally {
                withContext(Dispatchers.Main) {
                    pararTudo()
                    onStatus("Reprodução da gravação concluída.")
                }
            }
        }
    }

    fun pararTudo() {
        jobTrack?.cancel()
        jobTrack = null

        try {
            audioTrack?.stop()
        } catch (_: IllegalStateException) {
        }
        audioTrack?.release()
        audioTrack = null

        try {
            if (mediaPlayer?.isPlaying == true) mediaPlayer?.stop()
        } catch (_: IllegalStateException) {
        }
        mediaPlayer?.release()
        mediaPlayer = null
    }
}