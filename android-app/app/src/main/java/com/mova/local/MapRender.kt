package com.mova.local

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * 官方地图渲染（Kotlin 版），和本地服务器 web.py 的 render() 对齐。
 *
 * 为什么客户端也要有一份：云模式拿到的不是 PNG，而是官方原始帧
 * （`iotfile/getDownloadUrl` 的 9 号文件 → mapstr[0].map，zlib+base64）。
 * 官方 App 自己也是本地渲染的，所以这里按同一套配色画出来。
 *
 * 帧结构（和 web.py 一致）：
 *   raw[17:19] 栅格边长(grid)   raw[19:21] 宽   raw[21:23] 高
 *   raw[23:25] 原点x            raw[25:27] 原点y
 *   raw[27 : 27+w*h]  栅格（0=空地，1..63=房间号，129..135=墙）
 *   raw[27+w*h:]      JSON 元数据（origin/funiture_info/vw/charger）
 */
object MapRender {

    /** 官方配色（与 web.py 的 OFFICIAL 表逐项一致） */
    private fun roomColor(v: Int): Int = when (v) {
        1 -> 0xFFB8E3FF.toInt()
        3, 7 -> 0xFFABC7F8.toInt()
        4, 6 -> 0xFFF9E07D.toInt()
        5 -> 0xFFB8D98D.toInt()
        else -> 0xFFC8C8C8.toInt()
    }

    private fun i16(b: ByteArray, off: Int, signed: Boolean = false): Int {
        val v = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
        return if (signed && v >= 0x8000) v - 0x10000 else v
    }

    fun renderPng(raw: ByteArray, scale: Int = 4): ByteArray? {
        if (raw.size < 27) return null
        val grid = i16(raw, 17).let { if (it <= 0) 50 else it }
        val w = i16(raw, 19)
        val h = i16(raw, 21)
        if (w <= 0 || h <= 0 || raw.size < 27 + w * h) return null
        val ox = i16(raw, 23, signed = true)
        val oy = i16(raw, 25, signed = true)

        val W = w * scale
        val H = h * scale
        val pixels = IntArray(W * H) { Color.WHITE }

        // 1) 房间/墙：栅格逐格放大填色
        val imgOff = 27
        for (gy in 0 until h) {
            val rowBase = (h - 1 - gy) * scale   // 官方是自下而上存的，显示要翻转
            for (gx in 0 until w) {
                val v = raw[imgOff + gy * w + gx].toInt() and 0xFF
                val c = when {
                    v in 1..63 -> roomColor(v)
                    v in 129..135 -> 0xFF9F9F9F.toInt()
                    else -> continue
                }
                for (dy in 0 until scale) {
                    val row = (rowBase + dy) * W + gx * scale
                    for (dx in 0 until scale) pixels[row + dx] = c
                }
            }
        }

        // 2) 元数据：充电座 / 虚拟墙（毫米 → 栅格 → 像素）
        val info = try {
            JSONObject(String(raw, 27 + w * h, raw.size - 27 - w * h, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
        fun mm2px(mx: Double, my: Double): Pair<Float, Float> {
            val px = (mx - ox) / grid * scale
            val py = (h - 1 - (my - oy) / grid) * scale
            return px.toFloat() to py.toFloat()
        }

        if (info != null) {
            // 充电座：蓝点 + 白环
            info.optJSONArray("charger")?.let { c ->
                if (c.length() >= 2) {
                    val (cx, cy) = mm2px(c.optDouble(0), c.optDouble(1))
                    paintDisk(pixels, W, H, cx, cy, (grid / 10).coerceAtLeast(5) * scale / 2f,
                        0xFF2B6CB0.toInt())
                }
            }
            // 虚拟墙：红线
            val vw = info.optJSONObject("vw")
            vw?.optJSONArray("line")?.let { lines ->
                for (i in 0 until lines.length()) {
                    val seg = lines.optJSONArray(i) ?: continue
                    if (seg.length() < 4) continue
                    val (x1, y1) = mm2px(seg.optDouble(0), seg.optDouble(1))
                    val (x2, y2) = mm2px(seg.optDouble(2), seg.optDouble(3))
                    drawLine(pixels, W, H, x1, y1, x2, y2, 0xFFE64646.toInt(), 2)
                }
            }
        }

        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, W, 0, 0, W, H)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun paintDisk(px: IntArray, W: Int, H: Int, cx: Float, cy: Float, r: Float, color: Int) {
        val ri = r.toInt().coerceAtLeast(1)
        for (y in (cy.toInt() - ri)..(cy.toInt() + ri)) {
            if (y < 0 || y >= H) continue
            for (x in (cx.toInt() - ri)..(cx.toInt() + ri)) {
                if (x < 0 || x >= W) continue
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy <= r * r) px[y * W + x] = color
            }
        }
    }

    private fun drawLine(px: IntArray, W: Int, H: Int, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, thick: Int) {
        val steps = maxOf(Math.abs(x2 - x1), Math.abs(y2 - y1)).toInt().coerceAtLeast(1)
        for (i in 0..steps) {
            val x = (x1 + (x2 - x1) * i / steps).toInt()
            val y = (y1 + (y2 - y1) * i / steps).toInt()
            for (dy in 0 until thick) for (dx in 0 until thick) {
                val yy = y + dy
                val xx = x + dx
                if (yy in 0 until H && xx in 0 until W) px[yy * W + xx] = color
            }
        }
    }
}
