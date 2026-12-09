package com.example.passarinhodetectionsystem2.pds

import com.example.passarinhodetectionsystem2.data.BancoAves
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

data class EspecieScore(
    val especieId: Int,
    val especieNome: String,
    val score: Double
)

data class ResultadoIdentificacao(
    val predId: Int?,                     // null se rejeitado
    val ranking: List<EspecieScore>,      // ordenado do maior score para o menor
    val evidencia: Double,
    val margem: Double
)

class BirdMatcher(private val banco: BancoAves) {

    private val params = banco.params
    private val kEspecies = params.especies.size
    private val nGravacoes = params.gravacoes.size

    private val recEsp = IntArray(nGravacoes) { params.gravacoes[it].especieId }
    private val recHashes = DoubleArray(nGravacoes) { params.gravacoes[it].numHashes.toDouble() }

    private class PesoHash(val vetorDist: DoubleArray, val peso: Double)

    // hash -> (peso * distribuicao[K], peso)
    private val vetorPesos = HashMap<Int, PesoHash>((banco.indice.size / 0.75f).toInt() + 1)

    init {
        calcularPesos()
    }

    private fun calcularPesos() {
        val nRecEsp = DoubleArray(kEspecies)
        for (esp in recEsp) {
            if (esp in 0 until kEspecies) nRecEsp[esp] += 1.0
        }
        for (i in 0 until kEspecies) {
            nRecEsp[i] = max(nRecEsp[i], 1.0)
        }

        val logK = if (kEspecies > 1) ln(kEspecies.toDouble()) else 1.0
        val df = IntArray(kEspecies)
        val f = DoubleArray(kEspecies)

        for ((h, entradas) in banco.indice) {
            df.fill(0)
            // Conta em quantas gravações DISTINTAS de cada espécie o hash aparece.
            // Como banco_aves.bin é gerado iterando rec_id em ordem crescente, entradas já vem ordenado.
            var ultimoRec = -1
            for (e in entradas) {
                val recId = (e ushr 32).toInt()
                if (recId != ultimoRec) {
                    df[recEsp[recId]]++
                    ultimoRec = recId
                }
            }

            var maxDf = 0
            var totalRecs = 0
            for (i in 0 until kEspecies) {
                if (df[i] > maxDf) maxDf = df[i]
                totalRecs += df[i]
            }

            if (maxDf < params.minRecHash) {
                vetorPesos[h] = PesoHash(DoubleArray(kEspecies), 0.0)
                continue
            }

            var somaF = 0.0
            for (i in 0 until kEspecies) {
                f[i] = df[i] / nRecEsp[i]
                somaF += f[i]
            }

            var entropia = 0.0
            for (i in 0 until kEspecies) {
                val p = f[i] / somaF
                f[i] = p
                if (p > 0.0) {
                    entropia -= p * ln(p)
                }
            }

            val info = max(0.0, 1.0 - entropia / logK)
            val n = totalRecs.toDouble()
            val peso = info * n / (n + 1.0)

            val vetor = DoubleArray(kEspecies) { i -> peso * f[i] }
            vetorPesos[h] = PesoHash(vetor, peso)
        }
    }

    private inline fun forEachVariante(h: Int, acao: (hv: Int, pv: Double) -> Unit) {
        acao(h, 1.0)
        val r = params.vizinhancaHash
        if (r == 0) return

        val (f1, df, dt) = DspCore.desempacotarHash(h)
        val pvViz = params.pesoVizinho
        for (a in -r..r) {
            val f1v = f1 + a
            if (f1v !in 0..511) continue
            for (b in -r..r) {
                val dfv = df + b
                if (dfv !in 0..511) continue
                for (c in -r..r) {
                    if (a == 0 && b == 0 && c == 0) continue
                    val dtv = dt + c
                    if (dtv !in 0..127) continue
                    acao(DspCore.empacotarCampos(f1v, dfv, dtv), pvViz)
                }
            }
        }
    }

