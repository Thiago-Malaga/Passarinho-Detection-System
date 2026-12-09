package com.example.passarinhodetectionsystem2

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.passarinhodetectionsystem2.audio.AudioCaptureManager
import com.example.passarinhodetectionsystem2.audio.AudioPlayerManager
import com.example.passarinhodetectionsystem2.data.AssetLoader
import com.example.passarinhodetectionsystem2.data.BancoAves
import com.example.passarinhodetectionsystem2.databinding.ActivityMainBinding
import com.example.passarinhodetectionsystem2.pds.BirdMatcher
import com.example.passarinhodetectionsystem2.pds.DspCore
import com.example.passarinhodetectionsystem2.pds.EspecieScore
import com.example.passarinhodetectionsystem2.ui.SpectrogramView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.system.measureTimeMillis

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var spectrogramView: SpectrogramView

    private var bancoAves: BancoAves? = null
    private var dspCore: DspCore? = null
    private var matcher: BirdMatcher? = null
    private var captureManager: AudioCaptureManager? = null
    private val playerManager = AudioPlayerManager()

    private var ultimoAudioGravado: FloatArray? = null
    private var ultimoRanking: List<EspecieScore> = emptyList()

    private val pedirPermissaoMic = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { concedida ->
        if (concedida) {
            alternarMicrofone()
        } else {
            Toast.makeText(this, "Permissão de microfone necessária.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Protege o topo contra câmera punch-hole / status bar e a base contra barra de gestos
        val padLeft = binding.rootLayout.paddingLeft
        val padTop = binding.rootLayout.paddingTop
        val padRight = binding.rootLayout.paddingRight
        val padBottom = binding.rootLayout.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                padLeft + bars.left,
                padTop + bars.top,
                padRight + bars.right,
                padBottom + bars.bottom
            )
            insets
        }

        spectrogramView = SpectrogramView(this)
        binding.containerEspectrograma.addView(
            spectrogramView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        carregarAssets()

        binding.btnMicrofone.setOnClickListener {
            playerManager.pararTudo()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) {
                alternarMicrofone()
            } else {
                pedirPermissaoMic.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        binding.btnTocarGravado.setOnClickListener {
            val audio = ultimoAudioGravado ?: return@setOnClickListener
            val fs = bancoAves?.params?.fs ?: 44100
            playerManager.tocarBufferGravado(lifecycleScope, audio, fs) { status ->
                binding.tvStatus.text = status
            }
        }

        binding.btnPlayTop1.setOnClickListener { tocarReferenciaPosicao(0) }
        binding.btnPlayTop2.setOnClickListener { tocarReferenciaPosicao(1) }
        binding.btnPlayTop3.setOnClickListener { tocarReferenciaPosicao(2) }
    }

    private fun tocarReferenciaPosicao(pos: Int) {
        val item = ultimoRanking.getOrNull(pos) ?: return
        playerManager.tocarReferenciaEspecie(
            context = this,
            especieId = item.especieId,
            especieNome = item.especieNome
        ) { status ->
            binding.tvStatus.text = status
        }
    }

    private fun carregarAssets() {
        lifecycleScope.launch {
            var tempoMs = 0L
            val resultado = withContext(Dispatchers.IO) {
                runCatching {
                    var b: BancoAves? = null
                    tempoMs = measureTimeMillis {
                        b = AssetLoader.carregarBanco(this@MainActivity)
                        dspCore = DspCore(b!!.params)
                        matcher = BirdMatcher(b!!)
                    }
                    b!!
                }
            }

            resultado.onSuccess { banco ->
                bancoAves = banco
                captureManager = AudioCaptureManager(
                    sampleRate = banco.params.fs,
                    duracaoSegundos = 15
                )
                val totalOcorrencias = banco.indice.values.sumOf { it.size }
                binding.tvStatus.text =
                    "Pronto (${tempoMs} ms) | ${banco.params.especies.size} espécies | " +
                            "${banco.indice.size} hashes | $totalOcorrencias ocorr."
                binding.btnMicrofone.isEnabled = true
            }.onFailure { erro ->
                binding.tvStatus.text = "Erro ao carregar assets: ${erro.message}"
            }
        }
    }

    private fun alternarMicrofone() {
        val cap = captureManager ?: return
        if (cap.gravando) {
            binding.btnMicrofone.isEnabled = false
            binding.tvStatus.text = "Finalizando captura e processando..."
            cap.finalizarAgora()
        } else {
            binding.btnMicrofone.text = "Analisar Agora"
            binding.btnTocarGravado.isEnabled = false
            setBotoesTopEnabled(false)
            binding.tvStatus.text = "Gravando: 0.0 / 15 s..."

            cap.iniciarGravacaoFixa(
                scope = lifecycleScope,
                onProgresso = { segs, total ->
                    binding.tvStatus.text = String.format(
                        Locale.US,
                        "Gravando: %.1f / %d s...",
                        segs,
                        total
                    )
                },
                onConcluido = { sinalGravado ->
                    ultimoAudioGravado = sinalGravado
                    val duracao = sinalGravado.size / 44100f
                    withContext(Dispatchers.Main) {
                        binding.tvStatus.text = String.format(
                            Locale.US,
                            "Processando %.1f s de áudio...",
                            duracao
                        )
                    }
                    processarEExibir(
                        sinalGravado,
                        origem = String.format(Locale.US, "Mic (%.1f s)", duracao)
                    )
                    withContext(Dispatchers.Main) {
                        binding.btnMicrofone.text = "Iniciar"
                        binding.btnMicrofone.isEnabled = true
                        binding.btnTocarGravado.isEnabled = true
                        binding.tvStatus.text = String.format(
                            Locale.US,
                            "Concluído (%.1f s gravados)",
                            duracao
                        )
                    }
                },
                onErro = { erro ->
                    binding.btnMicrofone.text = "Iniciar"
                    binding.btnMicrofone.isEnabled = true
                    binding.btnTocarGravado.isEnabled = ultimoAudioGravado != null
                    binding.tvStatus.text = "Erro na gravação: ${erro.message}"
                }
            )
        }
    }

    private suspend fun processarEExibir(sinal: FloatArray, origem: String) {
        val banco = bancoAves ?: return
        val dsp = dspCore ?: return
        val m = matcher ?: return

        val t0 = SystemClock.elapsedRealtimeNanos()
        val fp = dsp.extrairFingerprint(sinal)
        val t1 = SystemClock.elapsedRealtimeNanos()
        val resultado = m.identificar(fp.hashes, rejeitar = false)
        val t2 = SystemClock.elapsedRealtimeNanos()

        val latDspMs = (t1 - t0) / 1_000_000.0
        val latMatchMs = (t2 - t1) / 1_000_000.0
        val latTotalMs = latDspMs + latMatchMs

        withContext(Dispatchers.Main) {
            ultimoRanking = resultado.ranking

            spectrogramView.atualizar(
                spec = fp.espectrograma,
                picos = fp.picos,
                binMin = banco.params.binMin,
                binMax = banco.params.binMax
            )

            val top = resultado.ranking
            binding.tvTop1.text = top.getOrNull(0)?.let {
                String.format(Locale.US, "1 - %s (%.1f%%)", formatarEspecie(it.especieNome), it.score * 100.0)
            } ?: "1 - —"
            binding.tvTop2.text = top.getOrNull(1)?.let {
                String.format(Locale.US, "2 - %s (%.1f%%)", formatarEspecie(it.especieNome), it.score * 100.0)
            } ?: "2 - —"
            binding.tvTop3.text = top.getOrNull(2)?.let {
                String.format(Locale.US, "3 - %s (%.1f%%)", formatarEspecie(it.especieNome), it.score * 100.0)
            } ?: "3 - —"

            binding.btnPlayTop1.isEnabled = top.isNotEmpty()
            binding.btnPlayTop2.isEnabled = top.size > 1
            binding.btnPlayTop3.isEnabled = top.size > 2

            binding.tvMetricas.text = String.format(
                Locale.US,
                "%s | Picos: %d | Hashes: %d | Evid: %.2f | %.1f ms",
                origem,
                fp.picos.size,
                fp.hashes.size,
                resultado.evidencia,
                latTotalMs
            )
        }
    }

    private fun setBotoesTopEnabled(ativo: Boolean) {
        binding.btnPlayTop1.isEnabled = ativo
        binding.btnPlayTop2.isEnabled = ativo
        binding.btnPlayTop3.isEnabled = ativo
    }

    private fun formatarEspecie(nomeBruto: String): String {
        val semPrefixo = nomeBruto.substringAfter("_", nomeBruto)
        return semPrefixo.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    override fun onStop() {
        super.onStop()
        playerManager.pararTudo()
        if (captureManager?.gravando == true) {
            captureManager?.cancelar()
            binding.btnMicrofone.text = "Iniciar"
            binding.btnMicrofone.isEnabled = true
        }
    }
}