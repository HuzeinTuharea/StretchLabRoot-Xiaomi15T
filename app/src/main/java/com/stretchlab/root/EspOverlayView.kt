package com.stretchlab.root

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

class EspOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile
    private var frameData: FloatArray? = null

    @Volatile
    var espEnabled: Boolean = false
    @Volatile
    var drawBox: Boolean = true
    @Volatile
    var drawLine: Boolean = true
    @Volatile
    var drawHealth: Boolean = true
    @Volatile
    var drawDist: Boolean = true
    @Volatile
    var showDebugStatus: Boolean = true

    private val density = resources.displayMetrics.density

    private val playerBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 255, 59, 48)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val botBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 0, 229, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }

    private val hpBgPaint = Paint().apply {
        color = Color.argb(180, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val hpFgPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10.5f * density
        textAlign = Paint.Align.CENTER
        setShadowLayer(2f * density, 0f, 0f, Color.BLACK)
    }

    private val statusBgPaint = Paint().apply {
        color = Color.argb(165, 15, 17, 23)
        style = Paint.Style.FILL
    }

    private val statusTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 226, 232, 240)
        textSize = 10f * density
        textAlign = Paint.Align.LEFT
    }

    private val projTmp = FloatArray(3)

    fun updateFrame(data: FloatArray?) {
        frameData = data
        postInvalidate()
    }

    fun clear() {
        frameData = null
        postInvalidate()
    }

    private fun worldToScreen(
        m: FloatArray,
        wx: Float,
        wy: Float,
        wz: Float,
        w: Float,
        h: Float,
        out: FloatArray
    ): Boolean {
        val screenW = m[3] * wx + m[7] * wy + m[11] * wz + m[15]
        if (screenW < 1.0f) return false
        val invW = 1.0f / screenW
        val ndcX = (m[0] * wx + m[4] * wy + m[8] * wz + m[12]) * invW
        val ndcY = (m[1] * wx + m[5] * wy + m[9] * wz + m[13]) * invW
        out[0] = (w * 0.5f) + (ndcX * w * 0.5f)
        out[1] = (h * 0.5f) - (ndcY * h * 0.5f)
        out[2] = screenW
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!espEnabled) return

        val data = frameData ?: return
        if (data.size < 20) return

        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        val status = data[16]
        val scannedActors = data[17].toInt()
        val enemyCount = data[18].toInt()

        if (showDebugStatus) {
            val statusStr = when (status) {
                EspMemoryReader.STATUS_OK -> "ESP AKTIF | Musuh: $enemyCount (Scan: $scannedActors)"
                EspMemoryReader.STATUS_NO_PID -> "ESP: Menunggu proses game..."
                EspMemoryReader.STATUS_NO_LIBUE4 -> "ESP: libUE4.so belum termuat"
                EspMemoryReader.STATUS_MEM_DENIED -> "ESP: Akses /proc/mem ditolak"
                EspMemoryReader.STATUS_BAD_MATRIX -> "ESP: Offset ViewWorld/Matrix salah"
                else -> "ESP: Offset GWorld/Actors belum cocok"
            }
            val pad = 6f * density
            val tw = statusTextPaint.measureText(statusStr)
            canvas.drawRoundRect(
                10f * density,
                6f * density,
                10f * density + tw + pad * 2f,
                24f * density,
                4f * density,
                4f * density,
                statusBgPaint
            )
            canvas.drawText(statusStr, 10f * density + pad, 18.5f * density, statusTextPaint)
        }

        if (status != EspMemoryReader.STATUS_OK || enemyCount <= 0) return

        val topCenterX = vw * 0.5f
        val barWidth = 3f * density
        val maxEntries = ((data.size - 20) / 6).coerceAtMost(enemyCount)

        for (i in 0 until maxEntries) {
            val idx = 20 + i * 6
            val wx = data[idx]
            val wy = data[idx + 1]
            val wz = data[idx + 2]
            val hp = data[idx + 3]
            val maxHp = data[idx + 4].coerceAtLeast(1f)
            val isBot = data[idx + 5] > 0.5f

            if (!worldToScreen(data, wx, wy, wz + 75f, vw, vh, projTmp)) continue
            val headX = projTmp[0]
            val headY = projTmp[1]
            val depthCm = projTmp[2]

            // Skip diri sendiri (jarak < 1.8m dari kamera)
            if (depthCm < 180f || depthCm > 60000f) continue

            if (!worldToScreen(data, wx, wy, wz - 85f, vw, vh, projTmp)) continue
            val footY = projTmp[1]

            val boxH = (footY - headY).coerceIn(10f * density, vh * 0.85f)
            val boxW = boxH * 0.52f
            val left = headX - boxW * 0.5f
            val right = headX + boxW * 0.5f
            val top = headY
            val bottom = headY + boxH

            if (right < -50f || left > vw + 50f || bottom < -50f || top > vh + 50f) continue

            if (drawLine) {
                canvas.drawLine(topCenterX, 0f, headX, top, linePaint)
            }

            if (drawBox) {
                canvas.drawRect(left, top, right, bottom, if (isBot) botBoxPaint else playerBoxPaint)
            }

            if (drawHealth) {
                val ratio = (hp / maxHp).coerceIn(0f, 1f)
                val barLeft = left - barWidth - 2f * density
                val barRight = left - 2f * density
                canvas.drawRect(barLeft, top, barRight, bottom, hpBgPaint)
                hpFgPaint.color = when {
                    ratio > 0.6f -> Color.rgb(74, 222, 128)
                    ratio > 0.3f -> Color.rgb(250, 204, 21)
                    else -> Color.rgb(248, 113, 113)
                }
                val filledTop = bottom - (boxH * ratio)
                canvas.drawRect(barLeft, filledTop, barRight, bottom, hpFgPaint)
            }

            if (drawDist) {
                val distM = (depthCm / 100f).toInt()
                val label = if (isBot) "[BOT] ${distM}m" else "${distM}m"
                canvas.drawText(label, headX, top - 4f * density, textPaint)
            }
        }
    }
}
