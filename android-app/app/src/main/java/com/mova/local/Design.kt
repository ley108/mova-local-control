package com.mova.local

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 设计系统 —— 对齐 MOVAhome 原版的视觉语言。
 *
 * 从原版截图上取色得到的真实色值：
 *   页面底 #F4F4F4 / 卡片纯白 / 分段轨道 #EEEEEE
 *   品牌金 #AB8C5E（文字、图标）· 开关 #CBB794 · 选中描边 #D6C598 · 米色底 #F5EDD6
 *   地图房间色：阳台 #B8E3FF · 客厅 #ABC7F8 · 主卧 #F3DA77 · 次卧 #C0DF99
 *
 * 规则：金色只用在「当前选中 / 主操作 / 数值」三处，其余全部中性色。
 * 这样满屏金色的机会只有一次，金色才有分量。
 */
class Design(private val ctx: Context) {

    companion object {
        // 品牌层（香槟金）
        const val GOLD = 0xFFAB8C5E.toInt()
        const val GOLD_ON = 0xFFCBB794.toInt()
        const val GOLD_LINE = 0xFFD6C598.toInt()
        const val GOLD_SOFT = 0xFFF5EDD6.toInt()
        const val GOLD_SOFT2 = 0xFFFBF6EA.toInt()

        // 中性层
        const val BG = 0xFFF4F4F4.toInt()
        const val CARD = 0xFFFFFFFF.toInt()
        const val MUTED = 0xFFF2F2F2.toInt()
        const val TRACK = 0xFFEEEEEE.toInt()
        const val LINE = 0xFFF0F0F0.toInt()
        const val TEXT = 0xFF191919.toInt()
        const val TEXT2 = 0xFF7A7A7A.toInt()
        const val TEXT3 = 0xFFAFAFAF.toInt()

        // 语义层
        const val OK = 0xFF37C25A.toInt()
        const val WARN = 0xFFE0912F.toInt()
        const val DANGER = 0xFFE5484D.toInt()

        // 地图房间色（原版地板材质配色）
        const val ROOM_BLUE = 0xFFABC7F8.toInt()
        const val ROOM_SKY = 0xFFB8E3FF.toInt()
        const val ROOM_YELLOW = 0xFFF3DA77.toInt()
        const val ROOM_GREEN = 0xFFC0DF99.toInt()
        const val ROOM_PINK = 0xFFF7C6D9.toInt()

        fun roomColor(index: Int): Int = when (index % 5) {
            0 -> ROOM_BLUE
            1 -> ROOM_GREEN
            2 -> ROOM_YELLOW
            3 -> ROOM_SKY
            else -> ROOM_PINK
        }
    }

    val density: Float get() = ctx.resources.displayMetrics.density

    fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    // ------------------------------------------------------------ 基础素材

