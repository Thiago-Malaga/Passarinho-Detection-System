package com.example.passarinhodetectionsystem2.pds

import com.example.passarinhodetectionsystem2.data.ParamsDSP
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class Pico(val t: Int, val bin: Int)
data class HashOcorrencia(val hash: Int, val tAncora: Int)

data class ResultadoFingerprint(
    val espectrograma: Array<FloatArray>, // [nBins][nFrames] pós-whitening (pronto para Canvas)
    val picos: List<Pico>,
    val hashes: List<HashOcorrencia>
)

class DspCore(private val params: ParamsDSP) {

    private val nFft = params.nFft
    private val hop = params.hopLength
    private val nBins = nFft / 2 + 1

    // Tabela pré-calculada da janela de Hann periódica: 0.5 * (1 - cos(2*pi*n / N))
    private val janelaHann = DoubleArray(nFft) { n ->
        0.5 * (1.0 - cos(2.0 * PI * n / nFft))
    }

    // Tabelas pré-calculadas para FFT Radix-2 iterativa (N = 2048)
    private val bitRev = IntArray(nFft).apply {
        val bits = Integer.numberOfTrailingZeros(nFft)
        for (i in 0 until nFft) {
            this[i] = Integer.reverse(i) ushr (32 - bits)
        }
    }
    private val cosTable = DoubleArray(nFft / 2) { k -> cos(-2.0 * PI * k / nFft) }
    private val sinTable = DoubleArray(nFft / 2) { k -> sin(-2.0 * PI * k / nFft) }

    // Buffers reutilizáveis para evitar alocações durante a FFT
    private val fftRe = DoubleArray(nFft)
    private val fftIm = DoubleArray(nFft)

    /**
     * Pipeline completo: sinal mono -> filtro biquad -> STFT -> whitening -> picos -> hashes.
     */
    fun extrairFingerprint(sinal: FloatArray): ResultadoFingerprint {
        val filtrado = aplicarFiltroCausal(sinal)
        val specBruto = calcularEspectrograma(filtrado)
        val specNorm = normalizarEspectrograma(specBruto)
        val picos = extrairPicos(specNorm)
        val hashes = gerarHashes(picos)
        return ResultadoFingerprint(specNorm, picos, hashes)
    }

    /**
     * 1. Filtro IIR Butterworth ordem 4 (4 seções biquad em Forma Direta II Transposta).
     * Equivalente exato a scipy.signal.sosfilt(sos, sinal).
     */
    fun aplicarFiltroCausal(sinal: FloatArray): FloatArray {
        val n = sinal.size
        val y = FloatArray(n)
        // Copia entrada em DoubleArray para cascatear as 4 seções em Float64
        val buf = DoubleArray(n) { sinal[it].toDouble() }

        for (sec in params.sos) {
            val b0 = sec[0]; val b1 = sec[1]; val b2 = sec[2]
            // sec[3] (a0) é sempre 1.0 no scipy.signal.butter(..., output='sos')
            val a1 = sec[4]; val a2 = sec[5]

            var z1 = 0.0
            var z2 = 0.0
            for (i in 0 until n) {
                val x = buf[i]
                val out = b0 * x + z1
                z1 = b1 * x - a1 * out + z2
                z2 = b2 * x - a2 * out
                buf[i] = out
            }
        }

        for (i in 0 until n) {
            y[i] = buf[i].toFloat()
        }
        return y
    }

    /**
     * 2. STFT com FFT Radix-2 in-place e compressão logarítmica ln(1 + |X[k,t]|).
     * Retorna matriz [nBins][nFrames] idêntica ao shape (n_bins, n_frames) do Python.
     */
    fun calcularEspectrograma(sinalFiltrado: FloatArray): Array<FloatArray> {
        if (sinalFiltrado.size < nFft) {
            return Array(nBins) { FloatArray(0) }
        }
        val nFrames = (sinalFiltrado.size - nFft) / hop + 1
        val spec = Array(nBins) { FloatArray(nFrames) }

        for (t in 0 until nFrames) {
            val offset = t * hop
            for (n in 0 until nFft) {
                fftRe[n] = sinalFiltrado[offset + n].toDouble() * janelaHann[n]
                fftIm[n] = 0.0
            }
            fftRadix2(fftRe, fftIm)

            for (k in 0 until nBins) {
                val mag = hypot(fftRe[k], fftIm[k])
                spec[k][t] = ln1p(mag).toFloat()
            }
        }
        return spec
    }

    /**
     * FFT Radix-2 Cooley-Tukey iterativa in-place (N potência de 2).
     */
    private fun fftRadix2(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until nFft) {
            val j = bitRev[i]
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        var len = 2
        while (len <= nFft) {
            val half = len ushr 1
            val step = nFft / len
            var i = 0
            while (i < nFft) {
                var k = 0
                for (j in 0 until half) {
                    val wr = cosTable[k]
                    val wi = sinTable[k]
                    val idx1 = i + j
                    val idx2 = idx1 + half

                    val tr = wr * re[idx2] - wi * im[idx2]
                    val ti = wr * im[idx2] + wi * re[idx2]

                    re[idx2] = re[idx1] - tr
                    im[idx2] = im[idx1] - ti
                    re[idx1] += tr
                    im[idx1] += ti
                    k += step
                }
                i += len
            }
            len = len shl 1
        }
    }

