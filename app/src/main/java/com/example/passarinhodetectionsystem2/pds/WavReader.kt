package com.example.passarinhodetectionsystem2.pds

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavReader {

    /**
     * Lê um arquivo WAV PCM 16-bit little-endian (mono ou estéreo -> converte para mono)
     * e retorna amostras normalizadas em [-1.0, 1.0], igual ao soundfile.read(..., dtype="float32").
     */
    fun lerWavMono(input: InputStream, fsEsperado: Int = 44100): FloatArray {
        val bytes = input.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        require(bytes.size >= 44) { "Arquivo WAV muito pequeno." }
        val riff = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
        buf.int // tamanho RIFF
        val wave = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
        require(riff == "RIFF" && wave == "WAVE") { "Cabeçalho RIFF/WAVE inválido." }

        var numCanais = 1
        var sampleRate = 0
        var bitsPorAmostra = 16
        var dataOffset = -1
        var dataSize = 0

        while (buf.remaining() >= 8) {
            val chunkId = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
            val chunkSize = buf.int
            if (chunkId == "fmt ") {
                val audioFormat = buf.short.toInt() and 0xFFFF
                require(audioFormat == 1) { "Apenas WAV PCM não comprimido é suportado (format=$audioFormat)." }
                numCanais = buf.short.toInt() and 0xFFFF
                sampleRate = buf.int
                buf.int // byteRate
                buf.short // blockAlign
                bitsPorAmostra = buf.short.toInt() and 0xFFFF
                if (chunkSize > 16) {
                    buf.position(buf.position() + (chunkSize - 16))
                }
            } else if (chunkId == "data") {
                dataOffset = buf.position()
                dataSize = minOf(chunkSize, buf.remaining())
                break
            } else {
                val skip = chunkSize + (chunkSize and 1)
                if (buf.remaining() < skip) break
                buf.position(buf.position() + skip)
            }
        }

        require(sampleRate == fsEsperado) { "Taxa de amostragem inválida: $sampleRate != $fsEsperado" }
        require(bitsPorAmostra == 16) { "Apenas PCM 16-bit é suportado (bits=$bitsPorAmostra)." }
        require(dataOffset >= 0) { "Chunk 'data' não encontrado no WAV." }

        buf.position(dataOffset)
        val totalFrames = dataSize / (2 * numCanais)
        val saida = FloatArray(totalFrames)
        val escala = 1.0f / 32768.0f

        for (i in 0 until totalFrames) {
            var soma = 0f
            for (c in 0 until numCanais) {
                soma += buf.short.toFloat() * escala
            }
            saida[i] = soma / numCanais
        }
        return saida
    }
}