package com.mova.local

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import org.json.JSONObject

/**
 * 地图叠加层：已清扫轨迹 + 机器人实时位置。
 *
 * 坐标只来自本地服务器 `/api/rooms`：
 *   - `path` 是轨迹点数组（栅格显示坐标），
 *   - `robot.px/py` 是机器人位置（同样坐标系）。
 * 地图 PNG 是 scale=4 渲染的，所以两者乘 4 就是图片像素；再用和房间标签
 * 完全一样的 FIT_CENTER 换算贴到 View 上，保证和底图严丝合缝。
 *
 * 为什么不在服务端把机器人画进 PNG：那样每动一次就得重下整张图，
 * 而这里只是本地画两个圆点，零流量、零延迟。
 */
class MapOverlayView(ctx: Context) : View(ctx) {

    var imgW = 0f
        private set
    var imgH = 0f
        private set

    /** 与 ImageView 的内边距一致，否则图形会偏 */
    var padPx = 0

    private var trail = FloatArray(0)
    private var robotX = Float.NaN
    private var robotY = Float.NaN
    /** 房间编号（官方首页那种蓝底白字小标） */
    private var roomIds = IntArray(0)
    private var roomPts = FloatArray(0)

    private val trailPaint = Paint().apply {
        color = 0xB334A853.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isAntiAlias = true
    }
    private val haloPaint = Paint().apply {
        color = 0x66FFFFFF
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val dotPaint = Paint().apply {
        color = 0xFF34A853.toInt()
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val badgePaint = Paint().apply {
        color = 0xFF2F6FED.toInt()
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val badgeText = Paint().apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 9f * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        isAntiAlias = true
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    /** 喂一份 /api/rooms 原始响应；null 表示清空（云模式/离线） */
    fun bind(rooms: JSONObject?) {
        if (rooms == null || !rooms.optBoolean("ok", false)) {
            trail = FloatArray(0)
            robotX = Float.NaN
            robotY = Float.NaN
            roomIds = IntArray(0)
            roomPts = FloatArray(0)
            invalidate()
            return
        }
        imgW = rooms.optInt("width", 0) * 4f
        imgH = rooms.optInt("height", 0) * 4f

        val roomArr = rooms.optJSONArray("rooms")
        if (roomArr != null && roomArr.length() > 0) {
            val ids = IntArray(roomArr.length())
            val pts = FloatArray(roomArr.length() * 2)
            var n = 0
            for (i in 0 until roomArr.length()) {
                val r = roomArr.optJSONObject(i) ?: continue
                val c = r.optJSONArray("center") ?: continue
                if (c.length() < 2) continue
                ids[n] = r.optInt("id", n + 1)
                pts[n * 2] = (c.optDouble(0, 0.0) * 4.0).toFloat()
                pts[n * 2 + 1] = (c.optDouble(1, 0.0) * 4.0).toFloat()
                n++
            }
            roomIds = ids.copyOf(n)
            roomPts = pts.copyOf(n * 2)
        } else {
            roomIds = IntArray(0)
            roomPts = FloatArray(0)
        }

        val arr = rooms.optJSONArray("path")
        if (arr != null && arr.length() > 1) {
            val out = FloatArray(arr.length() * 2)
            for (i in 0 until arr.length()) {
                val p = arr.optJSONArray(i) ?: continue
                out[i * 2] = (p.optDouble(0, 0.0) * 4.0).toFloat()
                out[i * 2 + 1] = (p.optDouble(1, 0.0) * 4.0).toFloat()
            }
            trail = out
        } else {
            trail = FloatArray(0)
        }

        val r = rooms.optJSONObject("robot")
        if (r != null) {
            robotX = (r.optDouble("px", Double.NaN) * 4.0).toFloat()
            robotY = (r.optDouble("py", Double.NaN) * 4.0).toFloat()
        } else {
            robotX = Float.NaN
            robotY = Float.NaN
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (imgW <= 0f || imgH <= 0f) return
        val vw = (width - padPx * 2).toFloat()
        val vh = (height - padPx * 2).toFloat()
        if (vw <= 0f || vh <= 0f) return

        // 与 ImageView 的 CENTER_CROP 等价：取较大比例，居中裁切
        val scale = maxOf(vw / imgW, vh / imgH)
        val dx = padPx + (vw - imgW * scale) / 2f
        val dy = padPx + (vh - imgH * scale) / 2f
        fun sx(x: Float) = dx + x * scale
        fun sy(y: Float) = dy + y * scale

        // 房间编号：官方首页线索，扫图时一眼知道哪个房间是几号
        for (i in roomIds.indices) {
            val x = sx(roomPts[i * 2])
            val y = sy(roomPts[i * 2 + 1])
            canvas.drawCircle(x, y, dp(7f), badgePaint)
            canvas.drawText(roomIds[i].toString(), x, y + dp(3.2f), badgeText)
        }

        if (trail.size >= 4) {
            val path = Path()
            path.moveTo(sx(trail[0]), sy(trail[1]))
            var i = 2
            while (i + 1 < trail.size) {
                path.lineTo(sx(trail[i]), sy(trail[i + 1]))
                i += 2
            }
            canvas.drawPath(path, trailPaint)
        }

        if (!robotX.isNaN() && !robotY.isNaN()) {
            val x = sx(robotX)
            val y = sy(robotY)
            canvas.drawCircle(x, y, dp(7.5f), haloPaint)
            canvas.drawCircle(x, y, dp(4.5f), dotPaint)
        }
    }
}
