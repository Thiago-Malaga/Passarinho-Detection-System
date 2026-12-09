package com.example.passarinhodetectionsystem2.data

import android.content.Context
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class GravacaoMeta(
    val recId: Int,
    val especieId: Int,
    val especieNome: String,
    val arquivo: String,
    val numPicos: Int,
    val numHashes: Int
)

data class ParamsDSP(
    val fs: Int,
    val nFft: Int,
    val hopLength: Int,
    val fLow: Double,
    val fHigh: Double,
    val filterOrder: Int,
    val usarWhitening: Boolean,
    val kAtividade: Double,
    val vizTempo: Int,
    val vizFreq: Int,
    val fatorLimiar: Double,
    val pisoEnergia: Double,
    val maxPicosFrame: Int,
    val fanOut: Int,
    val dtMin: Int,
    val dtMax: Int,
    val dfMax: Int,
    val qFreq: Int,
    val qDf: Int,
    val qTempo: Int,
    val minRecHash: Int,
    val vizinhancaHash: Int,
    val pesoVizinho: Double,
    val alphaAlinhamento: Double,
    val qOffset: Int,
    val minEvidenciaRejeicao: Double,
    val minMargemRejeicao: Double,
    val versaoHash: Int,
    val binMin: Int,
    val binMax: Int,
    val sos: Array<DoubleArray>,             // [4][6] em Float64 para estabilidade IIR
    val especies: Map<Int, String>,          // especie_id -> nome
    val gravacoes: List<GravacaoMeta>        // indexado por rec_id (0..119)
)

data class BancoAves(
    val params: ParamsDSP,
    val indice: HashMap<Int, LongArray>      // hash (25 bits) -> [(rec_id << 32) | t_ancora]
)

object AssetLoader {

    fun carregarBanco(
        context: Context,
        paramsFile: String = "params.json",
        binFile: String = "banco_aves.bin"
    ): BancoAves {
        val jsonStr = context.assets.open(paramsFile).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val params = parseParams(jsonStr)
        val binBytes = context.assets.open(binFile).use { it.readBytes() }
        val indice = parseBancoBin(binBytes)
        return BancoAves(params, indice)
    }

    fun parseParams(jsonStr: String): ParamsDSP {
        val root = JSONObject(jsonStr)

        // Matriz SOS [secoes][6]
        val sosJson = root.getJSONArray("sos")
        val sos = Array(sosJson.length()) { i ->
            val row = sosJson.getJSONArray(i)
            DoubleArray(row.length()) { j -> row.getDouble(j) }
        }

        // Mapa de espécies
        val espJson = root.getJSONObject("especies")
        val especies = mutableMapOf<Int, String>()
        for (key in espJson.keys()) {
            especies[key.toInt()] = espJson.getString(key)
        }

        // Metadados das gravações do banco
        val gravJson = root.getJSONArray("gravacoes")
        val gravacoes = ArrayList<GravacaoMeta>(gravJson.length())
        for (i in 0 until gravJson.length()) {
            val g = gravJson.getJSONObject(i)
            val espId = g.getInt("especie_id")
            gravacoes.add(
                GravacaoMeta(
                    recId = g.optInt("rec_id", i),
                    especieId = espId,
                    especieNome = g.optString("especie_nome", especies[espId] ?: ""),
                    arquivo = g.optString("arquivo", "rec_$i.wav"),
                    numPicos = g.optInt("num_picos", 0),
                    numHashes = g.getInt("num_hashes")
                )
            )
        }

        return ParamsDSP(
            fs = root.getInt("fs"),
            nFft = root.getInt("n_fft"),
            hopLength = root.getInt("hop_length"),
            fLow = root.getDouble("f_low"),
            fHigh = root.getDouble("f_high"),
            filterOrder = root.getInt("filter_order"),
            usarWhitening = root.getBoolean("usar_whitening"),
            kAtividade = root.getDouble("k_atividade"),
            vizTempo = root.getInt("viz_tempo"),
            vizFreq = root.getInt("viz_freq"),
            fatorLimiar = root.getDouble("fator_limiar"),
            pisoEnergia = root.getDouble("piso_energia"),
            maxPicosFrame = root.getInt("max_picos_frame"),
            fanOut = root.getInt("fan_out"),
            dtMin = root.getInt("dt_min"),
            dtMax = root.getInt("dt_max"),
            dfMax = root.getInt("df_max"),
            qFreq = root.getInt("q_freq"),
            qDf = root.getInt("q_df"),
            qTempo = root.getInt("q_tempo"),
            minRecHash = root.getInt("min_rec_hash"),
            vizinhancaHash = root.getInt("vizinhanca_hash"),
            pesoVizinho = root.getDouble("peso_vizinho"),
            alphaAlinhamento = root.getDouble("alpha_alinhamento"),
            qOffset = root.getInt("q_offset"),
            minEvidenciaRejeicao = root.getDouble("min_evidencia_rejeicao"),
            minMargemRejeicao = root.getDouble("min_margem_rejeicao"),
            versaoHash = root.getInt("versao_hash"),
            binMin = root.getInt("bin_min"),
            binMax = root.getInt("bin_max"),
            sos = sos,
            especies = especies,
            gravacoes = gravacoes
        )
    }

    fun parseBancoBin(bytes: ByteArray): HashMap<Int, LongArray> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // Header: Magic "AVES" (4 bytes) + num_chaves (uint32)
        val magic = ByteArray(4)
        buf.get(magic)
        val magicStr = String(magic, Charsets.US_ASCII)
        require(magicStr == "AVES") { "Header inválido em banco_aves.bin: '$magicStr'" }

        val numChaves = buf.int // uint32 cabe em Int assinado (< 2^31)
        val indice = HashMap<Int, LongArray>((numChaves / 0.75f).toInt() + 1)

        for (i in 0 until numChaves) {
            val hash = buf.int
            val count = buf.int
            val ocorrencias = LongArray(count)
            for (j in 0 until count) {
                ocorrencias[j] = buf.long
            }
            indice[hash] = ocorrencias
        }
        return indice
    }
}