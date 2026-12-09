package com.example.passarinhodetectionsystem2

import com.example.passarinhodetectionsystem2.data.AssetLoader
import com.example.passarinhodetectionsystem2.data.BancoAves
import com.example.passarinhodetectionsystem2.pds.BirdMatcher
import com.example.passarinhodetectionsystem2.pds.DspCore
import com.example.passarinhodetectionsystem2.pds.WavReader
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class ParidadeDspTest {

    // Ajuste o caminho abaixo para apontar para a pasta dataset/teste do seu projeto Python
    private val pastaTestePython = File("C:/Users/tmala/OneDrive/Área de Trabalho/Projeto Final PDS/dataset/teste")

    @Test
    fun validarParidadeComPython() {
        val assetsDir = File("src/main/assets")
        val params = AssetLoader.parseParams(File(assetsDir, "params.json").readText(Charsets.UTF_8))
        val indice = AssetLoader.parseBancoBin(File(assetsDir, "banco_aves.bin").readBytes())
        val banco = BancoAves(params, indice)

        val dsp = DspCore(params)
        val matcher = BirdMatcher(banco)

        val nomeParaId = params.especies.entries.associate { (id, nome) -> nome to id }
        var total = 0
        var top1 = 0
        var top3 = 0

        println("Arquivo                  | Real | Pred | Top-3 IDs | Margem | Evid. | Picos | Hashes")
        println("---------------------------------------------------------------------------------------")

        pastaTestePython.listFiles()?.sortedBy { it.name }?.forEach { dirEspecie ->
            val realId = nomeParaId[dirEspecie.name] ?: return@forEach
            dirEspecie.listFiles { f -> f.extension.equals("wav", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?.forEach { wavFile ->
                    val sinal = wavFile.inputStream().use { WavReader.lerWavMono(it, params.fs) }
                    val fp = dsp.extrairFingerprint(sinal)
                    val res = matcher.identificar(fp.hashes, rejeitar = true)

                    val idsTop3 = res.ranking.take(3).map { it.especieId }
                    if (res.predId == realId) top1++
                    if (realId in idsTop3) top3++
                    total++

                    println(
                        String.format(
                            Locale.US,
                            "%-24s | %4d | %4s | %-9s | %6.3f | %5.2f | %5d | %6d",
                            wavFile.name.take(24),
                            realId,
                            res.predId?.toString() ?: "REJ",
                            idsTop3.joinToString(">"),
                            res.margem,
                            res.evidencia,
                            fp.picos.size,
                            fp.hashes.size
                        )
                    )
                }
        }

        println("---------------------------------------------------------------------------------------")
        println(String.format(Locale.US, "KOTLIN -> Top-1: %d/%d (%.1f%%) | Top-3: %d/%d (%.1f%%)",
            top1, total, 100.0 * top1 / total, top3, total, 100.0 * top3 / total))

        assertTrue("Nenhum arquivo de teste encontrado.", total > 0)
        assertTrue("Top-3 ($top3) não pode ser menor que Top-1 ($top1).", top3 >= top1)
    }
}