    fun round(fill: Int, radiusDp: Int = 18, strokeDp: Float = 0f, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0f) setStroke(maxOf(1, dp(strokeDp)), strokeColor)
        }

    fun text(t: String, sizeSp: Float, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = t
            setTextColor(color)
            textSize = sizeSp
            if (bold) setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD))
            includeFontPadding = false
        }

    fun card(padH: Int = 16, padV: Int = 16, radius: Int = 18): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = round(CARD, radius)
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
        }

    fun divider(color: Int = LINE): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(0.7f)))
        setBackgroundColor(color)
    }

    fun spacer(h: Int = 12): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h))
    }

    fun vLine(h: Int = 20): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(maxOf(1, dp(0.7f)), dp(h)).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        setBackgroundColor(0xFFE2E2E2.toInt())
    }

    /** 点按反馈：没有 RippleDrawable 时用透明度替代 */
    fun touchable(v: View, onClick: (() -> Unit)?) {
        if (onClick == null) return
        v.isClickable = true
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.alpha = 0.55f
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.alpha = 1f
            }
            false
        }
        v.setOnClickListener { onClick() }
    }

    // ------------------------------------------------------------ 组件

    /** 页面标题行：左返回 · 居中标题+副标题 · 右更多 */
    fun topBar(title: String, subtitle: String, onBack: (() -> Unit)?, onMore: (() -> Unit)?,
               dots: View? = null): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(6))
        }
        val back = FrameLayout(ctx).apply {
            addView(IconView(ctx, Icons.back(), TEXT, dp(24)).apply {
                layoutParams = FrameLayout.LayoutParams(dp(24), dp(24)).apply { gravity = Gravity.CENTER }
            })
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        touchable(back, onBack)
        row.addView(back)

        val mid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val t = text(title, 18f, TEXT, true).apply { gravity = Gravity.CENTER }
        mid.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val subRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        if (dots != null) {
            subRow.addView(dots, LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                rightMargin = dp(5); gravity = Gravity.CENTER_VERTICAL
            })
        }
        val sub = text(subtitle, 12f, TEXT2)
        subRow.addView(sub)
        mid.addView(subRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(5) })
        row.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (onMore != null) {
            val more = FrameLayout(ctx).apply {
                addView(IconView(ctx, Icons.more(), 0xFF6B6B6B.toInt(), dp(22)).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(22), dp(22)).apply { gravity = Gravity.CENTER }
                })
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }
            touchable(more, onMore)
            row.addView(more)
        } else {
            row.addView(View(ctx), LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        return row
    }

    /** 数据胶囊：面积 / 时长 / 电量三格，60% 透明黑底叠在地图上方的做法太重，这里用浅底 */
    fun statPill(items: List<Triple<Path, String, String>>): LinearLayout {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = round(0xFFEDEDED.toInt(), 22)
            setPadding(dp(6), dp(9), dp(6), dp(9))
            gravity = Gravity.CENTER_VERTICAL
        }
        items.forEachIndexed { i, (icon, value, unit) ->
            if (i > 0) wrap.addView(vLine(18))
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL
                setPadding(dp(10), dp(2), dp(10), dp(2))
            }
            cell.addView(IconView(ctx, icon, 0xFF4A4A4A.toInt(), dp(17)),
                LinearLayout.LayoutParams(dp(17), dp(17)).apply { rightMargin = dp(6) })
            cell.addView(text(value, 15f, TEXT, true))
            if (unit.isNotBlank()) {
                cell.addView(text(unit, 11f, TEXT2), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(2) })
            }
            wrap.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return wrap
    }

    /** 分段控件：灰轨道 + 选中白块。原版扫地区域、智能托管、连接设置都用它。 */
    fun segmented(options: List<String>, selected: Int, disabled: Set<Int> = emptySet(),
                  onSelect: (Int) -> Unit): LinearLayout {
        val track = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = round(TRACK, 12)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        options.forEachIndexed { i, label ->
            val on = i == selected
            val usable = !disabled.contains(i)
            val cell = text(label, 14f, if (on) TEXT else if (usable) TEXT2 else TEXT3, on).apply {
                gravity = Gravity.CENTER
                if (on) background = round(CARD, 10)
                setPadding(0, dp(9), 0, dp(9))
                if (!usable) alpha = 0.45f
            }
            touchable(cell) { onSelect(i) }
            track.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return track
    }

    /** 悬浮圆角图标按钮（叠在地图右侧那一列） */
    fun floatButton(icon: Path, onClick: (() -> Unit)?): FrameLayout {
        val box = FrameLayout(ctx).apply {
            background = round(CARD, 14, 0.7f, 0xFFE9E9E9.toInt())
            addView(IconView(ctx, icon, 0xFF3A3A3A.toInt(), dp(21)).apply {
                layoutParams = FrameLayout.LayoutParams(dp(21), dp(21)).apply { gravity = Gravity.CENTER }
            })
        }
        box.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        touchable(box, onClick)
        return box
    }

    /** 圆形图标按钮 + 下方文字（基站任务：集尘 / 洗拖布 / 烘干） */
    fun circleAction(icon: Path, label: String, soft: Int, tint: Int, onClick: (() -> Unit)?): LinearLayout {
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val circle = FrameLayout(ctx).apply {
            background = round(soft, 100)
            addView(IconView(ctx, icon, tint, dp(24)).apply {
                layoutParams = FrameLayout.LayoutParams(dp(24), dp(24)).apply { gravity = Gravity.CENTER }
            })
        }
        col.addView(circle, LinearLayout.LayoutParams(dp(58), dp(58)))
        col.addView(text(label, 12.5f, TEXT2).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) })
        touchable(circle, onClick)
        touchable(col, onClick)
        return col
    }

    /** 设置行：标题 +（说明）+ 右侧值/箭头 或 开关 */
    fun settingRow(title: String, sub: String? = null, value: String? = null,
                   control: View? = null, onClick: (() -> Unit)? = null): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(14))
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(title, 15.5f, TEXT, true))
        if (sub != null) {
            col.addView(text(sub, 12f, TEXT3), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) })
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(10)
        })
        if (control != null) {
            row.addView(control, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        } else if (value != null) {
            val tail = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            tail.addView(text(value, 13.5f, GOLD))
            tail.addView(IconView(ctx, Icons.chevron(), 0xFFC9C9C9.toInt(), dp(16)),
                LinearLayout.LayoutParams(dp(16), dp(16)).apply { leftMargin = dp(3) })
            row.addView(tail)
        }
        if (onClick != null) touchable(row, onClick)
        return row
    }

    /** 开关行（标题 + 说明 + 右侧开关），点整行也能切 */
    fun toggleRow(title: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val sw = ToggleSwitch(ctx, checked)
        sw.onChanged = onChange
        val row = settingRow(title, sub, control = sw)
        touchable(row) { sw.toggleFromRow() }
        return row
    }

    /** 地图显示里的方形开关块 */
    fun toggleTile(icon: Path, label: String, on: Boolean, showBadge: Boolean = true,
                   onClick: (() -> Unit)? = null): LinearLayout {
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val box = FrameLayout(ctx).apply {
            background = round(if (on) GOLD_SOFT else MUTED, 12)
            addView(IconView(ctx, icon, if (on) GOLD else 0xFF6B6B6B.toInt(), dp(22)).apply {
                layoutParams = FrameLayout.LayoutParams(dp(22), dp(22)).apply { gravity = Gravity.CENTER }
            })
            if (on && showBadge) {
                val badge = FrameLayout(ctx).apply {
                    background = round(GOLD, 100)
                    addView(IconView(ctx, Icons.check(), Color.WHITE, dp(9)).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(9), dp(9)).apply { gravity = Gravity.CENTER }
                    })
                }
                addView(badge, FrameLayout.LayoutParams(dp(15), dp(15)).apply {
                    gravity = Gravity.END or Gravity.BOTTOM; rightMargin = dp(5); bottomMargin = dp(5)
                })
            }
        }
        col.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        col.addView(text(label, 11.5f, TEXT2).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7) })
        touchable(box, onClick)
        touchable(col, onClick)
        return col
    }

    /** 药丸按钮（地图旋转 ↺90°） */
    fun pillButton(label: String, bg: Int = MUTED, fg: Int = GOLD, onClick: (() -> Unit)? = null): TextView {
        val t = text(label, 13f, fg, true).apply {
            gravity = Gravity.CENTER
            background = round(bg, 100)
            setPadding(dp(16), dp(9), dp(16), dp(9))
        }
        touchable(t, onClick)
        return t
    }

    // ------------------------------------------------------------ 容器

    /** 底部抽屉。白底、上圆角 20、顶部一条 36x4 的拖拽指示条。 */
    fun sheet(build: (LinearLayout) -> Unit): Dialog {
        val act = ctx as Activity
        val dialog = Dialog(act, R.style.MovaSheet)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            setPadding(dp(18), dp(8), dp(18), dp(24))
        }
        val handle = View(ctx).apply { background = round(0xFFDCDCDC.toInt(), 100) }
        body.addView(handle, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(4); bottomMargin = dp(10)
        })
        build(body)
        dialog.setContentView(ScrollView(ctx).apply {
            isFillViewport = true
            addView(body)
        })
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        val w = dialog.window
        w?.setGravity(Gravity.BOTTOM)
        w?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        w?.setDimAmount(0.35f)
        return dialog
    }

    /** 全屏二级页：白底 + 返回箭头 + 居中标题 */
    fun page(title: String, build: (LinearLayout) -> Unit): Dialog {
        val act = ctx as Activity
        val dialog = Dialog(act, R.style.MovaPage)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            fitsSystemWindows = true
        }
        // 对话框不会自动避开状态栏，手动补上，否则标题会贴着时钟
        val sbId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        val sbh = if (sbId > 0) ctx.resources.getDimensionPixelSize(sbId) else dp(24)
        wrap.setPadding(0, sbh, 0, 0)
        wrap.addView(topBar(title, "", { dialog.dismiss() }, null))
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(28))
        }
        build(content)
        wrap.addView(ScrollView(ctx).apply {
            isFillViewport = true
            addView(content)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        dialog.setContentView(wrap)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.WHITE))
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        return dialog
    }

    /** 圆角确认框：白卡 + 标题 + 正文 + 右下两枚文字按钮，替换系统 AlertDialog。 */
    fun confirm(title: String, msg: String, okText: String = "确定", onOk: () -> Unit): Dialog {
        val act = ctx as Activity
        val dialog = Dialog(act, R.style.MovaSheet)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = round(0xFFFFFFFF.toInt(), 18)
            setPadding(dp(20), dp(20), dp(20), dp(8))
        }
        card.addView(text(title, 16.5f, TEXT, true))
        card.addView(text(msg, 13.5f, TEXT2).apply { setLineSpacing(dp(5).toFloat(), 1f) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10) })
        val btns = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val cancel = text("取消", 14.5f, TEXT2).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        touchable(cancel) { dialog.dismiss() }
        val ok = text(okText, 14.5f, GOLD, true).apply {
            setPadding(dp(14), dp(12), dp(6), dp(12))
        }
        touchable(ok) { dialog.dismiss(); onOk() }
        btns.addView(cancel)
        btns.addView(ok)
        card.addView(btns, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(6) })
        dialog.setContentView(card)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout(dp(300), WindowManager.LayoutParams.WRAP_CONTENT)
        dialog.window?.setGravity(Gravity.CENTER)
        dialog.window?.setDimAmount(0.35f)
        return dialog
    }

    fun warn(text: String): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(2), dp(6), dp(2), dp(2))
        addView(IconView(ctx, Icons.info(), WARN, dp(14)),
            LinearLayout.LayoutParams(dp(14), dp(14)).apply { topMargin = dp(2); rightMargin = dp(6) })
        addView(this@Design.text(text, 12f, WARN))
    }

    fun levelColor(p: Int): Int = when {
        p <= 15 -> DANGER
        p <= 40 -> WARN
        else -> GOLD
    }

    // ============================================================ v3 新增组件

    /** 原版首页数据胶囊下方那个圆形小机器人（点击定位机器） */
    fun robotAvatar(sizeDp: Int = 46): RobotAvatar = RobotAvatar(ctx, dp(sizeDp))

    /** 顶栏下方的离线横幅：断云时唯一需要显眼的东西 */
    fun banner(text: String, tone: Int = WARN): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = round(0xFFFFF6E5.toInt(), 12, 0.8f, 0xFFF0DCB4.toInt())
        setPadding(dp(11), dp(7), dp(11), dp(7))
        addView(IconView(ctx, Icons.info(), tone, dp(14)),
            LinearLayout.LayoutParams(dp(14), dp(14)).apply { rightMargin = dp(7) })
        addView(text(text, 11.5f, 0xFF8A6A2F.toInt()))
    }

    /** 设置页顶部的搜索框（原版有，这里做成本地过滤） */
    fun searchBox(hint: String, onText: (String) -> Unit): LinearLayout {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = round(0xFFEAEAEA.toInt(), 100)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        box.addView(IconView(ctx, Icons.search(), 0xFF9A9A9A.toInt(), dp(16)),
            LinearLayout.LayoutParams(dp(16), dp(16)).apply { rightMargin = dp(8) })
        val input = android.widget.EditText(ctx).apply {
            this.hint = hint
            textSize = 13.5f
            setSingleLine()
            setTextColor(TEXT)
            setHintTextColor(0xFF9E9E9E.toInt())
            background = null
            setPadding(0, 0, 0, 0)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { onText(s?.toString() ?: "") }
            })
        }
        box.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return box
    }

    /** 极简菜单行：只有标题 + 右侧值 + 箭头，原版设置菜单就是这种，没有说明文字 */
    fun menuRow(title: String, value: String? = null, dim: Boolean = false,
                onClick: (() -> Unit)? = null): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(19), 0, dp(19))
        }
        row.addView(text(title, 15.5f, if (dim) TEXT3 else TEXT), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        if (value != null && value.isNotBlank()) {
            row.addView(text(value, 13f, if (dim) TEXT3 else TEXT2),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { rightMargin = dp(4) })
        }
        if (!dim) {
            row.addView(IconView(ctx, Icons.chevron(), 0xFFC6C6C6.toInt(), dp(16)),
                LinearLayout.LayoutParams(dp(16), dp(16)))
        }
        if (onClick != null) touchable(row, onClick)
        return row
    }

    /** 只读键值行：右边只有值，没有箭头（有箭头就意味着能点进去） */
    fun kvRow(title: String, value: String, titleColor: Int = TEXT, valueColor: Int = TEXT2): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(14))
        }
        row.addView(text(title, 15f, titleColor), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { rightMargin = dp(10) })
        row.addView(text(value, 13.5f, valueColor))
        return row
    }

    /** 小胶囊标签（房间名、能力标签、状态） */
    fun chip(label: String, fg: Int = TEXT2, bg: Int = MUTED): TextView =
        text(label, 11f, fg).apply {
            background = round(bg, 100)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }

    /** 方形悬浮按钮（地图右侧那一列），可带角标 */
    fun mapTool(icon: Path, badge: Boolean = false, onClick: (() -> Unit)? = null): FrameLayout {
        val box = FrameLayout(ctx).apply {
            background = round(CARD, 13, 0.7f, 0xFFE7E7E7.toInt())
            addView(IconView(ctx, icon, 0xFF3D3D3D.toInt(), dp(20)).apply {
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20)).apply { gravity = Gravity.CENTER }
            })
            if (badge) {
                addView(View(ctx).apply { background = round(DANGER, 100) },
                    FrameLayout.LayoutParams(dp(7), dp(7)).apply {
                        gravity = Gravity.TOP or Gravity.END; rightMargin = dp(9); topMargin = dp(9)
                    })
            }
        }
        box.layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        touchable(box, onClick)
        return box
    }

    /** 迷你色块（智能托管卡上的 1→2 示意图） */
    fun block(color: Int, label: String, w: Int, h: Int): FrameLayout {
        val b = FrameLayout(ctx).apply {
            background = round(color, 9)
            addView(text(label, 9.5f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = round(0xFF7A7A7A.toInt(), 100)
                setPadding(dp(4), dp(1), dp(4), dp(1))
            })
        }
        b.layoutParams = FrameLayout.LayoutParams(dp(w), dp(h))
        return b
    }
}

