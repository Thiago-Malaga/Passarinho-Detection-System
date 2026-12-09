package com.example.passarinhodetectionsystem2.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

class AudioCaptureManager(
    private val sampleRate: Int = 44100,
    private val duracaoSegundos: Int = 15
) {
    private val totalAmostrasAlvo = sampleRate * duracaoSegundos
    private var audioRecord: AudioRecord? = null
    private var jobGravacao: Job? = null

    @Volatile
    var gravando: Boolean = false
        private set

    @Volatile
    private var pararAntecipado: Boolean = false

    @SuppressLint("MissingPermission")
    fun iniciarGravacaoFixa(
        scope: CoroutineScope,
        onProgresso: (segundosDecorridos: Float, totalSegundos: Int) -> Unit,
        onConcluido: suspend (FloatArray) -> Unit,
        onErro: (Throwable) -> Unit
    ) {
        if (gravando) return
        pararAntecipado = false

        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferBytes = max(minBufBytes * 2, sampleRate) // ~0,5 s de buffer de hardware

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes
        )

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onErro(IllegalStateException("Falha ao inicializar AudioRecord em $sampleRate Hz."))
            return
        }

        audioRecord = recorder
        recorder.startRecording()
        gravando = true

        jobGravacao = scope.launch(Dispatchers.IO) {
            try {
                val amostras = FloatArray(totalAmostrasAlvo)
                val chunk = ShortArray(2048)
                val escala = 1.0f / 32768.0f
                var escritas = 0
                var ultimoUpdateProgresso = 0

                while (isActive && gravando && !pararAntecipado && escritas < totalAmostrasAlvo) {
                    val faltam = totalAmostrasAlvo - escritas
                    val aLer = min(chunk.size, faltam)
                    val lidos = recorder.read(chunk, 0, aLer)
                    if (lidos > 0) {
                        for (i in 0 until lidos) {
                            amostras[escritas + i] = chunk[i].toFloat() * escala
                        }
                        escritas += lidos

                        // Atualiza UI a cada ~0,25 s (11.025 amostras)
                        if (escritas - ultimoUpdateProgresso >= sampleRate / 4 || escritas == totalAmostrasAlvo) {
                            ultimoUpdateProgresso = escritas
                            val segs = escritas.toFloat() / sampleRate
                            withContext(Dispatchers.Main) {
                                onProgresso(segs, duracaoSegundos)
                            }
                        }
                    }
                }

                liberarHardware()

                if (escritas > 0) {
                    val sinalFinal = if (escritas == totalAmostrasAlvo) {
                        amostras
                    } else {
                        amostras.copyOf(escritas)
                    }
                    withContext(Dispatchers.Default) {
                        onConcluido(sinalFinal)
                    }
                }
            } catch (e: CancellationException) {
                liberarHardware()
            } catch (t: Throwable) {
                liberarHardware()
                withContext(Dispatchers.Main) {
                    onErro(t)
                }
            }
        }
    }

    /** Encerra a gravação antes dos 15 s e dispara a análise do trecho capturado. */
    fun finalizarAgora() {
        pararAntecipado = true
    }

    /** Cancela e descarta a gravação (ex.: ao sair da tela). */
    fun cancelar() {
        gravando = false
        jobGravacao?.cancel()
        jobGravacao = null
        liberarHardware()
    }

    private fun liberarHardware() {
        gravando = false
        try {
            audioRecord?.stop()
        } catch (_: IllegalStateException) {
        }
        audioRecord?.release()
        audioRecord = null
    }
}