    fun identificar(hashes: List<HashOcorrencia>, rejeitar: Boolean = true): ResultadoIdentificacao {
        if (hashes.isEmpty()) {
            return ResultadoIdentificacao(null, emptyList(), 0.0, 0.0)
        }

        // 1. Bag of hashes (presença binária dos hashes únicos da consulta)
        val unicos = HashSet<Int>(hashes.size)
        for (item in hashes) unicos.add(item.hash)
        val nQ = unicos.size

        val bag = DoubleArray(kEspecies)
        for (h in unicos) {
            forEachVariante(h) { hv, pv ->
                val reg = vetorPesos[hv]
                if (reg != null) {
                    val v = reg.vetorDist
                    for (i in 0 until kEspecies) {
                        bag[i] += pv * v[i]
                    }
                }
            }
        }

        var evidencia = 0.0
        for (i in 0 until kEspecies) {
            bag[i] /= nQ
            evidencia += bag[i]
        }

        // 2. Histograma de alinhamento temporal (rec_id, bin_offset)
        val alinh = DoubleArray(kEspecies)
        if (params.alphaAlinhamento > 0.0) {
            // Chave empacotada em Long: (recId.toLong() shl 32) or (binOffset.toLong() and 0xFFFFFFFFL)
            val votos = HashMap<Long, Double>()

            for ((h, tQ) in hashes) {
                forEachVariante(h) { hv, pv ->
                    val reg = vetorPesos[hv]
                    if (reg != null && reg.peso > 0.0) {
                        val entradas = banco.indice[hv] ?: return@forEachVariante
                        val incremento = pv * reg.peso
                        for (e in entradas) {
                            val recId = e ushr 32
                            val tDb = (e and 0xFFFFFFFFL).toInt()
                            val b = Math.floorDiv(tDb - tQ, params.qOffset)
                            val chave = (recId shl 32) or (b.toLong() and 0xFFFFFFFFL)
                            votos[chave] = (votos[chave] ?: 0.0) + incremento
                        }
                    }
                }
            }

            if (votos.isNotEmpty()) {
                val porRec = DoubleArray(nGravacoes)
                for ((chave, v) in votos) {
                    val rec = (chave ushr 32).toInt()
                    val b = chave.toInt()
                    val chaveProx = (rec.toLong() shl 32) or ((b + 1).toLong() and 0xFFFFFFFFL)
                    val v2 = v + (votos[chaveProx] ?: 0.0)
                    if (v2 > porRec[rec]) {
                        porRec[rec] = v2
                    }
                }

                for (rec in 0 until nGravacoes) {
                    val v = porRec[rec]
                    if (v > 0.0) {
                        val s = v / sqrt(max(1.0, recHashes[rec]))
                        val esp = recEsp[rec]
                        if (s > alinh[esp]) {
                            alinh[esp] = s
                        }
                    }
                }
            }
        }

        // 3. Combinação linear e ranking determinístico
        normalizarSomaUnitaria(bag)
        normalizarSomaUnitaria(alinh)

        val a = params.alphaAlinhamento
        val ranking = (0 until kEspecies).map { i ->
            val scoreFinal = (1.0 - a) * bag[i] + a * alinh[i]
            EspecieScore(
                especieId = i,
                especieNome = params.especies[i] ?: "esp_$i",
                score = scoreFinal
            )
        }.sortedWith(compareBy({ -it.score }, { it.especieId }))

        val margem = if (kEspecies > 1) ranking[0].score - ranking[1].score else ranking[0].score
        var pred: Int? = ranking[0].especieId
        if (rejeitar && (evidencia < params.minEvidenciaRejeicao || margem < params.minMargemRejeicao)) {
            pred = null
        }

        return ResultadoIdentificacao(
            predId = pred,
            ranking = ranking,
            evidencia = evidencia,
            margem = margem
        )
    }

    private fun normalizarSomaUnitaria(arr: DoubleArray) {
        var soma = 0.0
        for (v in arr) soma += v
        if (soma > 0.0) {
            for (i in arr.indices) arr[i] /= soma
        }
    }
}