/** 圆形机器人头像：灰底 + 两只眼睛，右上角一个高光点，做出原版那种毛玻璃质感 */
class RobotAvatar(ctx: Context, private val size: Int) : View(ctx) {

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFDCDDE2.toInt(); style = Paint.Style.STROKE; strokeWidth = size * 0.02f
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF }
    private val eye = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2B2B30.toInt() }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x77FFFFFF }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val r = size / 2f
        canvas.drawCircle(r, r, r - size * 0.01f, fill)
        canvas.drawCircle(r, r, r - size * 0.03f, ring)
        // 左上到右下的柔光，避免一整块死灰
        canvas.drawCircle(r * 0.66f, r * 0.62f, r * 0.80f, glow)
        val ew = size * 0.085f
        val eh = size * 0.125f
        val cy = r * 1.02f
        val lx = r - size * 0.115f
        val rx = r + size * 0.115f
        canvas.drawRoundRect(RectF(lx - ew / 2, cy - eh / 2, lx + ew / 2, cy + eh / 2), ew / 2, ew / 2, eye)
        canvas.drawRoundRect(RectF(rx - ew / 2, cy - eh / 2, rx + ew / 2, cy + eh / 2), ew / 2, ew / 2, eye)
        canvas.drawCircle(size * 0.79f, size * 0.27f, size * 0.05f, dot)
    }
}