    /**
     * 3. Whitening espectral: subtrai a mediana temporal de cada bin e aplica max(..., 0).
     */
    fun normalizarEspectrograma(spec: Array<FloatArray>): Array<FloatArray> {
        val nFrames = if (spec.isNotEmpty()) spec[0].size else 0
        if (!params.usarWhitening || nFrames == 0) return spec

        val out = Array(nBins) { FloatArray(nFrames) }
        val temp = FloatArray(nFrames)
        val mid = nFrames / 2

        for (k in 0 until nBins) {
            val linha = spec[k]
            System.arraycopy(linha, 0, temp, 0, nFrames)
            temp.sort()
            val piso = if (nFrames % 2 == 1) {
                temp[mid]
            } else {
                (temp[mid - 1] + temp[mid]) * 0.5f
            }

            val destino = out[k]
            for (t in 0 until nFrames) {
                val v = linha[t] - piso
                destino[t] = if (v > 0f) v else 0f
            }
        }
        return out
    }

    /**
     * 4. Constelação de picos: VAD por energia de pico, limiar adaptativo por frame,
     * máximo local (2*vizFreq+1) x (2*vizTempo+1) e top maxPicosFrame por frame.
     */
    fun extrairPicos(spec: Array<FloatArray>): List<Pico> {
        val nFrames = if (spec.isNotEmpty()) spec[0].size else 0
        if (nFrames == 0) return emptyList()

        val bMin = max(1, params.binMin)
        val bMax = min(nBins - 2, params.binMax)
        val nBanda = bMax - bMin + 1
        if (nBanda <= 0) return emptyList()

        // picoFrame[t] = max_k banda[k, t] e limiarFrame[t] = fator * mean_k(banda[k, t]) + piso
        val picoFrame = DoubleArray(nFrames)
        val limiarFrame = DoubleArray(nFrames)

        for (t in 0 until nFrames) {
            var maxVal = Double.NEGATIVE_INFINITY
            var soma = 0.0
            for (b in bMin..bMax) {
                val v = spec[b][t].toDouble()
                if (v > maxVal) maxVal = v
                soma += v
            }
            picoFrame[t] = maxVal
            limiarFrame[t] = params.fatorLimiar * (soma / nBanda) + params.pisoEnergia
        }

        // Estatísticas de atividade (VAD): média e desvio padrão populacional (ddof=0 do NumPy)
        val mediaPicos = picoFrame.average()
        var varPicos = 0.0
        for (t in 0 until nFrames) {
            val d = picoFrame[t] - mediaPicos
            varPicos += d * d
        }
        val stdPicos = sqrt(varPicos / nFrames)
        val limiarAtividade = mediaPicos + params.kAtividade * stdPicos

        val picos = ArrayList<Pico>()
        val candidatos = ArrayList<Pair<Int, Float>>() // (binRelativo, valor)

        for (t in 0 until nFrames) {
            if (picoFrame[t] < limiarAtividade) continue
            val limT = limiarFrame[t]
            candidatos.clear()

            val tIni = max(0, t - params.vizTempo)
            val tFim = min(nFrames - 1, t + params.vizTempo)

            for (b in bMin..bMax) {
                val valAtual = spec[b][t]
                if (valAtual < limT) continue

                val bIni = max(bMin, b - params.vizFreq)
                val bFim = min(bMax, b + params.vizFreq)

                var ehMaxLocal = true
                loopViz@ for (nb in bIni..bFim) {
                    val linhaNb = spec[nb]
                    for (nt in tIni..tFim) {
                        if (linhaNb[nt] > valAtual) {
                            ehMaxLocal = false
                            break@loopViz
                        }
                    }
                }

                if (ehMaxLocal) {
                    candidatos.add((b - bMin) to valAtual)
                }
            }

            if (candidatos.isNotEmpty()) {
                // Ordena: maior valor primeiro; empate -> menor índice de bin
                candidatos.sortWith(compareBy({ -it.second }, { it.first }))
                val limite = min(params.maxPicosFrame, candidatos.size)
                for (i in 0 until limite) {
                    picos.add(Pico(t = t, bin = candidatos[i].first + bMin))
                }
            }
        }
        return picos
    }

    /**
     * 5. Pareamento âncora-alvo e empacotamento em 25 bits úteis:
     * [f1_q: 9 bits] | [df_q: 9 bits] | [dt_q: 7 bits].
     */
    fun gerarHashes(picos: List<Pico>): List<HashOcorrencia> {
        val hashes = ArrayList<HashOcorrencia>()
        val n = picos.size

        for (i in 0 until n) {
            val (t1, f1) = picos[i]
            var pareados = 0
            for (j in (i + 1) until n) {
                val (t2, f2) = picos[j]
                val dt = t2 - t1
                if (dt < params.dtMin) continue
                if (dt > params.dtMax) break

                if (abs(f2 - f1) <= params.dfMax) {
                    val f1Q = f1 / params.qFreq
                    val dfQ = (f2 - f1 + params.dfMax) / params.qDf
                    val dtQ = dt / params.qTempo
                    val h = empacotarCampos(f1Q, dfQ, dtQ)
                    hashes.add(HashOcorrencia(hash = h, tAncora = t1))
                    pareados++
                    if (pareados >= params.fanOut) break
                }
            }
        }
        return hashes
    }

    companion object {
        fun empacotarCampos(f1Q: Int, dfQ: Int, dtQ: Int): Int {
            return ((f1Q and 0x1FF) shl 16) or ((dfQ and 0x1FF) shl 7) or (dtQ and 0x7F)
        }

        fun desempacotarHash(h: Int): Triple<Int, Int, Int> {
            val f1Q = (h ushr 16) and 0x1FF
            val dfQ = (h ushr 7) and 0x1FF
            val dtQ = h and 0x7F
            return Triple(f1Q, dfQ, dtQ)
        }
    }
}