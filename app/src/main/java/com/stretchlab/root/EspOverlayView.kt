package com.stretchlab.root

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import java.util.Locale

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
    var drawLine: Boolean = false
    @Volatile
    var drawHealth: Boolean = false
    @Volatile
    var drawDist: Boolean = false
    @Volatile
    var showDebugStatus: Boolean = true

    private val density = resources.displayMetrics.density

    private val bodyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(85, 255, 230, 0)
        style = Paint.Style.FILL
    }

    private val bodyStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 255, 238, 0)
        style = Paint.Style.STROKE
        strokeWidth = 1.7f * density
    }

    private val statusBgPaint = Paint().apply {
        color = Color.argb(175, 15, 17, 23)
        style = Paint.Style.FILL
    }

    private val statusTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 255, 238, 88)
        textSize = 10f * density
        textAlign = Paint.Align.LEFT
    }

    private val projTmp = FloatArray(3)

    fun updateFrame(data: FloatArray?) {
        frameData = data
        if (isAttachedToWindow) {
            postInvalidateOnAnimation()
        } else {
            postInvalidate()
        }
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

    private fun formatMask(mask: Int): String {
        val w = if ((mask and EspMemoryReader.MASK_WORLD) != 0) "OK" else "FAIL"
        val m = if ((mask and EspMemoryReader.MASK_MATRIX) != 0) "OK" else "FAIL"
        val r = if ((mask and EspMemoryReader.MASK_ROOTLOC) != 0) "OK" else "FAIL"
        val h = if ((mask and EspMemoryReader.MASK_HEALTH) != 0) "OK" else "FAIL"
        return "W:$w M:$m R:$r H:$h"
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
        val val17 = data[17].toInt()
        val val18 = data[18].toInt()
        val val19 = data[19]

        if (showDebugStatus) {
            val statusStr = when (status) {
                EspMemoryReader.STATUS_OK -> when {
                    val19 >= 100.5f -> "ESP AKTIF | Musuh: $val18 | Tim:${(val19 - 100f).toInt()} (A:$val17)"
                    val19 >= 0.5f -> "ESP AKTIF | Musuh: $val18 | Cek Tim... (A:$val17)"
                    else -> "ESP MANUAL | Musuh: $val18"
                }
                EspMemoryReader.STATUS_NO_PID -> "ESP: Menunggu proses game..."
                EspMemoryReader.STATUS_NO_LIBUE4 -> "ESP: libUE4.so belum termuat"
                EspMemoryReader.STATUS_MEM_DENIED -> "ESP: Akses /proc/mem ditolak kernel"
                EspMemoryReader.STATUS_MEM_BLOCKED -> "ESP: Bacaan libUE4 diblokir ACE/kernel"
                EspMemoryReader.STATUS_SCANNING -> {
                    String.format(Locale.US, "ESP Scan %d%% (%.1fMB) | %s", val17, val19, formatMask(val18))
                }
                EspMemoryReader.STATUS_AUTO_FAILED -> {
                    String.format(Locale.US, "ESP Gagal (%.1fMB A:%d) | %s", val19, val18, formatMask(val17))
                }
                EspMemoryReader.STATUS_BAD_MATRIX -> "ESP: Offset ViewWorld salah"
                else -> "ESP: Offset GWorld salah"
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

        if (status != EspMemoryReader.STATUS_OK || val18 <= 0) return

        val maxEntries = ((data.size - 20) / 6).coerceAtMost(val18)

        for (i in 0 until maxEntries) {
            val idx = 20 + i * 6
            val wx = data[idx]
            val wy = data[idx + 1]
            val wz = data[idx + 2]

            if (!worldToScreen(data, wx, wy, wz + 78f, vw, vh, projTmp)) continue
            val headX = projTmp[0]
            val headY = projTmp[1]
            val depthCm = projTmp[2]

            if (depthCm < 55f || depthCm > 55000f) continue

            if (!worldToScreen(data, wx, wy, wz - 88f, vw, vh, projTmp)) continue
            val footY = projTmp[1]

            val totalH = (footY - headY).coerceIn(10f * density, vh * 0.85f)
            val bodyW = totalH * 0.42f
            val left = headX - bodyW * 0.5f
            val right = headX + bodyW * 0.5f

            if (right < -40f || left > vw + 40f || footY < -40f || headY > vh + 40f) continue

            val headRadius = (totalH * 0.11f).coerceAtLeast(2.5f * density)
            val headCy = headY + headRadius
            val torsoTop = headY + headRadius * 2.15f
            val cornerR = bodyW * 0.35f

            canvas.drawCircle(headX, headCy, headRadius, bodyFillPaint)
            canvas.drawCircle(headX, headCy, headRadius, bodyStrokePaint)

            if (footY > torsoTop + 2f) {
                canvas.drawRoundRect(left, torsoTop, right, footY, cornerR, cornerR, bodyFillPaint)
                canvas.drawRoundRect(left, torsoTop, right, footY, cornerR, cornerR, bodyStrokePaint)
            }
        }
    }
}