/** 胶囊开关。原版是 #CBB794 的胶囊 + 白色圆钮，尺寸 46x28。 */
class ToggleSwitch(ctx: Context, initial: Boolean) : View(ctx) {

    private val d = Design(ctx)
    var checked: Boolean = initial
        private set
    var onChanged: ((Boolean) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private val w = d.dp(46)
    private val h = d.dp(28)
    private val knob = d.dp(22)

    init {
        setOnClickListener {
            checked = !checked
            invalidate()
            onChanged?.invoke(checked)
        }
    }

    fun setCheckedSilently(v: Boolean) {
        if (checked == v) return
        checked = v
        invalidate()
    }

    fun toggleFromRow() {
        checked = !checked
        invalidate()
        onChanged?.invoke(checked)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        trackPaint.color = if (checked) Design.GOLD_ON else 0xFFE5E5E5.toInt()
        val r = h / 2f
        canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, trackPaint)
        val cx = if (checked) w - knob / 2f - d.dp(3) else knob / 2f + d.dp(3)
        canvas.drawCircle(cx, h / 2f, knob / 2f, knobPaint)
    }
}

/** 线性图标：24 视口、1.9 线宽、圆头圆角，和原版的细线风格一致。 */
class IconView(
    ctx: Context,
    private val src: Path,
    color: Int,
    private val iconSize: Int,
    private val filled: Boolean = false
) : View(ctx) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = if (filled) Paint.Style.FILL else Paint.Style.STROKE
        strokeWidth = 1.9f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(iconSize, iconSize)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        val s = iconSize / 24f
        canvas.scale(s, s)
        canvas.drawPath(src, paint)
        canvas.restore()
    }
}

