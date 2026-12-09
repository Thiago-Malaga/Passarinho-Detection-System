package com.example.passarinhodetectionsystem2.ui


import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import com.example.passarinhodetectionsystem2.pds.Pico
import kotlin.math.max
import kotlin.math.min

class SpectrogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private var picosNorm: List<Pair<Float, Float>> = emptyList() // (xNorm 0..1, yNorm 0..1)
    private val dstRect = Rect()

    private val paintBitmap = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paintPico = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.CYAN
        style = Paint.Style.FILL
    }
    private val paintTexto = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GRAY
        textSize = 36f
        textAlign = Paint.Align.CENTER
    }

    /**
     * Atualiza o espectrograma (exibindo apenas binMin..binMax) e os picos da constelação.
     */
    fun atualizar(spec: Array<FloatArray>, picos: List<Pico>, binMin: Int, binMax: Int) {
        val nFrames = if (spec.isNotEmpty()) spec[0].size else 0
        val nBanda = binMax - binMin + 1
        if (nFrames <= 0 || nBanda <= 0) {
            bitmap = null
            picosNorm = emptyList()
            invalidate()
            return
        }

        // Encontra máximo na banda para normalizar a escala de cor (com piso mínimo para não amplificar silêncio)
        var maxVal = 0.5f
        for (b in binMin..binMax) {
            val linha = spec[b]
            for (t in 0 until nFrames) {
                val v = linha[t]
                if (v > maxVal) maxVal = v
            }
        }
        val invMax = 1.0f / maxVal

        // Constrói matriz de pixels (largura = nFrames, altura = nBanda, eixo Y invertido: graves embaixo)
        val pixels = IntArray(nFrames * nBanda)
        for (row in 0 until nBanda) {
            val bin = binMax - row
            val linha = spec[bin]
            val rowOffset = row * nFrames
            for (t in 0 until nFrames) {
                val norm = min(1f, max(0f, linha[t] * invMax))
                pixels[rowOffset + t] = mapaCorTermico(norm)
            }
        }

        val bmp = Bitmap.createBitmap(nFrames, nBanda, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, nFrames, 0, 0, nFrames, nBanda)
        bitmap = bmp

        // Coordenadas normalizadas dos picos para desenhar círculos nítidos na resolução da tela
        val denomT = max(1f, nFrames.toFloat())
        val denomB = max(1f, nBanda.toFloat())
        picosNorm = picos.map { p ->
            val x = (p.t + 0.5f) / denomT
            val y = ((binMax - p.bin) + 0.5f) / denomB
            x to y
        }

        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap
        if (bmp == null) {
            canvas.drawText(
                "Espectrograma (1,0 – 8,5 kHz) + Constelação",
                width * 0.5f,
                height * 0.5f,
                paintTexto
            )
            return
        }

        dstRect.set(0, 0, width, height)
        canvas.drawBitmap(bmp, null, dstRect, paintBitmap)

        val raio = max(3.5f, min(width, height) * 0.006f)
        for ((xn, yn) in picosNorm) {
            canvas.drawCircle(xn * width, yn * height, raio, paintPico)
        }
    }

    /** Mapa de cor estilo Inferno (preto -> roxo -> laranja -> amarelo claro). */
    private fun mapaCorTermico(v: Float): Int {
        val r: Int
        val g: Int
        val b: Int
        when {
            v < 0.25f -> {
                val t = v / 0.25f
                r = (20 + t * 80).toInt()
                g = (12 + t * 10).toInt()
                b = (30 + t * 110).toInt()
            }
            v < 0.55f -> {
                val t = (v - 0.25f) / 0.30f
                r = (100 + t * 135).toInt()
                g = (22 + t * 55).toInt()
                b = (140 - t * 95).toInt()
            }
            v < 0.85f -> {
                val t = (v - 0.55f) / 0.30f
                r = (235 + t * 20).toInt()
                g = (77 + t * 135).toInt()
                b = (45 - t * 25).toInt()
            }
            else -> {
                val t = (v - 0.85f) / 0.15f
                r = 255
                g = (212 + t * 43).toInt()
                b = (20 + t * 190).toInt()
            }
        }
        return Color.rgb(r, g, b)
    }
}