/** 环形/条形进度已不再使用，保留一个细条形进度给耗材页做辅助信息 */
class BarProgress(ctx: Context, private val d: Design) : View(ctx) {

    var percent: Int = 0
        set(v) { field = v; invalidate() }
    var barColor: Int = Design.GOLD
        set(v) { field = v; invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val h = d.dp(5).toFloat()
        val r = h / 2f
        paint.color = Design.TRACK
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), h), r, r, paint)
        paint.color = barColor
        canvas.drawRoundRect(RectF(0f, 0f, width * percent.coerceIn(0, 100) / 100f, h), r, r, paint)
    }
}

object Icons {

    fun play(): Path = Path().apply {
        moveTo(7.5f, 4.5f); lineTo(18.5f, 12f); lineTo(7.5f, 19.5f); close()
    }

    fun pause(): Path = Path().apply {
        moveTo(9f, 5f); lineTo(9f, 19f)
        moveTo(15f, 5f); lineTo(15f, 19f)
    }

    fun home(): Path = Path().apply {
        moveTo(4f, 10.5f); lineTo(12f, 3.5f); lineTo(20f, 10.5f)
        moveTo(6f, 9.5f); lineTo(6f, 20f); lineTo(18f, 20f); lineTo(18f, 9.5f)
        moveTo(10f, 20f); lineTo(10f, 14f); lineTo(14f, 14f); lineTo(14f, 20f)
    }

    /** 基站：底座 + 机身 */
    fun station(): Path = Path().apply {
        moveTo(5f, 20f); lineTo(19f, 20f)
        moveTo(6.5f, 20f); lineTo(6.5f, 7f); lineTo(17.5f, 7f); lineTo(17.5f, 20f)
        moveTo(9.5f, 4f); lineTo(14.5f, 4f)
        addRoundRect(RectF(9.5f, 10.5f, 14.5f, 15.5f), 1.2f, 1.2f, Path.Direction.CW)
    }

    fun refresh(): Path = Path().apply {
        addArc(RectF(5f, 5f, 19f, 19f), -50f, 285f)
        moveTo(17.2f, 3.2f); lineTo(19.6f, 6.6f); lineTo(15.8f, 7.4f)
    }

    fun drop(): Path = Path().apply {
        moveTo(12f, 3.5f)
        cubicTo(9.2f, 7.4f, 6.5f, 10.6f, 6.5f, 14f)
        cubicTo(6.5f, 17.2f, 9f, 19.6f, 12f, 19.6f)
        cubicTo(15f, 19.6f, 17.5f, 17.2f, 17.5f, 14f)
        cubicTo(17.5f, 10.6f, 14.8f, 7.4f, 12f, 3.5f)
        close()
    }

    fun sun(): Path = Path().apply {
        addCircle(12f, 12f, 4.2f, Path.Direction.CW)
        for (i in 0 until 8) {
            val a = Math.toRadians((i * 45).toDouble())
            val c = Math.cos(a).toFloat()
            val s = Math.sin(a).toFloat()
            moveTo(12f + c * 6.6f, 12f + s * 6.6f)
            lineTo(12f + c * 8.8f, 12f + s * 8.8f)
        }
    }

    /** 集尘：垃圾桶 + 上升箭头 */
    fun dust(): Path = Path().apply {
        moveTo(6f, 7.5f); lineTo(18f, 7.5f)
        moveTo(8.2f, 7.5f); lineTo(8.2f, 5f); lineTo(15.8f, 5f); lineTo(15.8f, 7.5f)
        moveTo(7.2f, 7.5f); lineTo(8.1f, 20f); lineTo(15.9f, 20f); lineTo(16.8f, 7.5f)
        moveTo(10.5f, 17f); lineTo(10.5f, 11.5f)
        moveTo(13.5f, 17f); lineTo(13.5f, 11.5f)
    }

    fun bag(): Path = Path().apply {
        moveTo(6.2f, 8f); lineTo(17.8f, 8f); lineTo(16.8f, 20f); lineTo(7.2f, 20f); close()
        moveTo(9.2f, 8f); lineTo(9.2f, 6.2f)
        cubicTo(9.2f, 3.6f, 14.8f, 3.6f, 14.8f, 6.2f)
        lineTo(14.8f, 8f)
    }

    fun sparkle(): Path = Path().apply {
        moveTo(12f, 3f); lineTo(13.6f, 9.4f); lineTo(20f, 11f); lineTo(13.6f, 12.6f)
        lineTo(12f, 19f); lineTo(10.4f, 12.6f); lineTo(4f, 11f); lineTo(10.4f, 9.4f); close()
    }

    fun gear(): Path = Path().apply {
        addCircle(12f, 12f, 3.2f, Path.Direction.CW)
        addArc(RectF(5.4f, 5.4f, 18.6f, 18.6f), 0f, 360f)
        for (i in 0 until 8) {
            val a = Math.toRadians((i * 45).toDouble())
            moveTo(12f + (Math.cos(a) * 8.4f).toFloat(), 12f + (Math.sin(a) * 8.4f).toFloat())
            lineTo(12f + (Math.cos(a) * 6.4f).toFloat(), 12f + (Math.sin(a) * 6.4f).toFloat())
        }
    }

    fun roomTile(): Path = Path().apply {
        addRoundRect(RectF(3.5f, 3.5f, 20.5f, 20.5f), 4.5f, 4.5f, Path.Direction.CW)
        moveTo(8.5f, 20.5f); lineTo(8.5f, 13.5f); lineTo(15.5f, 13.5f); lineTo(15.5f, 20.5f)
    }

    fun back(): Path = Path().apply {
        moveTo(14.5f, 5f); lineTo(8f, 12f); lineTo(14.5f, 19f)
    }

    fun chevron(): Path = Path().apply {
        moveTo(9.5f, 5.5f); lineTo(15.5f, 12f); lineTo(9.5f, 18.5f)
    }

    fun more(): Path = Path().apply {
        addCircle(12f, 5.5f, 1.5f, Path.Direction.CW)
        addCircle(12f, 12f, 1.5f, Path.Direction.CW)
        addCircle(12f, 18.5f, 1.5f, Path.Direction.CW)
    }

    fun check(): Path = Path().apply {
        moveTo(5.5f, 12.5f); lineTo(10f, 17f); lineTo(18.5f, 7f)
    }

    fun info(): Path = Path().apply {
        addCircle(12f, 12f, 8.6f, Path.Direction.CW)
        moveTo(12f, 11f); lineTo(12f, 16.5f)
        moveTo(12f, 7.8f); lineTo(12f, 8.2f)
    }

    fun clock(): Path = Path().apply {
        addCircle(12f, 12f, 8.4f, Path.Direction.CW)
        moveTo(12f, 7.2f); lineTo(12f, 12f); lineTo(15.6f, 14f)
    }

    fun area(): Path = Path().apply {
        addRoundRect(RectF(4f, 4f, 20f, 20f), 3f, 3f, Path.Direction.CW)
        moveTo(8.5f, 9f); lineTo(8.5f, 8.5f); lineTo(9f, 8.5f)
        moveTo(15f, 8.5f); lineTo(15.5f, 8.5f); lineTo(15.5f, 9f)
        moveTo(8.5f, 15f); lineTo(8.5f, 15.5f); lineTo(9f, 15.5f)
        moveTo(15f, 15.5f); lineTo(15.5f, 15.5f); lineTo(15.5f, 15f)
    }

    fun battery(): Path = Path().apply {
        addRoundRect(RectF(3f, 8f, 18f, 16f), 2.4f, 2.4f, Path.Direction.CW)
        moveTo(20f, 11f); lineTo(20f, 13f)
    }

    /** 地图图层 */
    fun layers(): Path = Path().apply {
        moveTo(12f, 3.5f); lineTo(21f, 8f); lineTo(12f, 12.5f); lineTo(3f, 8f); close()
        moveTo(4.5f, 12f); lineTo(12f, 15.8f); lineTo(19.5f, 12f)
        moveTo(4.5f, 16f); lineTo(12f, 19.8f); lineTo(19.5f, 16f)
    }

    /** 摄像机 */
    fun camera(): Path = Path().apply {
        addRoundRect(RectF(3f, 7f, 15.5f, 18f), 3f, 3f, Path.Direction.CW)
        moveTo(15.5f, 11f); lineTo(20.5f, 8.2f); lineTo(20.5f, 16.8f); lineTo(15.5f, 14f)
    }

    fun brush(): Path = Path().apply {
        moveTo(6f, 18f); lineTo(14.5f, 9.5f)
        moveTo(12.5f, 5.5f); lineTo(18.5f, 11.5f)
        moveTo(5f, 15f); lineTo(9f, 19f)
        moveTo(4f, 20f); lineTo(6.5f, 17.5f)
    }

    fun fan(): Path = Path().apply {
        addCircle(12f, 12f, 2.2f, Path.Direction.CW)
        moveTo(12f, 9.8f)
        cubicTo(10f, 6f, 13.5f, 3.5f, 14.5f, 6.5f)
        cubicTo(15.2f, 8.4f, 13.5f, 9.4f, 12f, 9.8f)
        moveTo(14f, 13f)
        cubicTo(17.5f, 11.5f, 20f, 15.5f, 17f, 16.2f)
        cubicTo(15f, 16.6f, 14.3f, 14.6f, 14f, 13f)
        moveTo(10f, 13.2f)
        cubicTo(6.2f, 15f, 4f, 11.5f, 7.2f, 10.2f)
        cubicTo(9f, 9.6f, 9.9f, 11.6f, 10f, 13.2f)
    }

    // ---------------------------------------------------------- v3 追加图标

    fun search(): Path = Path().apply {
        addCircle(10.5f, 10.5f, 6.4f, Path.Direction.CW)
        moveTo(15.3f, 15.3f); lineTo(20f, 20f)
    }

    /** 寻找机器人：定位针 */
    fun locate(): Path = Path().apply {
        moveTo(12f, 21f)
        cubicTo(12f, 21f, 18.5f, 14.4f, 18.5f, 9.6f)
        cubicTo(18.5f, 6f, 15.6f, 3.2f, 12f, 3.2f)
        cubicTo(8.4f, 3.2f, 5.5f, 6f, 5.5f, 9.6f)
        cubicTo(5.5f, 14.4f, 12f, 21f, 12f, 21f)
        close()
        addCircle(12f, 9.6f, 2.4f, Path.Direction.CW)
    }

    /** 全屏 */
    fun expand(): Path = Path().apply {
        moveTo(4f, 9f); lineTo(4f, 4f); lineTo(9f, 4f)
        moveTo(15f, 4f); lineTo(20f, 4f); lineTo(20f, 9f)
        moveTo(20f, 15f); lineTo(20f, 20f); lineTo(15f, 20f)
        moveTo(9f, 20f); lineTo(4f, 20f); lineTo(4f, 15f)
    }

    /** 编辑（画区） */
    fun edit(): Path = Path().apply {
        moveTo(4f, 20f); lineTo(4.8f, 15.6f); lineTo(15.4f, 5f)
        lineTo(19f, 8.6f); lineTo(8.4f, 19.2f); close()
        moveTo(13.6f, 6.8f); lineTo(17.2f, 10.4f)
    }

    /** 录像/实时视频 */
    fun video(): Path = Path().apply {
        addRoundRect(RectF(3f, 6.5f, 15f, 17.5f), 3f, 3f, Path.Direction.CW)
        moveTo(15f, 10.6f); lineTo(20.5f, 7.6f); lineTo(20.5f, 16.4f); lineTo(15f, 13.4f)
    }

    /** 记录/历史 */
    fun record(): Path = Path().apply {
        moveTo(6f, 3.5f); lineTo(18f, 3.5f); lineTo(18f, 20.5f); lineTo(12f, 16.8f); lineTo(6f, 20.5f); close()
        moveTo(9.5f, 9f); lineTo(14.5f, 9f)
    }

    /** 计时/定时 */
    fun timer(): Path = Path().apply {
        addCircle(12f, 13.5f, 7.2f, Path.Direction.CW)
        moveTo(12f, 10f); lineTo(12f, 13.8f); lineTo(14.8f, 15.4f)
        moveTo(9.6f, 2.8f); lineTo(14.4f, 2.8f)
        moveTo(12f, 2.8f); lineTo(12f, 6.3f)
    }

    /** 帮助 */
    fun help(): Path = Path().apply {
        addCircle(12f, 12f, 8.6f, Path.Direction.CW)
        moveTo(9.6f, 9.4f)
        cubicTo(9.6f, 6.9f, 14.4f, 6.9f, 14.4f, 9.6f)
        cubicTo(14.4f, 11.6f, 12f, 11.6f, 12f, 13.8f)
        moveTo(12f, 16.6f); lineTo(12f, 17f)
    }

    /** 云（连接/云端状态） */
    fun cloud(): Path = Path().apply {
        moveTo(7.5f, 18.5f)
        cubicTo(3.5f, 18.5f, 3.5f, 12.5f, 7.2f, 12.2f)
        cubicTo(7.6f, 7.6f, 14.4f, 6.4f, 16.2f, 10.6f)
        cubicTo(20.4f, 10.6f, 21f, 18.5f, 16.6f, 18.5f)
        moveTo(7.5f, 18.5f); lineTo(16.6f, 18.5f)
    }

    /** 分享/设备共享 */
    fun share(): Path = Path().apply {
        addCircle(17f, 6f, 2.6f, Path.Direction.CW)
        addCircle(6.5f, 12f, 2.6f, Path.Direction.CW)
        addCircle(17f, 18f, 2.6f, Path.Direction.CW)
        moveTo(8.9f, 10.7f); lineTo(14.7f, 7.3f)
        moveTo(8.9f, 13.3f); lineTo(14.7f, 16.7f)
    }

    /** 删除 */
    fun trash(): Path = Path().apply {
        moveTo(4.5f, 6.5f); lineTo(19.5f, 6.5f)
        moveTo(9f, 6.5f); lineTo(9f, 4f); lineTo(15f, 4f); lineTo(15f, 6.5f)
        moveTo(6.2f, 6.5f); lineTo(7.2f, 20.5f); lineTo(16.8f, 20.5f); lineTo(17.8f, 6.5f)
        moveTo(10.2f, 10.5f); lineTo(10.2f, 17f)
        moveTo(13.8f, 10.5f); lineTo(13.8f, 17f)
    }

    /** 音量 */
    fun volume(): Path = Path().apply {
        moveTo(4f, 9.4f); lineTo(7.4f, 9.4f); lineTo(11.6f, 5.2f); lineTo(11.6f, 18.8f)
        lineTo(7.4f, 14.6f); lineTo(4f, 14.6f); close()
        moveTo(15f, 9f); cubicTo(16.8f, 10.6f, 16.8f, 13.4f, 15f, 15f)
        moveTo(17.8f, 6.4f); cubicTo(20.8f, 9.4f, 20.8f, 14.6f, 17.8f, 17.6f)
    }

    /** 地毯 */
    fun carpet(): Path = Path().apply {
        moveTo(3.5f, 6.5f); lineTo(20.5f, 6.5f); lineTo(20.5f, 17.5f); lineTo(3.5f, 17.5f); close()
        moveTo(3.5f, 10f); lineTo(20.5f, 10f)
        moveTo(3.5f, 14f); lineTo(20.5f, 14f)
    }

    /** 存档/本地数据 */
    fun archive(): Path = Path().apply {
        addRoundRect(RectF(3.5f, 4f, 20.5f, 8f), 2f, 2f, Path.Direction.CW)
        moveTo(5f, 8f); lineTo(5f, 20f); lineTo(19f, 20f); lineTo(19f, 8f)
        moveTo(9.5f, 12f); lineTo(14.5f, 12f)
    }

    /** 扫地（清洁记录里用） */
    fun broom(): Path = Path().apply {
        moveTo(14.5f, 3.5f); lineTo(19f, 3.5f); lineTo(14f, 10f)
        moveTo(5f, 20.5f); lineTo(11.5f, 13.5f)
        moveTo(8f, 12f); lineTo(12f, 16f)
        moveTo(15f, 9.5f); lineTo(11f, 13.5f)
    }
}
