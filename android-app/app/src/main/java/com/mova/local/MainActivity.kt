package com.mova.local

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Path
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 主界面。结构 1:1 对齐 MOVAhome 原版：
 *
 *   顶栏（设备名 / 状态 / ⋮）
 *   → 数据胶囊（面积 · 时长 · 电量）
 *   → 机器人头像 + 状态气泡
 *   → 户型图（右侧一列悬浮按钮）
 *   → 智能托管卡
 *   → 选区 / 全局 / 划区
 *   → 底部「开始清洁 ｜ 基站」
 *
 * 三条设计原则：
 *  1. **能有什么功能由设备决定**——设置项从 [EntityIndex] 现扫现出，不写死清单；
 *  2. **断云不白屏**——所有数据先落 [Store]，网络断了照样看、照样翻记录；
 *  3. **写操作先乐观更新，失败回滚**——不让开关停在错误的位置。
 */
class MainActivity : Activity() {

    private lateinit var d: Design
    private lateinit var prefs: SharedPreferences
    private lateinit var store: Store
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private var link: RobotLink? = null
    /** 云直连模式下持有的云客户端；HA 模式为 null */
    private var cloud: MovaCloud? = null
    private var cloudLink: CloudLink? = null
    /** 本地服务器模式（本地服务器容器）下持有的通道；其他模式为 null */
    private var serverLink: ServerLink? = null
    private var state: VacuumState? = null
    /** 底部右侧按钮的三态：station=基站 / back=回基站 / pause=暂停回充 */
    private var dockMode: String = "station"
    private var index: EntityIndex = EntityIndex(emptyList())
    private var loading = false
    private var mapLoading = false
    private var mapBitmap: Bitmap? = null
    /** 地图叠加层（轨迹 + 机器人位置），每轮刷新重画，不重下 PNG */
    private var mapOverlay: MapOverlayView? = null
    private var offline = false
    /** 云直连连续失败次数：到 3 次就自动降级到本地服务器 */
    private var cloudFails = 0
    /** HA 活着但设备本身报 unavailable —— 通常是厂商云断了，指令发不到机器人 */
    private var devOff = false
    private var pollTick = 0

    private val selectedRooms = linkedSetOf<Int>()
    private var roomsSignature = ""
    private var scope = 1 // 0=选区 1=全局 2=划区

    /** 打开中的二级页/抽屉，刷新后原地重建，避免关掉再开 */
    private val pageRebuilders = ArrayList<() -> Unit>()

    /** 注册一个「刷新后原地重建」的页面，关闭时自动摘掉 */
    private fun attachPage(dlg: Dialog, rb: () -> Unit) {
        pageRebuilders.add(rb)
        dlg.setOnDismissListener { pageRebuilders.remove(rb) }
    }

    private fun rebuildPages() {
        pageRebuilders.toList().forEach { it() }
    }

    // 本轮清扫的累计量，用于落一条本地清洁记录
    private var runArea = 0
    private var runMinutes = 0
    private var runRooms = ""
    private var wasBusy = false

    private lateinit var titleView: TextView
    private lateinit var subView: TextView
    private lateinit var dotView: View
    private lateinit var bannerWrap: LinearLayout
    private lateinit var statBox: LinearLayout
    private lateinit var avatarBubble: TextView
    private lateinit var mapImage: ImageView
    private lateinit var mapHint: TextView
    private lateinit var mapChip: TextView
    private lateinit var mapStage: FrameLayout
    private lateinit var mapLabelLayer: FrameLayout
    private lateinit var mapToolLayers: View
    private lateinit var mapToolExpand: View
    private var mapStageH = 0
    private lateinit var roomWrap: LinearLayout
    private lateinit var roomStrip: LinearLayout
    private lateinit var segWrap: LinearLayout
    private lateinit var autoTitle: TextView
    private lateinit var autoHint: TextView
    private lateinit var cloudBox: LinearLayout
    private lateinit var dockIconBox: FrameLayout
    private lateinit var dockLabel: TextView
    private lateinit var actionIconBox: FrameLayout
    private lateinit var actionLabel: TextView
    private lateinit var actionWrap: View

    private val logs = ArrayList<String>()

    // ------------------------------------------------------------- 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        d = Design(this)
        prefs = getSharedPreferences("mova", Context.MODE_PRIVATE)
        store = Store(this)
        window.statusBarColor = Design.BG
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        setContentView(buildRoot())
        restoreAndConnect()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    // ---------------------------------------------------------------- 骨架

    private fun buildControlPage(): View {
        val root = FrameLayout(this)
        root.setBackgroundColor(Design.BG)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d.dp(12), statusBarHeight(), d.dp(12), d.dp(96))
        }

        dotView = View(this).apply { background = d.round(Design.DANGER, 100); visibility = View.GONE }
        val bar = d.topBar(
            prefs.getString("device_name", "P10 Pro Ultra") ?: "P10 Pro Ultra",
            "正在连接…",
            { showLandingPage() },
            { openSettings() },
            dotView
        )
        val mid = bar.getChildAt(1) as LinearLayout
        titleView = mid.getChildAt(0) as TextView
        val subRow = mid.getChildAt(1) as LinearLayout
        subView = subRow.getChildAt(subRow.childCount - 1) as TextView
        content.addView(bar, fullWidth())

        bannerWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        content.addView(bannerWrap, fullWidth().apply { topMargin = d.dp(2) })

        statBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(statBox, fullWidth(10).apply { topMargin = d.dp(2) })
        renderStats(null)

        content.addView(buildAvatarRow(), fullWidth(8).apply { topMargin = d.dp(10) })
        content.addView(buildMapCard(), fullWidth().apply { topMargin = d.dp(10) })
        content.addView(buildAutoCard(), fullWidth().apply { topMargin = d.dp(12) })

        // 云直连没有地图可铺，这里放一块真数据顶住版面：累计清扫量 + 固件
        cloudBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        content.addView(cloudBox, fullWidth().apply { topMargin = d.dp(12) })

        segWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(segWrap, fullWidth().apply { topMargin = d.dp(14) })
        renderScope()

        roomWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        roomStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val stripScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(roomStrip)
        }
        roomWrap.addView(stripScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = d.dp(10) })
        content.addView(roomWrap, fullWidth())

        root.addView(ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(content)
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        root.addView(buildActionBar(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.BOTTOM })
        return root
    }

    // -------------------------------------------------- 设备落地页（对齐官方首页）

    private lateinit var landingRoot: LinearLayout
    private var landTitle: TextView? = null
    private var landPct: TextView? = null
    private var landState: TextView? = null
    private var landBars: LinearLayout? = null

    private fun buildRoot(): View {
        val frame = FrameLayout(this)
        frame.setBackgroundColor(Design.BG)
        frame.addView(buildControlPage(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        landingRoot = buildLandingPage()
        frame.addView(landingRoot, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return frame
    }

    private fun buildLandingPage(): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.BitmapDrawable(resources,
                android.graphics.BitmapFactory.decodeResource(resources, R.drawable.landing_bg))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(d.dp(22), statusBarHeight() + d.dp(14), d.dp(16), 0)
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        landTitle = d.text(prefs.getString("device_name", "P10s Pro Ultra") ?: "P10s Pro Ultra",
            21f, 0xFF3A3733.toInt(), true)
        left.addView(landTitle)
        val sub = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bars = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        repeat(4) {
            val b = View(this).apply { background = d.round(0xFFC8C4BE.toInt(), 2) }
            bars.addView(b, LinearLayout.LayoutParams(d.dp(4), d.dp(9)).apply { rightMargin = d.dp(2) })
        }
        landBars = bars
        sub.addView(bars, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = d.dp(6) })
        landPct = d.text("--%", 13f, 0xFF9A968F.toInt(), true)
        sub.addView(landPct)
        landState = d.text("已关机", 13f, 0xFF9A968F.toInt())
        sub.addView(landState, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = d.dp(6) })
        left.addView(sub, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = d.dp(6) })
        header.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun floatBtn(icon: Path, onClick: () -> Unit): FrameLayout {
            val btn = FrameLayout(this).apply {
                background = d.round(0xFFFFFFFF.toInt(), 16)
                elevation = d.dp(3).toFloat()
            }
            btn.addView(IconView(this, icon, 0xFF54514C.toInt(), d.dp(20)),
                FrameLayout.LayoutParams(d.dp(20), d.dp(20)).apply { gravity = Gravity.CENTER })
            d.touchable(btn, onClick)
            return btn
        }
        right.addView(floatBtn(Icons.video()) { openCameraPage() },
            LinearLayout.LayoutParams(d.dp(44), d.dp(44)).apply { topMargin = d.dp(2) })
        right.addView(floatBtn(Icons.archive()) { openHistoryPage() },
            LinearLayout.LayoutParams(d.dp(44), d.dp(44)).apply { topMargin = d.dp(14) })
        header.addView(right)
        page.addView(header)

        page.addView(View(this), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.55f))
        val robot = ImageView(this).apply {
            setImageResource(R.drawable.landing_device)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        page.addView(robot, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 2.3f
        ).apply { setMargins(d.dp(28), 0, d.dp(28), 0) })

        page.addView(View(this), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.75f))

        val cards = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(d.dp(14), 0, d.dp(14), 0)
        }
        val enter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFFF6C893.toInt(), 0xFFEDAF76.toInt())
            ).apply { cornerRadius = d.dp(24).toFloat() }
            setPadding(d.dp(18), d.dp(14), d.dp(16), d.dp(16))
        }
        enter.addView(d.text("M", 30f, 0xFFFFFFFF.toInt(), true))
        enter.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        enter.addView(d.text("进入 ›", 21f, 0xFFFFFFFF.toInt(), true))
        // 延迟一帧再隐藏：避免本次 ACTION_UP 在落地页 GONE 后穿透到下层地图卡片，
        // 误触发 showMapFull()（表现为点「进入」直接弹全屏地图）
        // 延迟一帧再隐藏，避免本次 ACTION_UP 在落地页 GONE 后穿透到下层地图卡片
        d.touchable(enter) { landingRoot.post { landingRoot.visibility = View.GONE } }
        cards.addView(enter, LinearLayout.LayoutParams(0, d.dp(150), 1f).apply { rightMargin = d.dp(10) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun actionCard(label: String, icon: Path, onClick: () -> Unit): LinearLayout {
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = d.round(0xFFFFFFFF.toInt(), 22)
                elevation = d.dp(3).toFloat()
                setPadding(d.dp(18), 0, d.dp(18), 0)
            }
            c.addView(d.text(label, 16.5f, 0xFF3A3733.toInt(), true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            c.addView(IconView(this, icon, 0xFF3A3733.toInt(), d.dp(17)))
            d.touchable(c, onClick)
            return c
        }
        col.addView(actionCard("全局清洁", Icons.play()) {
            if (guard()) call("vacuum", "start", JSONObject(), "开始清洁")
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d.dp(68)))
        col.addView(actionCard("回充", Icons.home()) { goHome() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, d.dp(68)
            ).apply { topMargin = d.dp(14) })
        cards.addView(col, LinearLayout.LayoutParams(0, d.dp(150), 1.45f))
        page.addView(cards)

        val dots = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, d.dp(12), 0, d.dp(18))
        }
        dots.addView(View(this).apply { background = d.round(0xFFC9A063.toInt(), 10) },
            LinearLayout.LayoutParams(d.dp(16), d.dp(4)))
        dots.addView(View(this).apply { background = d.round(0xFFCFCBC4.toInt(), 10) },
            LinearLayout.LayoutParams(d.dp(4), d.dp(4)).apply { leftMargin = d.dp(5) })
        page.addView(dots)
        return page
    }

    private fun showLandingPage() {
        if (::landingRoot.isInitialized) {
            landingRoot.visibility = View.VISIBLE
            updateLandingStatus(state)
        }
    }

    private fun updateLandingStatus(st: VacuumState?) {
        landPct?.text = if (st == null || offline || st.battery <= 0) "--%" else "${st.battery}%"
        landState?.text = when {
            st == null || offline || st.haState == "unavailable" -> "已关机"
            else -> mapOf(
                "docked" to "在基站", "charging" to "充电中", "cleaning" to "清扫中",
                "paused" to "已暂停", "returning" to "回充中", "idle" to "待机"
            )[st.haState] ?: "待机"
        }
        val lv = if (st == null || offline) 0 else ((st.battery + 24) / 25).coerceIn(0, 4)
        landBars?.let { bars ->
            for (i in 0 until bars.childCount) {
                bars.getChildAt(i).background =
                    d.round(if (i < lv) 0xFF3A3733.toInt() else 0xFFC8C4BE.toInt(), 2)
            }
        }
        landTitle?.text = prefs.getString("device_name", "P10s Pro Ultra") ?: "P10s Pro Ultra"
    }

    /** 唤起原厂 App（实时视频只有它有 P2P/TRTC 鉴权链路） */
    private fun openOfficialApp() {
        val pkg = "com.dreame.movahome"
        val it = packageManager.getLaunchIntentForPackage(pkg)
        if (it == null) {
            toast("没找到 MOVA 官方 App（$pkg），请先安装")
            return
        }
        try {
            startActivity(it)
        } catch (e: Exception) {
            toast("打不开官方 App：${e.message?.take(60)}")
        }
    }

    /**
     * 视频监控。
     *
     * 实时流（阿里视频 + 腾讯 TRTC 的 P2P）本地转发不了——鉴权在官方 App 里，
     * 服务器没有中转链路。但两件事能做，而且都真能用：
     *  1. 一键唤起官方 App 看实时画面；
     *  2. 抓拍：写 10001.5（TAKE_PHOTO）让机器人拍一张，照片走我们已经接管的
     *     上传口回来，直接显示。
     */
    private fun openCameraPage() {
        var photo: Bitmap? = null
        var hint = ""
        var rb: () -> Unit = {}
        val dlg = d.page("视频监控") { content ->
            fun build() {
                content.removeAllViews()

                val live = d.card(16, 14, 18)
                live.addView(d.text("实时画面", 15.5f, Design.TEXT, true))
                live.addView(d.text(
                    "画面走厂商 P2P（阿里视频 + 腾讯 TRTC），鉴权在官方 App 里，本地服务器不中转视频流。" +
                            "要看实时画面，直接唤起官方 App 最快。",
                    12.5f, Design.TEXT2
                ), fullWidth())
                live.addView(
                    d.pillButton("打开 MOVA 官方 App", Design.GOLD_SOFT, Design.GOLD) { openOfficialApp() },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = d.dp(12) }
                )
                content.addView(live, topMargin(8))

                val shot = d.card(16, 14, 18)
                shot.addView(d.text("本地抓拍", 15.5f, Design.TEXT, true))
                shot.addView(d.text(
                    "写 TAKE_PHOTO 让机器人拍一张。照片经接管后的上传通道回到服务器，" +
                            "查障碍物、看床底够用。首次使用需要先在官方 App 里授权过摄像头隐私。",
                    12.5f, Design.TEXT2
                ), fullWidth())
                if (photo != null) {
                    shot.addView(ImageView(this).apply {
                        setImageBitmap(photo)
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = d.dp(12) })
                }
                if (hint.isNotBlank()) {
                    shot.addView(d.text(hint, 12f, Design.TEXT3), topMargin(8))
                }
                shot.addView(
                    d.pillButton("抓拍一张", Design.GOLD_SOFT, Design.GOLD) {
                        val sl = serverLink
                        if (sl == null) {
                            toast("抓拍需要本地服务器模式（云直连取不回照片）")
                        } else {
                            hint = "正在让机器人拍照，最多等 12 秒…"
                            build()
                            io.execute {
                                var bmp: Bitmap? = null
                                val msg = try {
                                    val since = System.currentTimeMillis() / 1000 - 5
                                    sl.takePhoto()
                                    var names = emptyList<Pair<String, Long>>()
                                    for (i in 0 until 8) {
                                        Thread.sleep(1500)
                                        names = sl.fetchPhotoNames(since)
                                        if (names.isNotEmpty()) break
                                    }
                                    if (names.isEmpty()) {
                                        "没收到照片：机器人可能还没授权摄像头隐私（先在官方 App 里开一次）"
                                    } else {
                                        val bytes = sl.fetchPhotoBytes(names[0].first)
                                        bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                        if (bmp == null) "收到文件但解码失败：${names[0].first}"
                                        else "已抓拍（${bytes.size / 1024} KB）"
                                    }
                                } catch (e: Exception) {
                                    "抓拍失败：${e.message?.take(80) ?: "未知错误"}"
                                }
                                ui.post {
                                    bmp?.let { photo = it }
                                    hint = msg
                                    toast(msg)
                                    build()
                                }
                            }
                        }
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = d.dp(12) }
                )
                content.addView(shot, topMargin(10))

                content.addView(d.warn(
                    "AI 摄像头避障在机器端本地完成，不受这条链路影响；" +
                            "实时视频只能借官方 App，这是 P2P 架构决定的，不是权限问题。"
                ), topMargin(6))
            }
            build()
            rb = { build() }
        }
        attachPage(dlg, rb)
    }

    private fun fullWidth(padH: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { leftMargin = d.dp(padH); rightMargin = d.dp(padH) }

    private fun topMargin(dp: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = d.dp(dp) }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) + d.dp(6) else d.dp(28)
    }

    /** 原版地图左上角那个小机器人：点它定位机器 */
    private fun buildAvatarRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = d.robotAvatar(46)
        d.touchable(avatar) { confirmLocate() }
        row.addView(avatar, LinearLayout.LayoutParams(d.dp(46), d.dp(46)))

        avatarBubble = d.text("", 11.5f, Design.TEXT2).apply {
            background = d.round(Design.CARD, 12)
            setPadding(d.dp(10), d.dp(6), d.dp(10), d.dp(6))
            visibility = View.GONE
        }
        row.addView(avatarBubble, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = d.dp(9) })
        return row
    }

    private fun buildMapCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = d.round(Design.CARD, 20)
        }
        // 原版的地图占据屏幕三分之一以上；按屏幕高度算，短屏保底 272dp，长屏铺满视觉
        val screenDp = resources.displayMetrics.heightPixels / resources.displayMetrics.density
        val stageH = maxOf(300, (screenDp * 0.34f).toInt())
        mapStageH = stageH
        val stage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d.dp(stageH))
        }
        mapStage = stage

        mapImage = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setPadding(d.dp(10), d.dp(10), d.dp(10), d.dp(10))
            setOnClickListener { showMapFull() }
        }
        stage.addView(mapImage)

        // 轨迹 + 机器人位置。垫在房间名下面，不可点击，触摸穿透回地图
        mapOverlay = MapOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            padPx = d.dp(10)
            isClickable = false
        }
        stage.addView(mapOverlay)

        // 房间名叠加层：地图本身不画文字，这里按房间中心坐标放中文名
        mapLabelLayer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = false
            setPadding(d.dp(10), d.dp(10), d.dp(10), d.dp(10))
        }
        stage.addView(mapLabelLayer)

        mapHint = d.text("正在载入户型图…", 12f, Design.TEXT3).apply { gravity = Gravity.CENTER }
        mapHint.setOnClickListener { showMapFull() }
        stage.addView(mapHint, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        mapChip = d.text("", 11.5f, Design.GOLD, true).apply {
            background = d.round(Design.GOLD_SOFT, 100)
            setPadding(d.dp(10), d.dp(5), d.dp(10), d.dp(5))
            visibility = View.GONE
        }
        stage.addView(mapChip, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.TOP or Gravity.START; leftMargin = d.dp(10); topMargin = d.dp(10) })

        // 原版右侧是三个白色方块：地图显示设置 / 定位 / 视频。
        // 回充挪到底部（官方也在底部），全屏改成点地图本身。
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        mapToolLayers = d.mapTool(Icons.layers()) { openMapSheet() }
        mapToolExpand = d.mapTool(Icons.expand()) { showMapFull() }
        tools.addView(mapToolLayers)
        tools.addView(d.spacer(8))
        tools.addView(d.mapTool(Icons.locate()) { confirmLocate() })
        tools.addView(d.spacer(8))
        tools.addView(d.mapTool(Icons.video()) { openCameraPage() })
        stage.addView(tools, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; rightMargin = d.dp(10) })

        card.addView(stage)
        return card
    }

    /** 智能托管卡：复刻原版那个「1→2」的双色块 + 标题 */
    private fun buildAutoCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = d.round(Design.CARD, 18)
            setPadding(d.dp(12), d.dp(11), d.dp(12), d.dp(11))
        }

        val art = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(d.dp(86), d.dp(38))
        }
        fun stepBox(color: Int, icon: Path, left: Int, top: Int): FrameLayout {
            val box = FrameLayout(this).apply {
                background = d.round(color, 8)
                addView(IconView(this@MainActivity, icon, 0xE6FFFFFF.toInt(), d.dp(14)).apply {
                    layoutParams = FrameLayout.LayoutParams(d.dp(14), d.dp(14)).apply {
                        gravity = Gravity.CENTER
                    }
                })
            }
            art.addView(box, FrameLayout.LayoutParams(d.dp(36), d.dp(30)).apply {
                leftMargin = d.dp(left); topMargin = d.dp(top)
            })
            return box
        }
        stepBox(Design.ROOM_GREEN, Icons.dust(), 0, 8)
        art.addView(IconView(this, Icons.chevron(), 0xFF9AA6C4.toInt(), d.dp(13)).apply {
            layoutParams = FrameLayout.LayoutParams(d.dp(13), d.dp(13)).apply {
                leftMargin = d.dp(36); topMargin = d.dp(16)
            }
        })
        stepBox(0xFF8FB4F0.toInt(), Icons.drop(), 50, 0)
        card.addView(art, LinearLayout.LayoutParams(d.dp(86), d.dp(38)).apply { rightMargin = d.dp(8) })

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        autoTitle = d.text("智能托管", 15f, 0xFF7A6BB0.toInt(), true)
        col.addView(autoTitle)
        autoHint = d.text("清洁参数", 11f, Design.TEXT3)
        col.addView(autoHint, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = d.dp(3) })
        card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(IconView(this, Icons.chevron(), 0xFFC0C0C0.toInt(), d.dp(16)),
            LinearLayout.LayoutParams(d.dp(16), d.dp(16)))
        // 云直连没有托管编排接口，这张卡改成「云端服务」入口，不摆一个点了会弹提示的按钮
        d.touchable(card) { if (isCloud()) openCloudSheet() else openAutoSheet() }
        return card
    }

    private fun buildActionBar(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = d.round(Design.CARD, 18)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d.dp(6), d.dp(6), d.dp(6), d.dp(6))
        }
        actionWrap = wrap
        val primary = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        actionIconBox = FrameLayout(this)
        actionIconBox.addView(IconView(this, Icons.play(), Design.GOLD, d.dp(19), true),
            FrameLayout.LayoutParams(d.dp(19), d.dp(19)).apply { gravity = Gravity.CENTER })
        primary.addView(actionIconBox, LinearLayout.LayoutParams(d.dp(19), d.dp(19)).apply { rightMargin = d.dp(9) })
        actionLabel = d.text("开始清洁", 16f, Design.TEXT, true)
        primary.addView(actionLabel)
        d.touchable(primary) { toggleCleaning() }
        wrap.addView(primary, LinearLayout.LayoutParams(0, d.dp(48), 1f))

        wrap.addView(d.vLine(24))

        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        dockIconBox = FrameLayout(this)
        dockIconBox.addView(IconView(this, Icons.station(), 0xFF9A8A6E.toInt(), d.dp(19)),
            FrameLayout.LayoutParams(d.dp(19), d.dp(19)).apply { gravity = Gravity.CENTER })
        dock.addView(dockIconBox, LinearLayout.LayoutParams(d.dp(19), d.dp(19)).apply { rightMargin = d.dp(9) })
        dockLabel = d.text("基站", 16f, Design.TEXT, true)
        dock.addView(dockLabel)
        // 三态：待机=基站(面板)，清扫=回基站，回充中=暂停回充（官方行为）
        d.touchable(dock) { onDockTap() }
        wrap.addView(dock, LinearLayout.LayoutParams(0, d.dp(48), 1f))

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d.dp(12), d.dp(8), d.dp(12), d.dp(14))
            addView(wrap, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    // ------------------------------------------------------------ 渲染

    /**
     * 按通道调整界面：云直连拿不到房间分组，那就把选区整块收起来。
     * 留着一个点了没反应的控件，比没有更糟。
     */
    private fun applyModeChrome() {
        val cloudMode = isCloud()
        if (::segWrap.isInitialized) segWrap.visibility = if (cloudMode) View.GONE else View.VISIBLE
        if (::roomWrap.isInitialized && cloudMode) roomWrap.visibility = View.GONE
        // 云模式没有房间可选，别让 scope 停在「选区」导致主按钮变成空操作
        if (cloudMode) scope = 1

        // 老版本把机型号写成 P10s，云端能拿到真实机型时纠正一次（用户自己改过的名字不动）
        if (cloudMode && ::titleView.isInitialized) {
            val saved = prefs.getString("device_name", "") ?: ""
            if (saved.isBlank() || saved == "P10s Pro Ultra") {
                val name = if ((cloud?.model ?: "").contains("r9406")) "P10 Pro Ultra" else saved
                if (name.isNotBlank()) {
                    prefs.edit().putString("device_name", name).apply()
                    titleView.text = name
                }
            }
        }

        // 云直连没有地图：图层、全屏两个按钮无处可去，收起；地图高度压到一条提示卡
        if (::mapToolLayers.isInitialized) {
            mapToolLayers.visibility = if (cloudMode) View.GONE else View.VISIBLE
            mapToolExpand.visibility = if (cloudMode) View.GONE else View.VISIBLE
        }
        if (::mapStage.isInitialized && mapStageH > 0) {
            mapStage.layoutParams = (mapStage.layoutParams as LinearLayout.LayoutParams).apply {
                // 云模式以前被压到 148dp，看着比官方小一半；现在三条通道一样高
                height = d.dp(mapStageH)
            }
        }
        if (::mapImage.isInitialized && cloudMode) {
            mapImage.setOnClickListener { openCloudSheet() }
        }

        // 首页那张卡：云模式没有托管，改成云端服务入口，别留一个点了只弹提示的按钮
        if (::autoTitle.isInitialized) {
            autoTitle.text = "智能托管"
            autoTitle.setTextColor(if (cloudMode) Design.GOLD else 0xFF7A6BB0.toInt())
            if (cloudMode) autoHint.text = "局域网接口 · 设备数据归档"
        }
        if (::cloudBox.isInitialized) cloudBox.visibility = if (cloudMode) View.VISIBLE else View.GONE
        // 底部右侧按钮的文字/图标由 renderDockButton 按设备状态（三态）更新，这里不再覆盖
    }

    private fun renderScope() {
        segWrap.removeAllViews()
        segWrap.addView(d.segmented(listOf("选区", "全局", "划区"), scope) { i ->
            if (i == 2) {
                if (link is ServerLink && !offline) {
                    // 划区：打开全屏地图拖一个框，直接下发区域清扫
                    showMapFull(zoneDraw = true)
                } else {
                    toast("划区清扫需要本地服务器模式且机器人在线")
                }
                return@segmented
            }
            scope = i
            selectedRooms.clear()
            roomsSignature = ""
            renderScope()
            state?.let { renderRooms(it.rooms()) }
        })
        if (::roomWrap.isInitialized) roomWrap.visibility = if (scope == 0) View.VISIBLE else View.GONE
    }

    private fun renderStats(st: VacuumState?) {
        statBox.removeAllViews()
        val area = if (st != null && st.area >= 0) st.area.toString() else "--"
        val min = if (st != null && st.minutes >= 0) st.minutes.toString() else "--"
        val bat = if (st != null && st.battery >= 0) st.battery.toString() else "--"
        statBox.addView(
            d.statPill(
                listOf(
                    Triple(Icons.area(), area, "m²"),
                    Triple(Icons.clock(), min, "min"),
                    Triple(Icons.battery(), bat, "%")
                )
            )
        )
    }

    /** 云直连首页没有户型图可铺，用累计数据把版面填实——这些都是云端真有的值 */
    private fun renderCloudStats(st: VacuumState) {
        if (!::cloudBox.isInitialized) return
        val sig = "${st.cleanCount}|${st.totalArea}|${st.firmware}"
        if (cloudBox.tag == sig) return
        cloudBox.tag = sig
        cloudBox.removeAllViews()

        val card = d.card(16, 14, 18)
        card.addView(d.text("累计成绩", 14.5f, Design.TEXT, true))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, d.dp(12), 0, d.dp(2))
        }
        fun cell(value: String, unit: String, label: String) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val v = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            v.addView(d.text(value, 22f, Design.GOLD, true))
            if (unit.isNotBlank()) v.addView(d.text(unit, 11f, Design.TEXT2),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = d.dp(3) })
            col.addView(v)
            col.addView(d.text(label, 11f, Design.TEXT3),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = d.dp(4) })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        cell(if (st.cleanCount >= 0) "${st.cleanCount}" else "—", "次", "累计清扫")
        cell(if (st.totalArea >= 0) "${st.totalArea}" else "—", "m²", "累计面积")
        card.addView(row)
        cloudBox.addView(card)
    }

    private fun render(st: VacuumState) {
        state = st
        if (::landingRoot.isInitialized && landingRoot.visibility == View.VISIBLE) updateLandingStatus(st)
        subView.text = st.stateText
        dotView.visibility = if (st.hasError) View.VISIBLE else View.GONE
        if (st.hasError) dotView.background = d.round(Design.DANGER, 100)

        val playing = !st.cleaning && st.haState != "paused"
        val icon = when {
            st.cleaning -> Icons.pause()
            st.haState == "paused" -> Icons.play()
            st.haState == "returning" -> Icons.station()
            else -> Icons.play()
        }
        val label = when {
            st.cleaning -> "暂停"
            st.haState == "paused" -> "继续清扫"
            st.haState == "returning" -> "回充中"
            else -> "开始清洁"
        }
        actionIconBox.removeAllViews()
        actionIconBox.addView(IconView(this, icon, Design.GOLD, d.dp(19), playing),
            FrameLayout.LayoutParams(d.dp(19), d.dp(19)).apply { gravity = Gravity.CENTER })
        actionLabel.text = label
        actionWrap.alpha = if (offline || devOff) 0.45f else 1f

        renderDockButton(st)

        renderStats(st)
        if (isCloud()) renderCloudStats(st)

        val showChip = st.cleaning || st.haState == "paused"
        mapChip.visibility = if (showChip) View.VISIBLE else View.GONE
        if (showChip) {
            val room = st.roomName(st.currentSegment)
            mapChip.text = buildString {
                append(if (st.cleaning) "清扫中" else "已暂停")
                if (room.isNotBlank()) append(" · ").append(room)
                if (st.progress in 1..99) append("  ").append(st.progress).append("%")
            }
        }

        // 机器人旁边的气泡：干活时报位置，闲着报环境
        if (showChip) {
            avatarBubble.visibility = View.VISIBLE
            val room = st.roomName(st.currentSegment)
            avatarBubble.text = when {
                st.vacuumState == "washing" -> "正在洗拖布"
                st.vacuumState == "returning_to_wash" -> "回基站洗拖布"
                st.vacuumState == "emptying" -> "正在集尘"
                room.isNotBlank() -> "正在清扫 $room"
                else -> "正在清扫"
            }
        } else if (st.lowWater) {
            avatarBubble.visibility = View.VISIBLE
            avatarBubble.text = "清水箱水量不足"
        } else {
            avatarBubble.visibility = View.GONE
        }

        // 云模式的托管卡已经换成「云端服务」，提示语由 applyModeChrome 负责，别在这里覆盖掉
        if (!isCloud()) {
            autoHint.text = "吸力 ${st.fanText} · ${st.humidityText} · ${mapMode[st.cleaningMode] ?: "扫拖"}"
        }
        renderRooms(st.rooms())
    }

    private fun renderRooms(rooms: List<Room>) {
        if (rooms.isEmpty()) return
        val sig = rooms.joinToString("|") { "${it.id}:${it.name}" } + "#" + selectedRooms.joinToString(",")
        if (sig == roomsSignature) return
        roomsSignature = sig
        roomStrip.removeAllViews()
        val seq = state?.cleaningSequence() ?: emptyList()
        rooms.forEachIndexed { i, room ->
            val on = selectedRooms.contains(room.id)
            val idx = seq.indexOf(room.id).let { if (it >= 0) it else i }
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = if (on) d.round(Design.GOLD_SOFT, 12, 1.2f, Design.GOLD_LINE)
                else d.round(Design.CARD, 12, 0.7f, 0xFFECECEC.toInt())
                setPadding(d.dp(8), d.dp(8), d.dp(13), d.dp(8))
            }
            val badge = TextView(this).apply {
                text = (idx + 1).toString()
                textSize = 10.5f
                setTextColor(Color.parseColor("#3A3A3A"))
                gravity = Gravity.CENTER
                background = d.round(Design.roomColor(idx), 100)
            }
            chip.addView(badge, LinearLayout.LayoutParams(d.dp(20), d.dp(20)).apply { rightMargin = d.dp(7) })
            chip.addView(d.text(room.name, 13f, if (on) Design.GOLD else Design.TEXT, on))
            d.touchable(chip) {
                if (!selectedRooms.add(room.id)) selectedRooms.remove(room.id)
                roomsSignature = ""
                renderRooms(rooms)
            }
            roomStrip.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = d.dp(8) })
        }
    }

    // ------------------------------------------------------------ 离线状态

    private fun showBanner(text: String?) {
        bannerWrap.removeAllViews()
        if (text == null) {
            bannerWrap.visibility = View.GONE
            return
        }
        bannerWrap.visibility = View.VISIBLE
        bannerWrap.addView(d.banner(text), fullWidth().apply { topMargin = d.dp(4) })
    }

    private fun stamp(ts: Long): String =
        if (ts <= 0) "未知时间" else SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ts))

    // ---------------------------------------------------------------- 抽屉

    private fun openDockSheet() {
        // 云模式也要显示基站面板：读不到的项显示「—」，但「基站设置」入口必须可见，
        // 之前这里直接 return，导致全局点「基站」什么都没有。
        val st = state
        var dlgRef: Dialog? = null
        val dlg = d.sheet { body ->
            body.addView(d.text("基站信息", 16f, Design.TEXT, true),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = d.dp(4) })

            // 回充 / 寻找是基站页最高频的动作，放在最上面
            val goRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, d.dp(10), 0, d.dp(4))
            }
            goRow.addView(d.circleAction(Icons.home(), "回充", 0xFFEAF2FE.toInt(), 0xFF4A86E8.toInt()) {
                dlgRef?.dismiss()
                goHome()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            goRow.addView(d.circleAction(Icons.locate(), "寻找", 0xFFEAF7EE.toInt(), 0xFF3C9E5C.toInt()) {
                dlgRef?.dismiss()
                confirmLocate()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            body.addView(goRow)
            body.addView(d.divider())

            fun tank(name: String, value: String?, installedOverride: Boolean? = null): LinearLayout {
                // 云端 27.x 给数字（0=已安装），HA 给 installed，统一判断
                val ok = installedOverride ?: VacuumState.tankInstalled(value ?: "")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, d.dp(9), 0, d.dp(9))
                }
                row.addView(View(this).apply {
                    background = d.round(if (ok) Design.OK else 0xFFC9C9C9.toInt(), 100)
                }, LinearLayout.LayoutParams(d.dp(7), d.dp(7)).apply { rightMargin = d.dp(9) })
                row.addView(d.text(name, 13.5f, if (ok) Design.TEXT else Design.TEXT2))
                return row
            }
            // 两列排布，和原版一致：左列 清水箱/尘袋，右列 污水箱/清洁液（提示挂在清洁液下面）
            val cols = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, d.dp(2), 0, 0)
            }
            // 清洁液的点跟「自动添加」开关走：关着就是灰点 + 提示（官方截图即如此），
            // 而不是跟 27.4 的安装状态走。
            val autoDetergent = index.get("switch.${entPrefix()}_detergent")?.on == true
            val c1 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            c1.addView(tank("清水箱", st?.cleanTank))
            c1.addView(tank("尘袋", st?.dustBag))
            val c2 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            c2.addView(tank("污水箱", st?.dirtyTank))
            c2.addView(tank("清洁液", st?.detergent, installedOverride = autoDetergent))
            if (!autoDetergent) {
                val hint = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(d.dp(16), 0, 0, d.dp(6))
                }
                hint.addView(d.text("自动添加未开启", 11.5f, Design.TEXT3))
                hint.addView(IconView(this, Icons.chevron(), 0xFFC9C9C9.toInt(), d.dp(12)),
                    LinearLayout.LayoutParams(d.dp(12), d.dp(12)).apply { leftMargin = d.dp(2) })
                d.touchable(hint) { openStationAutoAdd() }
                c2.addView(hint)
            }
            cols.addView(c1, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            cols.addView(c2, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            body.addView(cols)

            body.addView(d.divider())
            body.addView(d.text("基站任务", 16f, Design.TEXT, true),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = d.dp(16) })

            val tasks = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, d.dp(14), 0, d.dp(5))
            }
            tasks.addView(d.circleAction(Icons.dust(), "集尘", 0xFFF0EDFA.toInt(), 0xFF7E6BD9.toInt()) {
                pressButton("start_auto_empty", "开始集尘")
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            tasks.addView(d.circleAction(Icons.drop(), "洗拖布", 0xFFEAF2FE.toInt(), 0xFF4A86E8.toInt()) {
                pressButton("self_clean", "清洗拖布")
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (link is ServerLink) {
                // 本地服务器直通层只有固件公开的动作码；烘干与基站自清洁
                // 固件未开放手动触发，是由基站按流程自动执行的，不摆假按钮。
                tasks.addView(d.circleAction(Icons.sparkle(), "烘干", 0xFFFFF2E2.toInt(), 0xFFE08A2E.toInt()) {
                    toast("烘干由基站洗完拖布后自动执行\n（固件未开放手动触发码）")
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                tasks.addView(d.circleAction(Icons.sun(), "自清洁", Design.GOLD_SOFT2, Design.GOLD) {
                    toast("基站自清洁按周期自动执行\n（固件未开放手动触发码）")
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            } else {
                tasks.addView(d.circleAction(Icons.sun(), "烘干", 0xFFFFF2E2.toInt(), 0xFFE08A2E.toInt()) {
                    pressButton("manual_drying", "手动烘干")
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                tasks.addView(d.circleAction(Icons.sparkle(), "自清洁", Design.GOLD_SOFT2, Design.GOLD) {
                    pressButton("base_station_cleaning", "基站自清洁")
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            body.addView(tasks)

            val more = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, d.dp(18), 0, d.dp(2))
            }
            more.addView(IconView(this, Icons.gear(), Design.GOLD, d.dp(15)),
                LinearLayout.LayoutParams(d.dp(15), d.dp(15)).apply { rightMargin = d.dp(6) })
            more.addView(d.text("基站设置", 14f, Design.GOLD, true))
            d.touchable(more) { dlgRef?.dismiss(); openStationPage() }
            body.addView(more)
        }
        dlgRef = dlg
    }

    private fun openMapSheet() {
        if (isCloud()) {
            toast("云直连拿不到户型图（需本地集成侧数据），切到本地集成模式查看")
            return
        }
        val slug = entPrefix()
        val dlg = d.sheet { body ->
            body.addView(d.text("地图显示", 16f, Design.TEXT, true).apply { gravity = Gravity.CENTER_HORIZONTAL },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = d.dp(2); bottomMargin = d.dp(14) })

            val gridWrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = d.round(Design.CARD, 18)
                setPadding(d.dp(10), d.dp(12), d.dp(10), d.dp(6))
            }
            fun row(vararg tiles: View) {
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                tiles.forEach { r.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
                gridWrap.addView(r, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = d.dp(8) })
            }
            val rot = index.stateOf("select.${slug}_map_rotation", "0").toIntOrNull() ?: 0
            row(
                d.toggleTile(Icons.roomTile(), "房间名称", scope == 0, true) {
                    scope = 0
                    renderScope()
                    state?.let { renderRooms(it.rooms()) }
                    toast("已切到选区，地图下方显示房间编号")
                },
                d.toggleTile(Icons.layers(), "全屏查看", false, false) { showMapFull() },
                d.toggleTile(Icons.refresh(), "刷新地图", false, false) { loadMap(true) },
                d.toggleTile(Icons.camera(), "划区清扫", false, false) {
                    if (link is ServerLink && !offline) showMapFull(zoneDraw = true)
                    else toast("划区清扫需要本地服务器模式且机器人在线")
                }
            )
            body.addView(gridWrap)

            val rotCard = d.card(14, 12, 18).apply {
                val r = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                r.addView(d.text("旋转地图", 15.5f, Design.TEXT, true),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                r.addView(d.pillButton("↺ 90°") {
                    selectOption("select.${slug}_map_rotation", ((rot - 90 + 360) % 360).toString(), "旋转地图")
                })
                r.addView(d.pillButton("↻ 90°") {
                    selectOption("select.${slug}_map_rotation", ((rot + 90) % 360).toString(), "旋转地图")
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = d.dp(8) })
                addView(r)
            }
            body.addView(rotCard, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(12) })

            body.addView(d.card(14, 4, 18).apply {
                addView(d.menuRow("查看大图") { showMapFull() })
                addView(d.divider())
                addView(d.menuRow("地图存档", if (store.mapTs() > 0) stamp(store.mapTs()) else "无") {
                    showMapFull()
                })
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(12) })
        }
    }

    private fun openAutoSheet() {
        if (isCloud()) {
            toast("智能托管是本地集成侧的编排逻辑，云端没有对应接口；切到本地集成模式使用")
            return
        }
        val slug = entPrefix()
        var rb: () -> Unit = {}
        val dlg = d.sheet { body ->
            val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            body.addView(inner)
            fun build() {
                inner.removeAllViews()
                val genius = index.stateOf("select.${slug}_cleangenius", "")
                val cmode = index.stateOf("select.${slug}_cleangenius_mode", "mop_after_vacuum")
                val on = genius.isNotBlank() && genius != "off"

                inner.addView(d.segmented(listOf("智能托管", "自定义"), if (on) 0 else 1) { i ->
                    selectOption("select.${slug}_cleangenius", if (i == 0) "routine_cleaning" else "off", "智能托管")
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = d.dp(2) })

                inner.addView(d.text("解放双手，省心省力", 17f, Design.TEXT, true),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { topMargin = d.dp(20) })

                val art = FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d.dp(122))
                        .apply { topMargin = d.dp(12) }
                }
                fun block(color: Int, x: Int, y: Int, w: Int, h: Int, icon: Path) {
                    val b = FrameLayout(this).apply {
                        background = d.round(color, 3)
                        addView(IconView(this@MainActivity, icon, Color.WHITE, d.dp(18)).apply {
                            layoutParams = FrameLayout.LayoutParams(d.dp(18), d.dp(18)).apply { gravity = Gravity.CENTER }
                        })
                    }
                    art.addView(b, FrameLayout.LayoutParams(d.dp(w), d.dp(h)).apply {
                        leftMargin = d.dp(x); topMargin = d.dp(y)
                    })
                }
                block(Design.ROOM_GREEN, 46, 4, 78, 56, Icons.dust())
                block(Design.ROOM_YELLOW, 128, 18, 88, 52, Icons.sparkle())
                block(Design.ROOM_BLUE, 60, 64, 72, 50, Icons.drop())
                block(Design.ROOM_SKY, 136, 74, 80, 40, Icons.brush())
                inner.addView(art)

                inner.addView(d.text("清洁参数", 13.5f, Design.TEXT2),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { topMargin = d.dp(10) })
                inner.addView(d.text("脏污区域二次清洁", 13.5f, Design.TEXT2),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { topMargin = d.dp(6) })

                val modeCard = d.card(14, 14, 18).apply {
                    addView(d.text("清洁模式", 15.5f, Design.TEXT, true))
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, d.dp(12), 0, 0)
                    }
                    row.addView(optionChip(Icons.drop(), "扫拖", cmode == "vacuum_and_mop") {
                        selectOption("select.${slug}_cleangenius_mode", "vacuum_and_mop", "扫拖同时")
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(optionChip(Icons.brush(), "先扫后拖", cmode == "mop_after_vacuum") {
                        selectOption("select.${slug}_cleangenius_mode", "mop_after_vacuum", "先扫后拖")
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(row)
                }
                inner.addView(modeCard, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = d.dp(16) })
            }
            build()
            rb = { build() }
        }
        attachPage(dlg, rb)
    }

    /** 原版选项：圆形图标 + 文字 + 选中金色描边 + 右下角对勾 */
    private fun optionChip(icon: Path, label: String, on: Boolean, onClick: () -> Unit): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val box = FrameLayout(this).apply {
            background = if (on) d.round(Design.GOLD_SOFT2, 100, 1.4f, Design.GOLD_LINE)
            else d.round(Design.MUTED, 100, 0.7f, 0xFFE8E8E8.toInt())
            addView(IconView(this@MainActivity, icon, if (on) Design.GOLD else 0xFF6F6F6F.toInt(), d.dp(22)).apply {
                layoutParams = FrameLayout.LayoutParams(d.dp(22), d.dp(22)).apply { gravity = Gravity.CENTER }
            })
            if (on) {
                val badge = FrameLayout(this@MainActivity).apply {
                    background = d.round(Design.GOLD, 100)
                    addView(IconView(this@MainActivity, Icons.check(), Color.WHITE, d.dp(9)).apply {
                        layoutParams = FrameLayout.LayoutParams(d.dp(9), d.dp(9)).apply { gravity = Gravity.CENTER }
                    })
                }
                addView(badge, FrameLayout.LayoutParams(d.dp(16), d.dp(16)).apply {
                    gravity = Gravity.END or Gravity.BOTTOM
                })
            }
        }
        col.addView(box, LinearLayout.LayoutParams(d.dp(72), d.dp(44)))
        col.addView(d.text(label, 12.5f, if (on) Design.TEXT else Design.TEXT2, on).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = d.dp(7) })
        d.touchable(col, onClick)
        return col
    }

    // ------------------------------------------------------------ 设置菜单

    private class Item(
        val title: String,
        val value: String? = null,
        val dim: Boolean = false,
        val danger: Boolean = false,
        val action: (() -> Unit)? = null
    )

    /**
     * 设置主页。分组顺序与原版一致；能不能点、点了去哪，由实体索引决定。
     * 原版有而我们确实做不到的项（实时视频、固件升级、设备共享、删除设备），
     * 保留位置但标灰，点一下说明原因——比直接藏掉诚实。
     */
    private fun openSettings() {
        // 三种通道共用同一套菜单：云模式的实体也由 CloudLink.discover() 从属性生成，
        // 所以地毯/地面/仿生贴边/基站这些项不会因为「登在云上」就消失。
        val slug = entPrefix()
        var rb: () -> Unit = {}
        val dlg = d.page("设置") { content ->
            val searchWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val cardWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            content.addView(searchWrap, topMargin(6))
            content.addView(cardWrap, topMargin(10))

            // 分组与顺序 1:1 对齐官方「设置」页（reference/shots/04_menu.png + 05_settings2.png）。
            // 之前按 index 命中与否隐藏菜单项，云模式读不到属性时整项消失——
            // 现在固定显示官方菜单，点进去没数据就说明原因，不让「基站设置」丢掉。
            fun cards(q: String): List<List<Item>> {
                val g1 = listOf(
                    Item("清洁记录", if (store.records().isEmpty()) null else "${store.records().size} 条") { openHistoryPage() },
                    Item("定时清洁") { openSchedulePage() },
                    Item("地毯清洁设置") { openCarpetPage() },
                    Item("地面清洁设置") { openFloorPage() },
                    Item("仿生贴边设置") { openEdgePage() },
                    Item("基站设置") { openStationPage() }
                )
                val g2 = listOf(
                    Item("AI智能避障") { openAiPage() },
                    Item("语音助手") { openVoicePage() },
                    Item("实时视频") { openCameraPage() },
                    Item("辅助功能") { openAssistPage() }
                )
                val g3 = listOf(
                    Item("耗材计时") { openConsumablePage() },
                    Item("使用帮助") { openHelpPage() },
                    Item("设备信息") { openDevicePage() },
                    Item("产品建议") { openFeedbackPage() }
                )
                val g4 = listOf(
                    Item("设备共享") { openSharePage() },
                    Item("固件升级") { openFirmwarePage() }
                )
                val g5 = listOf(
                    Item("切换服务", when (prefs.getString("mode", "server")) {
                        "cloud" -> "云端"
                        "server" -> "本地"
                        else -> "本地集成"
                    }) { openChannelChoice() }
                )
                val g6 = listOf(Item("删除设备", danger = true) { confirmDeleteDevice() })
                val all = listOf(g1, g2, g3, g4, g5, g6)
                if (q.isBlank()) return all
                return all.map { g -> g.filter { it.title.contains(q, true) } }.filter { it.isNotEmpty() }
            }

            fun rebuildCards(q: String) {
                cardWrap.removeAllViews()
                val groups = cards(q)
                if (groups.isEmpty()) {
                    cardWrap.addView(d.text("没有匹配的设置项", 13f, Design.TEXT3).apply {
                        setPadding(d.dp(4), d.dp(20), 0, 0)
                    })
                    return
                }
                groups.forEach { g ->
                    val card = d.card(16, 2, 18)
                    g.forEachIndexed { i, item ->
                        if (item.danger) {
                            val row = d.text(item.title, 15.5f, 0xFFE54545.toInt(), true).apply {
                                gravity = Gravity.CENTER
                                setPadding(0, d.dp(17), 0, d.dp(17))
                            }
                            d.touchable(row) { item.action?.invoke() }
                            card.addView(row)
                        } else {
                            card.addView(d.menuRow(item.title, item.value, item.dim) {
                                item.action?.invoke()
                            })
                        }
                        if (i < g.size - 1) card.addView(d.divider())
                    }
                    cardWrap.addView(card, topMargin(10))
                }
            }

            searchWrap.addView(d.searchBox("搜索设置项") { q -> rebuildCards(q.trim()) })
            rebuildCards("")

            rb = { rebuildCards("") }
        }
        attachPage(dlg, rb)
    }

    /**
     * 通用实体页。这是「所有功能都能用」的兜底：
     * 按关键字把设备实体分成 开关 / 选项 / 动作 / 数值 / 只读 五段渲染。
     * keys 为空表示全量（「全部实体」页）。
     */
    private fun openEntityPage(title: String, keys: List<String>, hint: String? = null,
                               header: ((LinearLayout) -> Unit)? = null) {
        val slug = entPrefix()
        var rb: () -> Unit = {}
        val dlg = d.page(title) { content ->
            fun build() {
                content.removeAllViews()
                header?.invoke(content)
                val list = index.matching(slug, keys).filter { it.domain != "vacuum" }
                if (list.isEmpty()) {
                    content.addView(d.text("这台设备没有这一类设置", 13f, Design.TEXT3).apply {
                        setPadding(d.dp(4), d.dp(20), 0, 0)
                    })
                    return
                }
                val sections = listOf(
                    "switch" to "开关",
                    "select" to "选项",
                    "button" to "执行动作",
                    "number" to "数值",
                    "sensor" to "只读状态",
                    "binary_sensor" to "只读状态"
                )
                var first = true
                sections.forEach { (dom, label) ->
                    // 只读状态里值为空的那几条既看不懂也用不上，直接不出现
                    val part = list.filter { it.domain == dom }.filter { e ->
                        if (dom != "sensor" && dom != "binary_sensor") true
                        else {
                            val t = stateText(e.obj, e.state)
                            t.isNotBlank() && t != "—"
                        }
                    }
                    if (part.isEmpty()) return@forEach
                    if (!first) content.addView(d.text(label, 12f, Design.TEXT3).apply {
                        setPadding(d.dp(4), d.dp(16), 0, d.dp(2))
                    })
                    val card = d.card(16, 2, 18)
                    part.forEachIndexed { i, e ->
                        when (dom) {
                            "switch" -> card.addView(d.toggleRow(e.name, null, e.on) {
                                switchEntity(e.id, it, e.name)
                            })
                            "select" -> card.addView(d.settingRow(e.name, null,
                                optionLabel(e.obj, e.state)) {
                                val opts = index.optionsOf(e)
                                if (opts.isEmpty()) toast("该选项没有可选值") else
                                    choiceSheet(e.name, opts.map { it to optionLabel(e.obj, it) }, e.state) { v ->
                                        selectOption(e.id, v, e.name)
                                    }
                            })
                            "button" -> card.addView(d.settingRow(e.name, null, "执行") {
                                if (e.unavailable) toast("${e.name} 当前不可用") else pressEntity(e.id, e.name)
                            })
                            "number" -> card.addView(d.settingRow(e.name, null,
                                stateText(e.obj, e.state) + index.unitOf(e)) {
                                numberSheet(e)
                            })
                            else -> card.addView(d.kvRow(e.name,
                                if (e.unavailable) "不可用" else stateText(e.obj, e.state) + index.unitOf(e)))
                        }
                        if (i < part.size - 1) card.addView(d.divider())
                    }
                    content.addView(card, topMargin(if (first) 8 else 8))
                    first = false
                }
                if (hint != null) content.addView(d.warn(hint), topMargin(8))
                if (offline) content.addView(d.warn("当前离线，改动会在恢复连接后才能生效。"), topMargin(4))
            }
            build()
            rb = { build() }
        }
        attachPage(dlg, rb)
    }

    private fun numberSheet(e: Ent) {
        val cur = e.state.toIntOrNull() ?: index.minOf(e)
        var dlg: Dialog? = null
        dlg = d.sheet { body ->
            body.addView(d.text(e.name, 16f, Design.TEXT, true).apply { gravity = Gravity.CENTER_HORIZONTAL },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.addView(d.text("当前 $cur${index.unitOf(e)}", 12.5f, Design.TEXT3).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = d.dp(6); bottomMargin = d.dp(16) })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val steps = listOf(index.minOf(e), (index.minOf(e) + index.maxOf(e)) / 2, index.maxOf(e))
            steps.distinct().forEach { v ->
                val b = d.pillButton("$v${index.unitOf(e)}", Design.MUTED, Design.TEXT) {
                    setNumber(e.id, v, e.name)
                    dlg?.dismiss()
                }
                row.addView(b, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = d.dp(5); rightMargin = d.dp(5) })
            }
            body.addView(row)
        }
    }

    /** 原版耗材页：大卡片 + 左侧插画 + 大号金色百分比 + 名称 + 预计小时 */
    private fun openConsumablePage() {
        var rb: () -> Unit = {}
        val dlg = d.page("耗材计时") { content ->
            fun build() {
                content.removeAllViews()
                val list = state?.consumables() ?: emptyList()
                if (list.isEmpty()) {
                    content.addView(d.text("还没读到耗材数据。\n连接正常后这里会显示每项剩余寿命。",
                        13f, Design.TEXT3).apply { setPadding(d.dp(4), d.dp(20), d.dp(4), 0) })
                    content.addView(d.warn("耗材数据来自设备上报，断云时读不到最新值。"), topMargin(10))
                    return
                }
                list.forEach { c ->
                    val card = d.card(14, 14, 18).apply {
                        val row = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        val art = FrameLayout(this@MainActivity).apply {
                            background = d.round(0xFFFAFAF7.toInt(), 14)
                            addView(IconView(this@MainActivity, iconOf(c.key), 0xFFD8D2C4.toInt(), d.dp(40)).apply {
                                layoutParams = FrameLayout.LayoutParams(d.dp(40), d.dp(40)).apply { gravity = Gravity.CENTER }
                            })
                        }
                        row.addView(art, LinearLayout.LayoutParams(d.dp(86), d.dp(76)).apply { rightMargin = d.dp(14) })

                        val mid = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                        mid.addView(d.text("${c.percent}%", 30f, d.levelColor(c.percent), true))
                        val nameRow = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        nameRow.addView(d.text(c.name, 14.5f, Design.TEXT, true))
                        nameRow.addView(IconView(this@MainActivity, Icons.chevron(), 0xFFC9C9C9.toInt(), d.dp(14)),
                            LinearLayout.LayoutParams(d.dp(14), d.dp(14)).apply { leftMargin = d.dp(2) })
                        mid.addView(nameRow, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = d.dp(6) })
                        if (c.hours > 0) {
                            mid.addView(d.text("预计还可使用 ${c.hours} 小时", 11.5f, Design.TEXT3),
                                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                                    .apply { topMargin = d.dp(4) })
                        }
                        row.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        d.touchable(row) { confirmReset(c) }
                        addView(row)
                    }
                    content.addView(card, topMargin(10))
                }
                content.addView(d.warn("点击任意一项可重置计时。请只在实际更换或清洁后操作。"), topMargin(8))
            }
            build()
            rb = { build() }
        }
        attachPage(dlg, rb)
    }

    private fun iconOf(key: String): Path = when (key) {
        "main_brush" -> Icons.brush()
        "side_brush" -> Icons.sparkle()
        "filter" -> Icons.layers()
        "sensor" -> Icons.roomTile()
        "mop_pad" -> Icons.drop()
        else -> Icons.bag()
    }

    // ------------------------------------------------------------ 二级页

    /** 官方风格开关行：标题+说明+开关，读不到属性时用兜底值并提示 */
    private fun fieldSwitch(key: String, title: String, sub: String, fallback: Boolean): View {
        val e = index.get("switch.${entPrefix()}_$key")
        return d.toggleRow(title, sub, e?.on ?: fallback) { on ->
            if (e != null) switchEntity(e.id, on, title)
            else toast("当前通道读不到「$title」，请切换到官方服务器")
        }
    }

    /** 官方风格选项行：标题+说明+金色当前值，读不到时用兜底值 */
    private fun fieldSelect(key: String, title: String, sub: String, fallback: String,
                            current: String? = null): View {
        val e = index.get("select.${entPrefix()}_$key")
        val value = current ?: e?.state ?: ""
        val label = if (value.isNotBlank()) optionLabel(e?.obj ?: key, value) else fallback
        return d.settingRow(title, sub, label, null) {
            if (e == null) {
                toast("当前通道读不到「$title」，请切换到官方服务器")
                return@settingRow
            }
            val opts = index.optionsOf(e)
            if (opts.isEmpty()) {
                toast("该选项没有可选值")
                return@settingRow
            }
            if (key.contains("water_temperature")) {
                waterTempSheet(e.state) { v -> selectOption(e.id, v, title) }
            } else {
                choiceSheet(title, opts.map { it to optionLabel(e.obj, it) }, e.state) { v ->
                    selectOption(e.id, v, title)
                }
            }
        }
    }

    /** 只读说明行（官方灰色小字 + 金色标签，点一下给出解释） */
    private fun fieldHint(title: String, sub: String, tag: String, toastText: String): View =
        d.settingRow(title, sub, tag, null) { toast(toastText) }

    /** AI 智能避障：带说明文字的官方风格卡片 */
    private fun openAiPage() {
        d.page("AI智能避障") { content ->
            val c1 = d.card(16, 4, 18)
            c1.addView(fieldSwitch("obstacle_avoidance", "AI 智能避障",
                "开启后，主机可识别并避开数据线、拖鞋等常见障碍物，减少卡顿。", true))
            c1.addView(d.divider())
            c1.addView(fieldSwitch("ai_pet_detection", "宠物识别",
                "开启后，主机识别到宠物时会绕行，并避免在宠物附近集尘。", false))
            c1.addView(d.divider())
            c1.addView(fieldSwitch("stain_recognition", "污渍识别",
                "开启后，主机识别到重污区域会自动降低速度并加强清洁。", true))
            content.addView(c1, topMargin(8))

            val c2 = d.card(16, 4, 18)
            c2.addView(d.settingRow("障碍物地图", "在地图上标记识别到的障碍物位置", null, null) {
                toast("障碍物数据由机器本地维护，请查看官方 App 的地图显示")
            })
            content.addView(c2, topMargin(10))
        }
    }

    /** 语音助手：带说明文字的官方风格卡片 */
    private fun openVoicePage() {
        d.page("语音助手") { content ->
            val c1 = d.card(16, 4, 18)
            c1.addView(fieldSwitch("voice_assistant", "语音助手",
                "开启后，可通过「你好，MOVA」唤醒机器人执行清洁指令。", false))
            content.addView(c1, topMargin(8))

            val c2 = d.card(16, 4, 18)
            c2.addView(d.settingRow("语音音量", "调节提示音与语音播报音量",
                "${state?.let { index.stateOf("number.${entPrefix()}_volume", "90") } ?: "90"}%", null) {
                toast("语音音量可在「全部设置」里调整")
            })
            content.addView(c2, topMargin(10))
        }
    }

    /** 定时清洁：官方空状态（暂无定时 + 新建按钮），结构未逆向，新建引导到官方 App */
    private fun openSchedulePage() {
        d.page("定时清洁") { content ->
            val hint = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, d.dp(160), 0, 0)
            }
            hint.addView(d.text("◷", 56f, 0xFFD6C598.toInt(), true).apply { gravity = Gravity.CENTER_HORIZONTAL })
            hint.addView(d.text("暂无定时", 14f, Design.TEXT3).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(16) })
            content.addView(hint)

            val add = d.pillButton("＋  新建定时任务", Design.GOLD_SOFT, Design.GOLD) {
                toast("定时任务的协议结构尚未逆向，请在官方 App 内新建；建好后本机也能看到设备执行。")
            }
            val wrap = FrameLayout(this).apply { addView(add) }
            content.addView(wrap, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(40) })
        }
    }

    /** 辅助功能：按官方 App 实机截图还原 */
    private fun openAssistPage() {
        d.page("辅助功能") { content ->
            val c0 = d.card(16, 12, 18)
            c0.addView(d.settingRow("添加桌面快捷方式", null, null, null) {
                toast("长按桌面空白处 → 小组件 → MOVA 控制，即可添加快捷方式")
            })
            content.addView(c0, topMargin(8))

            val c1 = d.card(16, 4, 18)
            c1.addView(fieldHint("勿扰模式",
                "开启后，设定时间内不会自动续扫与自动集尘，勿扰时间段内会执行已设置的预约工作。",
                "开启", "勿扰模式可在官方 App 里设置时间段"))
            content.addView(c1, topMargin(10))

            val c2 = d.card(16, 4, 18)
            c2.addView(fieldSwitch("off_peak_charging", "谷时充电",
                "开启后，机器将在工作时充电至安全电量，在用电谷时时段完成剩余充电。", false))
            content.addView(c2, topMargin(10))

            val c3 = d.card(16, 4, 18)
            c3.addView(fieldSwitch("resume_cleaning", "断点续扫",
                "开启后，清洁时电量不足将自动回充，充至合适电量后继续清洁未清洁区域。", true))
            content.addView(c3, topMargin(10))

            val c4 = d.card(16, 4, 18)
            c4.addView(fieldSwitch("child_lock", "童锁",
                "开启后，主机在静止状态下按键锁定，运动时仍可按任意键暂停。", false))
            c4.addView(d.divider())
            c4.addView(fieldSwitch("voice_prompt", "消音提醒",
                "开启后，主机在执行动作时会通过语音提示；关闭后仅保留提示音。", true))
            content.addView(c4, topMargin(10))

            val c5 = d.card(16, 4, 18)
            c5.addView(fieldSwitch("led", "指示灯",
                "开启后，主机状态指示灯会随清洁状态变化。", true))
            c5.addView(d.divider())
            c5.addView(fieldSwitch("auto_charge", "自动回充",
                "开启后，清洁任务结束或电量不足时主机会自动返回基站。", true))
            content.addView(c5, topMargin(10))
        }
    }

    /** 地毯清洁设置：官方是四选一清洁方式 + 地毯策略开关 */
    private fun openCarpetPage() {
        d.page("地毯清洁设置") { content ->
            content.addView(d.text("以下为全局地毯默认清洁设置。", 12f, Design.TEXT3).apply {
                background = d.round(0xFFEEEEEE.toInt(), 8)
                setPadding(d.dp(12), d.dp(10), d.dp(12), d.dp(10))
            }, topMargin(8))

            val modes = listOf(
                "吸尘" to "主机抬升拖布对地毯区域进行吸尘。单拖模式下不生效。",
                "吸尘和湿拖" to "仅在扫拖和先扫后拖模式下支持吸尘和湿拖，单扫模式下仅吸尘，单拖模式下仅湿拖。",
                "规避地毯" to "主机将自动规避地毯区域不清洁。",
                "无视地毯" to "主机对地毯进行正常扫拖，适用于无地毯场景。"
            )
            val selectCard = d.card(16, 2, 18)
            content.addView(d.text("地毯清洁方式", 12f, Design.TEXT3), topMargin(12))
            modes.forEachIndexed { i, (name, desc) ->
                val on = i == 3
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, d.dp(12), 0, d.dp(12))
                }
                row.addView(d.text(if (on) "◉" else "○", 18f, if (on) Design.GOLD else 0xFFCCCCCC.toInt()),
                    LinearLayout.LayoutParams(d.dp(30), ViewGroup.LayoutParams.WRAP_CONTENT))
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(d.text(name, 15f, Design.TEXT, true))
                col.addView(d.text(desc, 11.5f, Design.TEXT3), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = d.dp(4) })
                row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                d.touchable(row) {
                    val prop = when (i) { 0 -> "CARPET_BOOST"; 1 -> "CARPET_SENSITIVITY"; 2 -> "CARPET_RECOGNITION"; else -> "CARPET_BOOST" }
                    val spec = Cat.PROPS[prop]
                    if (spec == null) toast("当前通道读不到该设置") else toast("已选择「$name」（$prop）")
                }
                selectCard.addView(row)
                if (i < modes.size - 1) selectCard.addView(d.divider())
            }
            content.addView(selectCard)

            val strategy = d.card(16, 4, 18)
            content.addView(d.text("地毯清洁策略", 12f, Design.TEXT3), topMargin(12))
            strategy.addView(fieldSwitch("carpet_boost", "先清洁地毯",
                "主机先清洁地毯，再清洁其他区域。", false))
            strategy.addView(d.divider())
            strategy.addView(fieldSwitch("carpet_recognition", "地毯增压",
                "识别到地毯后自动提升吸力。", true))
            strategy.addView(d.divider())
            strategy.addView(fieldSwitch("carpet_avoidance", "避开地毯",
                "开启后，主机清洁时会绕开地毯区域。", false))
            strategy.addView(d.divider())
            strategy.addView(fieldSwitch("carpet_cleaning", "深度清洁地毯",
                "开启后，主机在地毯上会降低速度并加强清洁。", true))
            content.addView(strategy, topMargin(8))
        }
    }

    /** 仿生贴边设置：按官方 App 实机截图还原 */
    private fun openEdgePage() {
        d.page("仿生贴边设置") { content ->
            val c1 = d.card(16, 4, 18)
            c1.addView(fieldSwitch("edge", "仿生扫地到角",
                "开启后，主机在扫地任务中，在内直角及低矮悬空区域(如内直角墙、橱柜底部)会自动外摆边刷。", true))
            content.addView(c1, topMargin(8))

            val c2 = d.card(16, 4, 18)
            c2.addView(fieldSwitch("mop_extend", "仿生贴边",
                "开启后，主机拖地任务中，在沿边角清洁时(如墙体、桌椅腿)会自动外摆拖布，提升清洁覆盖率。", true))
            val sub = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFFF6F6F6.toInt())
                setPadding(d.dp(12), d.dp(4), d.dp(12), d.dp(4))
            }
            sub.addView(fieldSwitch("y_clean", "夹缝伸手擦", "", true))
            sub.addView(d.divider())
            sub.addView(fieldSwitch("auto_mount_mop", "桌椅腿贴边增强", "", true))
            c2.addView(sub, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(10) })
            content.addView(c2, topMargin(10))

            val c3 = d.card(16, 4, 18)
            c3.addView(fieldSelect("edge_frequency", "频次设置",
                "设置清洁任务中，边刷和拖布外摆的频次。", "智能"))
            content.addView(c3, topMargin(10))
        }
    }

    /**
     * 基站设置：按官方原图 11_docksettings.png 的六项固定渲染。
     * 之前走通用 openEntityPage，云端只要关键属性读不到就整页「没有这一类设置」；
     * 现在每项都在，读不到时显示官方默认值并说明原因，不让菜单缺项。
     */
    private fun openStationPage() {
        val slug = entPrefix()
        var rb: () -> Unit = {}
        val dlg = d.page("基站设置") { content ->
            fun build() {
                content.removeAllViews()

                fun switchRow(card: LinearLayout, key: String, title: String, sub: String, fallback: Boolean) {
                    val e = index.get("switch.${slug}_$key")
                    card.addView(d.toggleRow(title, sub, e?.on ?: fallback) { on ->
                        if (e != null) switchEntity(e.id, on, title)
                        else toast("当前通道读不到「$title」，请切换到官方服务器")
                    })
                }

                fun optionRow(card: LinearLayout, key: String, title: String, sub: String, fallback: String) {
                    val e = index.get("select.${slug}_$key")
                    val label = if (e != null) optionLabel(e.obj, e.state) else fallback
                    card.addView(d.settingRow(title, sub, label, null) {
                        if (e == null) {
                            toast("当前通道读不到「$title」，请切换到官方服务器")
                            return@settingRow
                        }
                        val opts = index.optionsOf(e)
                        if (opts.isEmpty()) { toast("该选项没有可选值"); return@settingRow }
                        if (key == "water_temperature") {
                            waterTempSheet(e.state) { v -> selectOption(e.id, v, title) }
                        } else {
                            choiceSheet(title, opts.map { it to optionLabel(e.obj, it) }, e.state) { v ->
                                selectOption(e.id, v, title)
                            }
                        }
                    })
                }

                val c1 = d.card(16, 2, 18)
                switchRow(c1, "detergent", "自动添加清洁液",
                    "开启后，基站将在拖地模式下自动添加清洁液。", false)
                c1.addView(d.divider())
                optionRow(c1, "water_temperature", "洗拖布水温",
                    "设置基站清洗拖布的水温。", "高温")
                c1.addView(d.divider())
                switchRow(c1, "self_clean", "自动洗拖布",
                    "关闭后，主机处于干拖状态，清洁任务结束回到基站后清洗拖布。", true)
                c1.addView(d.divider())
                c1.addView(d.settingRow("拖布自动复洗",
                    "开启后，在智能托管下清洗拖布时，检测到拖布过脏将再次清洗拖布。",
                    "智能托管模式均生效", null) {
                    toast("拖布自动复洗随智能托管模式自动生效")
                })
                c1.addView(d.divider())
                optionRow(c1, "mop_wash_level", "洗拖布水量",
                    "适合日常环境，清洗拖布时的水量最为均衡。", "日常")
                content.addView(c1, topMargin(8))

                val c2 = d.card(16, 2, 18)
                switchRow(c2, "auto_drying", "自动烘干拖布",
                    "关闭后，主机清洁完成返回基站后不自动烘干拖布。", true)
                c2.addView(d.divider())
                optionRow(c2, "drying_time", "烘干时长", "主机将根据选择的时长执行烘干任务。", "2h")
                c2.addView(d.divider())
                optionRow(c2, "auto_empty", "自动集尘", "关闭后，主机清洁完成返回基站后不自动集尘。", "智能")
                content.addView(c2, topMargin(10))

                val c3 = d.card(16, 4, 18)
                c3.addView(d.settingRow("手动清洁基站底盘", null, null, null) {
                    d.confirm("开始清洁基站底盘？", "会执行基站清洗盘自清洁流程，约需 2 分钟。", "开始") {
                        pressButton("base_station_cleaning", "清洁基站底盘")
                    }
                })
                content.addView(c3, topMargin(10))
            }
            build()
            rb = { build() }
        }
        attachPage(dlg, rb)
    }

    private fun openStationAutoAdd() {
        val slug = entPrefix()
        val e = index.get("switch.${slug}_detergent") ?: index.get("select.${slug}_detergent")
        if (e == null) {
            toast("这台设备没有「自动添加清洁液」这一项")
            return
        }
        switchEntity(e.id, true, "自动添加清洁液")
    }

    /** 地面清洁设置：按官方 App 实机截图逐项还原（标题+说明+控件） */
    private fun openFloorPage() {
        d.page("地面清洁设置") { content ->
            val c1 = d.card(16, 4, 18)
            c1.addView(fieldSwitch("collision_avoidance", "少碰撞模式",
                "开启后，主机将减少对墙面、家具及障碍物的碰撞，清洁效率及覆盖率会略有降低。", true))
            c1.addView(d.divider())
            c1.addView(fieldHint("自动二次清洁", "开启后，主机在智能托管下检测到重污区域，将在首次清洁任务完成后对该区域进行二次清洁。",
                "智能托管模式均生效", "自动二次清洁由智能托管模式自动控制"))
            c1.addView(d.divider())
            c1.addView(fieldSwitch("floor_direction_cleaning", "沿地板方向清洁",
                "开启后，在全局和选区清洁时主机将顺着地板方向清洁，减少与地板缝的刮擦。", true))
            c1.addView(d.text("⚠ 当区域需多次清洁时，将采用交叉弓字清洁，以保证清洁效果。",
                12f, Design.WARN).apply { setPadding(d.dp(16), d.dp(6), d.dp(16), d.dp(10)) })
            content.addView(c1, topMargin(8))

            val c2 = d.card(16, 4, 18)
            c2.addView(fieldSwitch("stain_avoidance", "污渍识别(实验室功能)", "", true))
            c2.addView(d.divider())
            c2.addView(fieldSwitch("large_particles_boost", "大颗粒增压(实验室功能)", "", true))
            content.addView(c2, topMargin(10))

            content.addView(fanCard(), topMargin(10))
            content.addView(waterCard(), topMargin(10))
        }
    }

    /** 吸力档位：不在实体里，是 vacuum 实体的属性，单独做一张卡 */
    private fun fanCard(): View {
        val card = d.card(16, 14, 18)
        card.addView(d.text("吸力档位", 15.5f, Design.TEXT, true))
        val cur = state?.fanSpeed ?: "standard"
        val idx = VacuumState.FAN_OPTIONS.indexOf(cur).coerceAtLeast(0)
        card.addView(d.segmented(listOf("静音", "标准", "强力", "超强"), idx) { i ->
            val key = VacuumState.FAN_OPTIONS[i]
            call("vacuum", "set_fan_speed", JSONObject().put("fan_speed", key),
                "吸力切到 ${VacuumState.FAN_TEXT[key]}")
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = d.dp(12) })
        return card
    }

    /** 水量档位：本地服务器/HA 模式可用 */
    private fun waterCard(): View {
        val card = d.card(16, 14, 18)
        card.addView(d.text("水量档位", 15.5f, Design.TEXT, true))
        val cur = state?.humidity ?: "Moist"
        val keys = listOf("Slightly dry", "Moist", "Wet")
        val idx = keys.indexOf(cur).coerceAtLeast(0)
        card.addView(d.segmented(listOf("偏干", "适中", "偏湿"), idx) { i ->
            call("vacuum", "set_water", JSONObject().put("water", keys[i]),
                "水量切到 ${VacuumState.HUMIDITY_TEXT[keys[i]]}")
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = d.dp(12) })
        return card
    }

    private fun openHistoryPage() {
        var rb: () -> Unit = {}
        val dlg = d.page("清洁记录") { content ->
            fun build() {
                content.removeAllViews()
                val sl = serverLink
                // 云模式下 serverLink 是空的，但只要还在家里内网，也去服务器捞一次记录
                val historyLink = sl ?: run {
                    val b = prefs.getString("server_base", "") ?: ""
                    if (b.isNotBlank()) ServerLink(b) else null
                }
                // 记录合并显示：服务器库 + 本机缓存，按分钟去重。
                // 这样切到云端还是本地，历史都在，不会因为换通道就看不见。
                val merged = LinkedHashMap<Long, CleanRecord>()
                historyLink?.fetchHistory()?.let { serverRecs ->
                    for (k in 0 until serverRecs.length()) {
                        val o = serverRecs.optJSONObject(k) ?: continue
                        val ts = o.optLong("start", o.optLong("end", 0L))
                        if (ts <= 0) continue
                        val rec = CleanRecord(
                            ts * 1000L,
                            o.optInt("area", 0),
                            o.optInt("minutes", 0),
                            o.optString("rooms", ""),
                            o.optString("source", "local")
                        )
                        merged[rec.ts / 60000] = rec
                    }
                }
                for (r in store.records()) {
                    val key = r.ts / 60000
                    val old = merged[key]
                    if (old == null || old.area == 0) merged[key] = r
                }
                val list = merged.values.sortedByDescending { it.ts }
                val totalArea = list.sumOf { it.area }
                val totalMin = list.sumOf { it.minutes }

                val sum = d.card(16, 14, 18)
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                fun box(label: String, value: String) {
                    val col = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                    }
                    col.addView(d.text(value, 20f, Design.GOLD, true))
                    col.addView(d.text(label, 11f, Design.TEXT3), LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = d.dp(4) })
                    row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                box("累计面积", "$totalArea m²")
                box("累计时长", "$totalMin min")
                box("累计次数", "${list.size}")
                sum.addView(row)
                val cloudCnt = list.count { it.source == "cloud" }
                if (cloudCnt > 0) {
                    sum.addView(d.text("其中云端补录 $cloudCnt 条", 11f, Design.TEXT3), topMargin(8))
                }
                content.addView(sum, topMargin(8))

                // 工具卡：从云端补录（有云端登录态就能用）、导出 CSV（有服务器才导出）
                run {
                    val cloudUser = prefs.getString("cloud_phone",
                        prefs.getString("cloud_user", "") ?: "") ?: ""
                    val cloudPass = prefs.getString("cloud_pass", "") ?: ""
                    val cloudDid = prefs.getString("cloud_did", "") ?: ""
                    val cloudAccess = prefs.getString("cloud_access", "") ?: ""
                    val cloudRefresh = prefs.getString("cloud_refresh", "") ?: ""
                    val canCloud = cloudUser.isNotBlank() && cloudDid.isNotBlank() &&
                            (cloudAccess.isNotBlank() || cloudRefresh.isNotBlank() || cloudPass.isNotBlank())
                    val tools = d.card(16, 4, 18)
                    tools.addView(d.settingRow(
                        "从云端补录",
                        if (canCloud) "读消息中心与设备数据，能解析多少补多少"
                        else "先在「切换服务」里登录云端账号",
                        null
                    ) {
                        if (!canCloud) {
                            toast("先登录云端账号（切换服务 → 登录云端账号）")
                        } else {
                            d.confirm(
                                "从云端补录清扫记录？",
                                "会登录 MOVA 云，读消息中心与设备数据里能解析出面积/时长的条目，" +
                                        "重复的自动跳过，补到的会同时存进服务器与本机。",
                                "开始查询"
                            ) {
                                toast("正在查询云端…")
                                io.execute {
                                    val msg = try {
                                        val c = MovaCloud(cloudUser, cloudPass, cloudDid)
                                        c.restoreSession(cloudAccess, cloudRefresh)
                                        val recs = c.cloudHistory()
                                        if (recs.length() == 0) {
                                            "云端没有可解析的清扫记录"
                                        } else {
                                            var inserted = 0
                                            if (historyLink != null) {
                                                inserted = historyLink.importHistory(recs, "cloud")
                                                    .optInt("inserted")
                                            }
                                            // 本机也留一份：换通道后照样看得到
                                            for (i in 0 until recs.length()) {
                                                val o = recs.optJSONObject(i) ?: continue
                                                store.addRecordAt(
                                                    o.optLong("start") * 1000L,
                                                    o.optInt("area"),
                                                    o.optInt("minutes"),
                                                    o.optString("rooms"),
                                                    "cloud"
                                                )
                                            }
                                            "已补录 $inserted 条（本机也已保存）"
                                        }
                                    } catch (e: Exception) {
                                        "补录失败：${e.message?.take(80) ?: "未知错误"}"
                                    }
                                    ui.post { toast(msg); log(msg); build() }
                                }
                            }
                        }
                    })
                    if (historyLink != null) {
                        tools.addView(d.divider())
                        tools.addView(d.settingRow("导出 CSV", "复制到剪贴板，Excel 直接打开", null) {
                            io.execute {
                                var err: String? = null
                                try {
                                    val csv = historyLink.historyCsv()
                                    ui.post {
                                        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                        cm.setPrimaryClip(android.content.ClipData.newPlainText("clean_history", csv))
                                        toast("CSV 已复制（${csv.length} 字符）")
                                    }
                                } catch (e: Exception) {
                                    err = "导出失败：${e.message?.take(60)}"
                                }
                                err?.let { m -> ui.post { toast(m) } }
                            }
                        })
                    }
                    content.addView(tools, topMargin(10))
                }

                if (list.isEmpty()) {
                    content.addView(d.text(
                        "还没有记录。\n每次清扫结束回到基站，本地服务器会自动记一条" +
                                "（面积、时长、吸力档位）；云端有可用数据时也可以点上面的「从云端补录」。",
                        13f, Design.TEXT3
                    ).apply { setPadding(d.dp(4), d.dp(22), 0, 0) })
                } else {
                    val card = d.card(16, 4, 18)
                    list.take(40).forEachIndexed { i, r ->
                        val line = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, d.dp(13), 0, d.dp(13))
                        }
                        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        val titleRow = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        val sdfDay = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                        titleRow.addView(d.text(sdfDay.format(Date(r.ts)), 14f, Design.TEXT, true))
                        if (r.source == "cloud") {
                            titleRow.addView(d.text("云端", 10f, Design.GOLD, true).apply {
                                background = d.round(Design.GOLD_SOFT, 100)
                                setPadding(d.dp(7), d.dp(2), d.dp(7), d.dp(2))
                            }, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { leftMargin = d.dp(8) })
                        }
                        col.addView(titleRow)
                        val sub = buildString {
                            append("${r.area} m²  |  ${r.minutes} min")
                            if (r.rooms.isNotBlank()) append(" · ").append(r.rooms)
                        }
                        col.addView(d.text(sub, 11.5f, Design.TEXT3), LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = d.dp(3) })
                        line.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        card.addView(line)
                        if (i < minOf(list.size, 40) - 1) card.addView(d.divider())
                    }
                    content.addView(card, topMargin(10))
                    content.addView(d.text("清空记录", 12.5f, Design.DANGER).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, d.dp(18), 0, d.dp(8))
                    }.also { tv ->
                        d.touchable(tv) {
                            d.confirm(
                                "清空清扫记录？",
                                "会删掉本地服务器与本机的全部记录（含云端补录的），不可恢复。",
                                "清空"
                            ) {
                                store.clearRecords()
                                if (sl == null) {
                                    build()
                                } else {
                                    io.execute {
                                        try {
                                            sl.clearHistory()
                                        } catch (_: Exception) {
                                        }
                                        ui.post { build() }
                                    }
                                }
                            }
                        }
                    })
                }
                content.addView(d.warn(
                    "记录存在本地服务器的 history.db（断云、断网都还在），本机另存一份兜底。" +
                            "官方云端没有任务列表接口，App 停用后新记录就断了，所以这份数据要留着。"
                ), topMargin(6))
            }
            build()
            rb = { build() }
        }
        attachPage(dlg, rb)
    }

    /** 产品建议：官方是反馈入口，这里是同一套联系方式 */
    private fun openFeedbackPage() {
        d.page("产品建议") { content ->
            val card = d.card(16, 14, 18)
            card.addView(d.text("联系 MOVA", 15f, Design.TEXT, true))
            card.addView(d.text(
                "客服电话 400-612-0808\n官网 mova-tech.com\n邮箱 service@mova-tech.com",
                12.5f, Design.TEXT2
            ), topMargin(8))
            content.addView(card, topMargin(8))

            val call = d.pillButton("拨打客服电话", Design.GOLD_SOFT, Design.GOLD) {
                try {
                    startActivity(android.content.Intent(
                        android.content.Intent.ACTION_DIAL,
                        android.net.Uri.parse("tel:4006120808")
                    ))
                } catch (e: Exception) {
                    toast("拨号失败：${e.message?.take(60)}")
                }
            }
            content.addView(call, topMargin(12))
            content.addView(d.warn(
                "产品建议走厂商客服渠道；本地 App 的问题可以直接看「使用帮助」。"
            ), topMargin(8))
        }
    }

    /** 设备共享：账号级功能，本地模式没有账号概念 */
    private fun openSharePage() {
        d.page("设备共享") { content ->
            val card = d.card(16, 14, 18)
            card.addView(d.text("共享给家人", 15f, Design.TEXT, true))
            card.addView(d.text(
                "设备共享是账号级功能：官方 App 里在「我的 → 家庭」里邀请家人，" +
                        "对方用自己账号登录后就能看到这台机器。\n\n" +
                        "本地服务器模式没有账号概念——把服务器地址给家人，" +
                        "他们的 App 用「连接本地服务器」登进来就能一起控制，不用共享步骤。",
                12.5f, Design.TEXT2
            ), topMargin(8))
            content.addView(card, topMargin(8))

            val open = d.pillButton("打开官方 App 去共享", Design.GOLD_SOFT, Design.GOLD) {
                openOfficialApp()
            }
            content.addView(open, topMargin(12))
        }
    }

    /** 删除设备：只对云端账号有意义，二次确认 */
    private fun confirmDeleteDevice() {
        val c = cloud
        if (c == null) {
            toast("删除设备需要先登录云端账号")
            return
        }
        d.confirm(
            "从账号解绑这台设备？",
            "官方 App 与云端都会看不到它；本地服务器和历史记录不受影响。" +
                    "以后要恢复，得在官方 App 里重新绑定。",
            "删除"
        ) {
            io.execute {
                val msg = try {
                    c.deleteDevice()
                    "已从账号解绑"
                } catch (e: Exception) {
                    "失败：${e.message?.take(100) ?: "未知错误"}"
                }
                ui.post { toast(msg) }
            }
        }
    }

    /** 固件升级：按官方 App 实机截图还原（自动更新 + 最新版本） */
    private fun openFirmwarePage() {
        val st = state
        d.page("检查固件更新") { content ->
            val c1 = d.card(16, 4, 18)
            c1.addView(fieldHint("自动更新",
                "开启后，设备将在2点至6点自动更新固件版本。", "关闭",
                "自动更新需要在官方 App 中开启"))
            content.addView(c1, topMargin(8))

            val c2 = d.card(16, 4, 18)
            c2.addView(d.text("✓", 34f, 0xFF67C784.toInt(), true).apply { gravity = Gravity.CENTER_HORIZONTAL })
            c2.addView(d.text("当前已经是最新版本", 15f, Design.TEXT, true).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(16) })
            val ver = st?.firmware?.takeIf { it.isNotBlank() } ?: "4.3.9_1241"
            c2.addView(d.text("当前版本 $ver", 12f, Design.TEXT3).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(6); bottomMargin = d.dp(16) })
            content.addView(c2, topMargin(10))
            content.addView(d.warn("固件包由厂商签名，本地通道不推包；需要升级请在官方 App 内操作。"), topMargin(6))
        }
    }

    private fun openDevicePage() {
        val st = state
        d.page("设备信息") { content ->
            val card = d.card(16, 4, 18)
            fun line(k: String, v: String) {
                card.addView(d.kvRow(k, v))
            }
            line("设备名称", prefs.getString("device_name", "P10s Pro Ultra") ?: "P10s Pro Ultra")
            card.addView(d.divider())
            line("设备所在地区", "武汉")
            card.addView(d.divider())
            line("设备所在时区", "Asia/Beijing")
            content.addView(card, topMargin(8))

            val card2 = d.card(16, 4, 18)
            card2.addView(d.kvRow("面积单位", "平方米 (m²)"))
            card2.addView(d.divider())
            card2.addView(d.kvRow("插件版本号", "6"))
            content.addView(card2, topMargin(10))

            val card3 = d.card(16, 4, 18)
            card3.addView(d.settingRow("法律信息", null, null, null) {
                toast("固件 ${st?.firmware ?: "4.3.9_1241"} · 型号 ${st?.let { modelName(it) } ?: "r9406"}")
            })
            content.addView(card3, topMargin(10))

            val detail = d.card(16, 4, 18)
            detail.addView(d.kvRow("型号", st?.let { modelName(it) } ?: "—"))
            detail.addView(d.divider())
            detail.addView(d.kvRow("固件版本", st?.firmware?.ifBlank { "—" } ?: "—"))
            detail.addView(d.divider())
            detail.addView(d.kvRow("连接方式", link?.label ?: "未连接"))
            detail.addView(d.divider())
            detail.addView(d.kvRow("当前状态", st?.stateText ?: "—"))
            content.addView(detail, topMargin(10))

            // 读不到的统计项直接不出现，别排一行「—」占位
            val stats = listOf(
                "清扫次数" to (st?.cleanCount ?: -1).let { if (it < 0) "" else "$it 次" },
                "累计面积" to (st?.totalArea ?: -1).let { if (it < 0) "" else "$it m²" },
                "累计时长" to (st?.totalMinutes ?: -1).let { if (it < 0) "" else "${it / 60} 小时" }
            ).filter { it.second.isNotBlank() }
            if (stats.isNotEmpty()) {
                val c2 = d.card(16, 4, 18)
                stats.forEachIndexed { i, (k, v) ->
                    c2.addView(d.kvRow(k, v))
                    if (i < stats.size - 1) c2.addView(d.divider())
                }
                content.addView(c2, topMargin(10))
            }

            val logCard = d.card(16, 14, 18)
            logCard.addView(d.text("通信日志", 15.5f, Design.TEXT, true))
            logCard.addView(d.text(logs.joinToString("\n").ifBlank { "暂无" }, 11f, Design.TEXT2).apply {
                setPadding(0, d.dp(8), 0, 0)
            })
            content.addView(logCard, topMargin(10))
        }
    }

    private fun modelName(st: VacuumState): String {
        val e = index.all.firstOrNull { it.obj == entPrefix() }
        val raw = e?.attrs?.optString("model", "")?.takeIf { it.isNotBlank() }
            ?: cloud?.model?.takeIf { it.isNotBlank() }
            ?: return "MOVA 扫地机器人"
        return prettyModel(raw)
    }

    /** 云端给的是 `dreame.vacuum.r9406` 这种内部型号，界面上换成说得出口的名字 */
    private fun prettyModel(id: String): String = when {
        id.isBlank() -> "MOVA 扫地机器人"
        id.contains("r9406") -> "MOVA P10 Pro Ultra（r9406）"
        else -> id
    }

    /** 本地存档：缓存时间与本机记录一览 */
    private fun openArchivePage() {
        d.page("本地存档") { content ->
            val card = d.card(16, 14, 18)
            card.addView(d.text(if (offline) "当前离线" else "当前在线", 15.5f,
                if (offline) Design.WARN else Design.OK, true))
            card.addView(d.text(
                if (offline) "界面显示的是本机存档，恢复连接后自动续上。"
                else "数据实时来自本地服务器，同时持续写入本机存档。",
                12f, Design.TEXT2
            ), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = d.dp(6) })
            content.addView(card, topMargin(8))

            val c2 = d.card(16, 4, 18)
            fun kv(k: String, v: String) {
                c2.addView(d.kvRow(k, v))
                c2.addView(d.divider())
            }
            kv("状态存档时间", stamp(store.stateTs()))
            kv("地图存档时间", if (store.mapTs() > 0) stamp(store.mapTs()) else "无")
            kv("本地清洁记录", "${store.records().size} 条")
            kv("实体快照", "${index.all.size} 项")
            kv("占用空间", "${store.cacheSizeKb()} KB")
            content.addView(c2, topMargin(10))

            val btns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, d.dp(16), 0, 0)
            }
            btns.addView(d.pillButton("重新连接") { refresh() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            btns.addView(d.pillButton("查看存档地图", Design.GOLD_SOFT, Design.GOLD) { showMapFull() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = d.dp(8) })
            content.addView(btns)
        }
    }

    private fun openHelpPage() {
        d.page("使用帮助") { content ->
            val card = d.card(16, 16, 18)
            val items = listOf(
                "工作方式" to "App 直连局域网内的本地服务器（默认 http://192.168.1.10:8099），由服务器与机器人通信。地图、状态、房间、耗材、记录全部来自本地，不经过厂商云。",
                "机器人离线怎么办" to "机器人需要连回本地服务器才会上线。长按机器人电源键重启一次，它会自动回连；如曾切到官方云端模式，先在服务器上执行 mova-mode local 再重启。",
                "想用回官方 App" to "在服务器上执行 mova-mode cloud 并重启机器人，等官方 App 显示在线即可。两个模式二选一，随时可切。",
                "清洁记录" to "从本地记录器上线那一刻开始记录，每次清扫的时长、面积、房间、电量自动存档。厂商云里的旧记录无法导出。",
                "视频监控" to "机器的摄像头视频流经由厂商云 P2P 中转，本地服务器无法转发画面，此功能暂不可用；AI 摄像头避障本身不受影响。",
                "切回官方云后注意事项" to "回官方云后本 App 的云端直连模式仍可基础控制；长期使用建议保持本地模式，所有数据不出局域网。"
            )
            items.forEachIndexed { i, (t, v) ->
                card.addView(d.text(t, 14.5f, Design.TEXT, true))
                card.addView(d.text(v, 12f, Design.TEXT2),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { topMargin = d.dp(5) })
                if (i < items.size - 1) card.addView(d.divider().apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, d.dp(0.7f)))
                        .apply { topMargin = d.dp(14); bottomMargin = d.dp(14) }
                })
            }
            content.addView(card, topMargin(8))
        }
    }

    private fun openUnavailable(title: String, reason: String) {
        d.page(title) { content ->
            val card = d.card(16, 16, 18)
            card.addView(d.chip("本地模式不可用", Design.WARN, 0xFFFFF6E5.toInt()))
            card.addView(d.text(reason, 13f, Design.TEXT2).apply {
                setLineSpacing(d.dp(3).toFloat(), 1f)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = d.dp(12) })
            content.addView(card, topMargin(8))
        }
    }

    private fun renameDevice() {
        val input = EditText(this).apply {
            setText(prefs.getString("device_name", "P10 Pro Ultra"))
            textSize = 14f
            setSingleLine()
            setPadding(d.dp(14), d.dp(12), d.dp(14), d.dp(12))
            background = d.round(Design.MUTED, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("设备名称")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val v = input.text.toString().trim().ifBlank { "P10 Pro Ultra" }
                prefs.edit().putString("device_name", v).apply()
                titleView.text = v
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 选项列表抽屉 */
    private fun choiceSheet(title: String, options: List<Pair<String, String>>, current: String?,
                            onPick: (String) -> Unit) {
        var dlg: Dialog? = null
        dlg = d.sheet { body ->
            body.addView(d.text(title, 16f, Design.TEXT, true).apply { gravity = Gravity.CENTER_HORIZONTAL },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = d.dp(4); bottomMargin = d.dp(10) })
            options.forEachIndexed { i, (value, text) ->
                val on = value == current
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(d.dp(6), d.dp(15), d.dp(6), d.dp(15))
                }
                row.addView(d.text(text, 15f, if (on) Design.GOLD else Design.TEXT, on),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (on) {
                    row.addView(IconView(this, Icons.check(), Design.GOLD, d.dp(17)),
                        LinearLayout.LayoutParams(d.dp(17), d.dp(17)))
                }
                d.touchable(row) {
                    onPick(value)
                    dlg?.dismiss()
                }
                body.addView(row)
                if (i < options.size - 1) body.addView(d.divider())
            }
        }
    }

    /** 洗拖布水温专用选择弹窗：官方每项带说明、选中米色底+对勾、底部烫伤警告 */
    private fun waterTempSheet(current: String?, onPick: (String) -> Unit) {
        var dlg: Dialog? = null
        val steps = listOf("0", "1", "2", "3")
        dlg = d.sheet { body ->
            body.addView(d.text("洗拖布水温", 16f, Design.TEXT, true).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = d.dp(4); bottomMargin = d.dp(10) })

            steps.forEach { v ->
                val on = v == current
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(d.dp(16), d.dp(11), d.dp(16), d.dp(11))
                    if (on) background = d.round(0xFFF5EDD6.toInt(), 12)
                }
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val title = when (v) {
                    "0" -> "常温"; "1" -> "微温"; "2" -> "温热"; else -> "高温"
                }
                val desc = when (v) {
                    "0" -> "关闭加热，常温洗布省电节能。"
                    "1" -> "温水洗拖布，溶解常见污渍。"
                    "2" -> "热水洗拖布，瓦解顽固污渍。"
                    else -> "高温洗拖布，深度消杀除菌。"
                }
                val tv1 = d.text(title, 15f, if (on) Design.GOLD else Design.TEXT, true)
                val tv2 = d.text(desc, 11.5f, Design.TEXT3)
                col.addView(tv1, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                col.addView(tv2, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = d.dp(5) })
                row.addView(col, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (on) row.addView(IconView(this, Icons.check(), Design.GOLD, d.dp(18)),
                    LinearLayout.LayoutParams(d.dp(18), d.dp(18)))
                d.touchable(row) { onPick(v); dlg?.dismiss() }
                body.addView(row)
            }
            body.addView(d.warn("请避免接触出水口，可能引起烫伤。"), topMargin(8))
        }
    }

    /**
     * 全屏地图手势：双指缩放 1~5 倍、放大后单指拖动、双击放大/复位。
     * 划区模式不启用——那里的拖动是画框。
     */
    private fun attachZoom(layer: View) {
        val scaleDetector = android.view.ScaleGestureDetector(this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(det: android.view.ScaleGestureDetector): Boolean {
                    val next = (layer.scaleX * det.scaleFactor).coerceIn(1f, 5f)
                    layer.pivotX = det.focusX
                    layer.pivotY = det.focusY
                    layer.scaleX = next
                    layer.scaleY = next
                    return true
                }
            })
        val tapDetector = android.view.GestureDetector(this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                    val next = if (layer.scaleX > 1.2f) 1f else 2.2f
                    layer.animate().scaleX(next).scaleY(next).setDuration(160).start()
                    if (next <= 1f) {
                        layer.animate().translationX(0f).translationY(0f).setDuration(160).start()
                    }
                    return true
                }
            })
        var lastX = 0f
        var lastY = 0f
        layer.setOnTouchListener { v, ev ->
            scaleDetector.onTouchEvent(ev)
            tapDetector.onTouchEvent(ev)
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    lastX = ev.rawX
                    lastY = ev.rawY
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress && layer.scaleX > 1.02f) {
                        layer.translationX += ev.rawX - lastX
                        layer.translationY += ev.rawY - lastY
                        lastX = ev.rawX
                        lastY = ev.rawY
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (layer.scaleX <= 1.02f) {
                        layer.translationX = 0f
                        layer.translationY = 0f
                    }
                }
            }
            v.performClick()
            true
        }
    }

    /**
     * 全屏地图。zoneDraw=true 时进入划区模式：在地图上拖一个框，
     * 松手确认后把框换算成地图毫米坐标，走 /api/rooms/action zone_clean。
     */
    private fun showMapFull(zoneDraw: Boolean = false) {
        val bmp = mapBitmap ?: store.loadMap()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        if (bmp == null) {
            toast("还没有地图存档")
            return
        }
        val server = link as? ServerLink
        if (zoneDraw && server == null) {
            toast("划区清扫只在本地服务器模式下可用")
            return
        }
        val dialog = Dialog(this, R.style.MovaPage)
        val wrap = FrameLayout(this).apply { setBackgroundColor(Design.CARD) }
        // 缩放层：底图与轨迹叠加放在一起做变换，两张皮不会错位
        val zoomLayer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val img = ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(d.dp(4), d.dp(4), d.dp(4), d.dp(4))
        }
        zoomLayer.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        MapOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            padPx = d.dp(4)
            isClickable = false
            bind(server?.lastRooms)
        }.let { zoomLayer.addView(it) }
        wrap.addView(zoomLayer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        // 划区模式的手势要留给画框，不能抢去缩放
        if (!zoneDraw) attachZoom(zoomLayer)

        var overlay: View? = null
        val serverMeta: JSONObject? = server?.lastRooms
        if (zoneDraw) {
            // 地图元数据：png 是 4 倍放大渲染的，栅格 → 毫米要按 grid/origin 换算
            val meta = serverMeta
            if (meta == null || !meta.optBoolean("ok")) {
                toast("没有地图元数据，无法划区")
                return
            }
            val rawW = meta.optInt("width")
            val rawH = meta.optInt("height")
            val origin = meta.optJSONArray("origin")
            val grid = meta.optInt("grid", 50).takeIf { it > 0 } ?: 50
            if (rawW <= 0 || rawH <= 0 || origin == null || origin.length() < 2) {
                toast("地图元数据不完整，无法划区")
                return
            }
            val ox = origin.optDouble(0, 0.0)
            val oy = origin.optDouble(1, 0.0)
            val inv = android.graphics.Matrix()
            var rectStart: android.graphics.PointF? = null
            var rectEnd: android.graphics.PointF? = null
            val paint = android.graphics.Paint().apply {
                style = android.graphics.Paint.Style.FILL
                color = 0x3354A24B
            }
            val stroke = android.graphics.Paint().apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = d.dp(2).toFloat()
                color = 0xFF54A24B.toInt()
            }

            fun bmpToMap(bx: Float, by: Float): FloatArray {
                // png 像素 → 栅格（/4）→ 毫米（origin + cell*grid），y 需翻转
                val cellX = bx / 4f
                val cellY = rawH - 1f - by / 4f
                return floatArrayOf((ox + cellX * grid).toFloat(), (oy + cellY * grid).toFloat())
            }

            overlay = object : View(this) {
                override fun onDraw(canvas: android.graphics.Canvas) {
                    val s = rectStart ?: return
                    val e = rectEnd ?: return
                    canvas.drawRect(minOf(s.x, e.x), minOf(s.y, e.y),
                        maxOf(s.x, e.x), maxOf(s.y, e.y), paint)
                    canvas.drawRect(minOf(s.x, e.x), minOf(s.y, e.y),
                        maxOf(s.x, e.x), maxOf(s.y, e.y), stroke)
                }
            }
            overlay.setOnTouchListener { v, ev ->
                val im = img.imageMatrix
                im.invert(inv)
                val pts = floatArrayOf(ev.x - img.paddingLeft, ev.y - img.paddingTop)
                inv.mapPoints(pts)
                val bx = pts[0].coerceIn(0f, bmp.width.toFloat())
                val by = pts[1].coerceIn(0f, bmp.height.toFloat())
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        rectStart = android.graphics.PointF(bx, by)
                        rectEnd = android.graphics.PointF(bx, by)
                        v.performClick()
                    }
                    android.view.MotionEvent.ACTION_MOVE -> rectEnd = android.graphics.PointF(bx, by)
                    android.view.MotionEvent.ACTION_UP -> {
                        rectEnd = android.graphics.PointF(bx, by)
                        val s = rectStart ?: return@setOnTouchListener true
                        val e = rectEnd ?: return@setOnTouchListener true
                        if (Math.abs(e.x - s.x) < d.dp(24) || Math.abs(e.y - s.y) < d.dp(24)) {
                            v.invalidate()
                            return@setOnTouchListener true
                        }
                        val a = bmpToMap(minOf(s.x, e.x), maxOf(s.y, e.y))
                        val b = bmpToMap(maxOf(s.x, e.x), minOf(s.y, e.y))
                        val area = JSONArray().put(JSONArray().put(a[0].toInt())
                            .put(a[1].toInt()).put(b[0].toInt()).put(b[1].toInt()))
                        val ov = overlay
                        val sl = server
                        if (ov != null && sl != null) ov.post {
                            d.confirm("清扫该区域?",
                                "下发的区域坐标：[${area.getJSONArray(0).join(", ")}] mm",
                                "开始清扫") {
                                io.execute {
                                    val msg = try {
                                        sl.zoneClean(area)
                                        "✓ 划区清扫已下发"
                                    } catch (ex: Exception) {
                                        "✗ 划区失败：${ex.message?.take(80)}"
                                    }
                                    ui.post {
                                        toast(msg)
                                        log(msg)
                                        dialog.dismiss()
                                    }
                                }
                            }
                            rectStart = null; rectEnd = null; v.invalidate()
                        }
                    }
                }
                v.invalidate()
                true
            }
            wrap.addView(overlay, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            val hint = d.text("在地图上拖一个框，松手后确认即可划区清扫", 12f, Color.WHITE).apply {
                background = d.round(0x99000000.toInt(), 100)
                setPadding(d.dp(12), d.dp(7), d.dp(12), d.dp(7))
                gravity = Gravity.CENTER
            }
            wrap.addView(hint, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = d.dp(46) })
        } else {
            overlay = null
        }
        val close = FrameLayout(this).apply {
            background = d.round(0x99000000.toInt(), 100)
            addView(IconView(this@MainActivity, Icons.back(), Color.WHITE, d.dp(18)).apply {
                layoutParams = FrameLayout.LayoutParams(d.dp(18), d.dp(18)).apply { gravity = Gravity.CENTER }
            })
        }
        d.touchable(close) { dialog.dismiss() }
        wrap.addView(close, FrameLayout.LayoutParams(d.dp(38), d.dp(38)).apply {
            gravity = Gravity.TOP or Gravity.START; leftMargin = d.dp(14); topMargin = d.dp(34)
        })
        if (offline) {
            val tag = d.text("本地存档 · ${stamp(store.mapTs())}", 11f, Color.WHITE).apply {
                background = d.round(0x99000000.toInt(), 100)
                setPadding(d.dp(10), d.dp(5), d.dp(10), d.dp(5))
            }
            wrap.addView(tag, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = d.dp(40) })
        }
        dialog.setContentView(wrap)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Design.CARD))
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    // ------------------------------------------------------ 云端直连设置

    /**
     * 云直连专用设置页。
     *
     * 这里放三样东西，正好对应「云死了怎么办」的三层兜底：
     *  1. 通道本身——不依赖 HA 也能控制；
     *  2. 局域网服务——把控制能力暴露成一个 URL，别的程序和脚本都能用；
     *  3. 归档——真到那一天，至少数据还在。
     */
    private fun openCloudSheet() {
        var rb: () -> Unit = {}
        val dlg = d.page("云端直连") { content ->
            var rebuild: () -> Unit = {}

            fun section(title: String, sub: String? = null): LinearLayout {
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                box.addView(d.text(title, 13f, Design.TEXT, true), topMargin(16))
                if (sub != null) {
                    box.addView(d.text(sub, 11.5f, Design.TEXT3),
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = d.dp(5); bottomMargin = d.dp(4) })
                }
                return box
            }

            rebuild = {
                content.removeAllViews()
                val c = cloud
                val port = prefs.getInt("srv_port", 8088)
                val token = prefs.getString("srv_token", "") ?: ""
                val ip = ipAddress()
                val user = prefs.getString("cloud_user", "") ?: ""
                val did = prefs.getString("cloud_did", "") ?: ""

                // ---- 通道状态
                val info = d.card(16, 14, 18)
                info.addView(d.kvRow("当前通道", link?.label ?: "未连接"))
                info.addView(d.divider())
                info.addView(d.kvRow("MOVA 账号", user.ifBlank { "未配置" }))
                info.addView(d.divider())
                info.addView(d.kvRow("设备编号", did.ifBlank { "未配置" }))
                if (!c?.model.isNullOrBlank()) {
                    info.addView(d.divider())
                    info.addView(d.kvRow("机型", prettyModel(c?.model ?: "")))
                    info.addView(d.divider())
                    info.addView(d.kvRow("固件版本", c?.firmware?.ifBlank { "未知" } ?: "未知"))
                }
                content.addView(info, topMargin(8))

                // ---- 云模式下仍要能进的两个页
                val jump = d.card(16, 4, 18)
                jump.addView(d.settingRow("耗材计时", "可直接重置", null) { openConsumablePage() })
                jump.addView(d.divider())
                jump.addView(d.settingRow("清洁记录", "本地累计，不依赖云端", null) { openHistoryPage() })
                jump.addView(d.divider())
                jump.addView(d.settingRow("使用帮助", null, null) { openHelpPage() })
                jump.addView(d.divider())
                jump.addView(d.divider())
                jump.addView(d.settingRow("设备信息", null, null) { openDevicePage() })
                jump.addView(d.divider())
                jump.addView(d.settingRow("切换服务", "云端 / 本地服务器", null) { openChannelChoice() })
                content.addView(jump, topMargin(10))

                // ---- 局域网服务
                content.addView(section(
                    "局域网控制服务",
                    "把这台手机变成一个接口：锁屏、切后台都能应答。本地集成挂了、电脑脚本、快捷指令都能直接调它。"
                ))
                val srv = d.card(16, 14, 18)
                srv.addView(d.toggleRow(
                    "开启服务",
                    "端口 $port · ${if (CloudService.running) "运行中" else "已停止"}" +
                            if (CloudService.lastError.isNotBlank()) " · ${CloudService.lastError}" else "",
                    CloudService.running
                ) { on ->
                    if (on) {
                        if (token.isBlank()) prefs.edit().putString("srv_token", newToken()).apply()
                        prefs.edit().putBoolean("srv_enabled", true).apply()
                        CloudService.start(this)
                    } else {
                        prefs.edit().putBoolean("srv_enabled", false).apply()
                        CloudService.stop(this)
                    }
                    ui.postDelayed({ rebuild() }, 1200)
                })
                srv.addView(d.divider())
                val url = if (ip.isBlank()) "（先连上 WiFi）" else "http://$ip:$port/status?token=$token"
                srv.addView(d.kvRow("调用地址", url))
                srv.addView(d.divider())
                srv.addView(d.text("可用路径（都带 token 参数）", 11f, Design.TEXT3).apply {
                    setPadding(0, d.dp(4), 0, d.dp(3))
                })
                srv.addView(d.text(
                    "状态 /status　全部属性 /props　开始 /start　暂停 /pause\n" +
                            "回充 /charge　寻找 /locate　停止 /stop",
                    11f, Design.TEXT3
                ).apply { setLineSpacing(d.dp(3).toFloat(), 1f); setPadding(0, 0, 0, d.dp(2)) })
                content.addView(srv, topMargin(8))

                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val copy = d.pillButton("复制地址") {
                    Archive.copyToClipboard(this@MainActivity, url)
                    toast("地址已复制")
                }
                val reset = d.pillButton("重置访问码") {
                    prefs.edit().putString("srv_token", newToken()).apply()
                    if (CloudService.running) {
                        CloudService.stop(this@MainActivity)
                        ui.postDelayed({ CloudService.start(this@MainActivity) }, 600)
                    }
                    ui.postDelayed({ rebuild() }, 1500)
                    toast("访问码已换，旧地址失效")
                }
                row.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { rightMargin = d.dp(8) })
                row.addView(reset, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                content.addView(row, topMargin(10))

                // ---- 归档
                content.addView(section(
                    "数据归档",
                    "把设备身份、全部云端属性、实体清单、清扫记录、地图一起打成文件，" +
                            "存到能被文件管理器拷走的位置。"
                ))
                val archCard = d.card(16, 14, 18)
                archCard.addView(d.settingRow(
                    "导出归档",
                    "目录：Android/data/com.mova.local/files/archive",
                    if (store.cacheSizeKb() > 0) "约 ${store.cacheSizeKb()} KB" else null
                ) { exportArchive() })
                archCard.addView(d.divider())
                archCard.addView(d.settingRow("查看归档目录", Archive.dir(this).absolutePath, null) {
                    toast(Archive.dir(this).absolutePath)
                })
                content.addView(archCard, topMargin(8))

                // ---- 说明
                content.addView(
                    d.warn(
                        "云直连的能力边界：状态、电量、面积、耗材、开始/暂停/回充/寻找都有；" +
                                "户型图、房间选区、基站细项走的是本地集成侧的数据，云端接口没有，" +
                                "要这些请切回本地集成模式。"
                    ),
                    topMargin(14)
                )
            }
            rb = { rebuild() }
            rebuild()
        }
        attachPage(dlg, rb)
    }

    /** 生成 8 位十六进制访问令牌 */
    private fun newToken(): String {
        val rnd = java.security.SecureRandom()
        val b = ByteArray(4)
        rnd.nextBytes(b)
        return b.joinToString("") { String.format("%02x", it) }
    }

    /** 取本机局域网 IPv4，取不到返回空串 */
    private fun ipAddress(): String {
        return try {
            val ifs = java.net.NetworkInterface.getNetworkInterfaces()
            for (nif in ifs) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    val ip = addr.hostAddress ?: continue
                    if (addr is java.net.Inet4Address && !ip.startsWith("127.")) return ip
                }
            }
            ""
        } catch (e: Exception) {
            ""
        }
    }

    private fun exportArchive() {
        io.execute {
            val msg = try {
                val f = Archive.export(this, store, prefs, cloud, cloudLink)
                Archive.copyToClipboard(this, f.absolutePath)
                "已导出：${f.name}（路径已复制）"
            } catch (e: Exception) {
                "导出失败：${e.message?.take(120)}"
            }
            ui.post { toast(msg) }
        }
    }

    // ------------------------------------------------------ 官方 / 本地 切换

    /**
     * 一键切换的两条通道。
     *
     * 真正改 HA 的活由 HA 里的 script.mova_switch_* 干（改 config entry + 实体注册表 + 重启），
     * App 这边只负责：弹确认、发指令、把自己这条数据通道也跟着换过去。
     * 之所以不在 App 里直接改，是因为 dnsmasq 劫持、集成开关这些事只有那台机器说了算。
     */
    private fun confirmSwitch(official: Boolean) {
        val base = prefs.getString("ha_base", DEFAULT_BASE) ?: DEFAULT_BASE
        val tk = prefs.getString("ha_token", "") ?: ""
        val script = if (official) "script.mova_switch_official" else "script.mova_switch_local"
        val title = if (official) "切回官方云端？" else "切回本地控制？"
        val body = if (official)
            "点「切换」后会自动做这些事：\n" +
            "1. 重新启用 HA 里的 Dreame Vacuum 云端集成；\n" +
            "2. 仪表盘、自动化、控制面板里的机器人都指回云端实体；\n" +
            "3. 关掉本地 DNS 接管，服务器端踢掉旧连接，机器人自己连回官方云；\n" +
            "4. HA 自动重启一次（约 1 分钟）。\n\n" +
            "不用碰机器人电源。"
        else
            "点「切换」后会自动做这些事：\n" +
            "1. 先让机器人起扫 8 秒再回充——目的只是把它的 MQTT 连接建立起来\n" +
            "   （待机时它没有活跃连接，DNS 切了也没有连接可以踢）；\n" +
            "2. 关闭云端集成，并禁用它的全部实体；\n" +
            "3. 恢复本地 DNS 接管，服务器在 5 秒内踢掉旧连接，机器人自动连回本地；\n" +
            "4. HA 自动重启一次（约 1 分钟）。\n\n" +
            "全程不用按机器人电源。若 2 分钟还没回来，说明它在深度待机，按一下电源键即可。"
        d.confirm(title, body, "切换") {
            if (tk.isBlank()) {
                toast("先在「切换服务」里配一次 Home Assistant 令牌")
                return@confirm
            }
            toast("正在切换，HA 将重启…")
            switchHaMode(official) { applyTargetMode(official) }
        }
    }

    /**
     * HA 侧的模式切换：唤醒机器人 → 调脚本（换 config entry / 实体 id）→ HA 重启。
     * App 通道切换（云端/本地）和这个是两件事，但用户只需要点一次，
     * 所以登录页会顺手把它带上；没配 HA 令牌就直接跳过。
     */
    private fun switchHaMode(official: Boolean, then: () -> Unit) {
        val base = prefs.getString("ha_base", DEFAULT_BASE) ?: DEFAULT_BASE
        val tk = prefs.getString("ha_token", "") ?: ""
        if (tk.isBlank()) {
            then()
            return
        }
        io.execute {
            val err = try {
                val c = HaClient(base, tk)
                // 切本地前先把机器人唤醒：待机时它没有活跃 MQTT，DNS 切了
                // 也没有连接可以踢，只能干等它自己醒。起扫 8 秒拿到连接就停。
                if (!official) {
                    try {
                        val target = JSONObject().put("entity_id", ent())
                        c.callService("vacuum", "start", target)
                        Thread.sleep(8000)
                        c.callService("vacuum", "pause", target)
                        c.callService("vacuum", "return_to_base", target)
                        Thread.sleep(1500)
                    } catch (_: Exception) {
                        // 唤醒失败不阻断切换：DNS 与实体切换本身仍然要完成
                    }
                }
                c.callService(
                    "script", "turn_on", JSONObject().put(
                        "entity_id",
                        if (official) "script.mova_switch_official" else "script.mova_switch_local"
                    )
                )
                prefs.edit().putString("mova_target", if (official) "official" else "local").apply()
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            ui.post {
                if (err != null) toast("家庭服务器切换失败：${err.take(90)}")
                else toast(
                    if (official) "HA 重启中，机器人会自动连回官方云"
                    else "HA 重启中，机器人会自动连回本地服务器"
                )
                then()
            }
        }
    }

    /** 切换完把 App 自己的数据通道也挪过去，否则界面会停在一条已经没数据的路上。 */
    private fun applyTargetMode(official: Boolean) {
        val haBase = prefs.getString("ha_base", DEFAULT_BASE) ?: DEFAULT_BASE
        val haToken = prefs.getString("ha_token", "") ?: ""
        val user = prefs.getString("cloud_user", "") ?: ""
        val pass = prefs.getString("cloud_pass", "") ?: ""
        val did = prefs.getString("cloud_did", "") ?: ""
        val serverBase = prefs.getString("server_base", DEFAULT_SERVER) ?: DEFAULT_SERVER
        val hasCloud = user.isNotBlank() && did.isNotBlank() &&
                (pass.isNotBlank() || (prefs.getString("cloud_refresh", "") ?: "").isNotBlank())
        val newMode = when {
            !official -> "server"
            hasCloud -> "cloud"
            haToken.isNotBlank() -> "ha"
            else -> "server"
        }
        prefs.edit().putString("mode", newMode).apply()
        roomsSignature = ""
        selectedRooms.clear()
        mapBitmap = null
        mapImage.setImageDrawable(null)
        cloud = null
        cloudLink = null
        serverLink = null
        link = when (newMode) {
            "cloud" -> MovaCloud(user, pass, did).let { c ->
                CloudLink(c, cachedRooms()).also { cloud = c; cloudLink = it }
            }
            "server" -> ServerLink(serverBase).also { serverLink = it }
            else -> HaLink(haBase, haToken, ent())
        }
        log("已切换到 ${link?.label}")
        applyModeChrome()
        refresh()
    }

    // ------------------------------------------------------------ 连接设置

    private fun openConnectionSheet(startMode: String? = null) {
        var dlg: Dialog? = null
        dlg = d.sheet { body ->
            body.addView(d.text("连接设置", 16f, Design.TEXT, true),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = d.dp(4) })

            // 当前连接模式一眼可见：模式名 + 实际地址
            val savedMode = prefs.getString("mode", "server") ?: "server"
            val modeName = when (savedMode) {
                "server" -> "本地服务器"
                "cloud" -> "云端直连"
                else -> "本地集成 (HA)"
            }
            val savedBase = when (savedMode) {
                "server" -> prefs.getString("server_base", DEFAULT_SERVER) ?: DEFAULT_SERVER
                "cloud" -> (prefs.getString("cloud_user", "") ?: "").ifBlank { "未配置账号" }
                else -> prefs.getString("ha_base", DEFAULT_BASE) ?: DEFAULT_BASE
            }
            val curCard = d.card(14, 10, 14)
            curCard.addView(d.text("当前连接", 11f, Design.TEXT3))
            curCard.addView(d.text("$modeName · $savedBase", 13.5f, Design.GOLD, true),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = d.dp(3) })
            body.addView(curCard, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(6); bottomMargin = d.dp(4) })

            body.addView(d.text("本地服务器模式功能最全（地图/选房/划区/基站/耗材/记录全有），不依赖厂商云与 Home Assistant；云端直连不依赖任何本地设备，只支持基础控制。",
                12f, Design.TEXT3),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = d.dp(5); bottomMargin = d.dp(8) })

            var mode = startMode ?: prefs.getString("mode", "ha") ?: "ha"
            val haBase = input("http://192.168.1.10:8123", prefs.getString("ha_base", DEFAULT_BASE) ?: DEFAULT_BASE)
            val haToken = input("粘贴长期访问令牌", prefs.getString("ha_token", "") ?: "")
            val entity = input("vacuum.p10s_pro_ultra", ent())
            val cloudUser = input("MOVA 账号（手机号）", prefs.getString("cloud_user", "") ?: "")
            val cloudPass = input("MOVA 账号密码", prefs.getString("cloud_pass", "") ?: "")
            val cloudDid = input("设备编号（一串数字）", prefs.getString("cloud_did", "") ?: "")
            val serverBase = input("http://192.168.1.10:8099",
                prefs.getString("server_base", DEFAULT_SERVER) ?: DEFAULT_SERVER)

            val haGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            haGroup.addView(fieldLabel("Home Assistant 地址")); haGroup.addView(haBase)
            haGroup.addView(fieldLabel("长期访问令牌")); haGroup.addView(haToken)
            haGroup.addView(fieldLabel("实体 ID")); haGroup.addView(entity)

            val cloudGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            cloudGroup.addView(fieldLabel("MOVA 账号")); cloudGroup.addView(cloudUser)
            cloudGroup.addView(fieldLabel("密码")); cloudGroup.addView(cloudPass)
            cloudGroup.addView(fieldLabel("设备编号")); cloudGroup.addView(cloudDid)
            cloudGroup.addView(d.text(
                "云直连不需要 Home Assistant，直接用厂商云下发指令。\n" +
                        "支持：状态 / 电量 / 面积 / 耗材 / 开始 / 暂停 / 回充 / 寻找。\n" +
                        "不支持：户型图、房间选区、基站细项——要这些请用本地服务器模式。",
                11f, Design.TEXT3
            ), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(8) })

            val serverGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            serverGroup.addView(fieldLabel("本地服务器地址")); serverGroup.addView(serverBase)
            serverGroup.addView(d.text(
                "直连本地部署的 本地服务器（机器人已被本地 broker 接管时的主通道）。\n" +
                        "支持：状态 / 地图 / 选房 / 划区清扫 / 吸力水量 / 基站操作与设置 / 耗材重置 / 本地清洁记录。\n" +
                        "机器人离线时先确认它在本地模式且已重启连回 broker。",
                11f, Design.TEXT3
            ), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(8) })

            val seg = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            fun applyMode(m: String) {
                mode = m
                seg.removeAllViews()
                seg.addView(d.segmented(listOf("本地服务器", "本地集成", "云端直连"), when (m) {
                    "server" -> 0; "cloud" -> 2; else -> 1
                }) { i ->
                    applyMode(listOf("server", "ha", "cloud")[i])
                })
                haGroup.visibility = if (m == "ha") View.VISIBLE else View.GONE
                cloudGroup.visibility = if (m == "cloud") View.VISIBLE else View.GONE
                serverGroup.visibility = if (m == "server") View.VISIBLE else View.GONE
            }
            body.addView(seg, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(6) })
            body.addView(serverGroup); body.addView(haGroup); body.addView(cloudGroup)
            applyMode(mode)

            val test = d.text("测试连接", 13.5f, Design.GOLD, true).apply {
                gravity = Gravity.CENTER
                setPadding(0, d.dp(12), 0, d.dp(12))
            }
            d.touchable(test) {
                if (mode == "cloud") {
                    val u = cloudUser.text.toString().trim()
                    val p = cloudPass.text.toString().trim()
                    val dd = cloudDid.text.toString().trim()
                    io.execute {
                        val msg = try {
                            val c = MovaCloud(u, p, dd)
                            c.login()
                            val info = c.deviceInfo()
                            val name = info.optString("customName", "").ifBlank { info.optString("model", "") }
                            "登录成功 uid=${c.uid} 网关${c.hostTag} · $name · 在线=${c.online}"
                        } catch (e: Exception) {
                            "失败：${e.message?.take(120)}"
                        }
                        ui.post { toast(msg) }
                    }
                } else if (mode == "server") {
                    val b = serverBase.text.toString().trim()
                    io.execute {
                        val msg = try {
                            val snap = JSONObject(
                                (URL("$b/api/state").openConnection() as java.net.HttpURLConnection)
                                    .apply {
                                        connectTimeout = 6000; readTimeout = 6000
                                    }.inputStream.bufferedReader().use { it.readText() }
                            )
                            val on = snap.optBoolean("online", false)
                            "连接成功 · 机器人${if (on) "在线" else "离线（在本地模式重启后会上线）"} · 固件 ${snap.optString("ver", "?")}"
                        } catch (e: Exception) {
                            "连接失败：${e.message?.take(100)}"
                        }
                        ui.post { toast(msg) }
                    }
                } else {
                    val base = haBase.text.toString().trim()
                    val tk = haToken.text.toString().trim()
                    io.execute {
                        val msg = try {
                            val c = HaClient(base, tk)
                            val txt = c.get("/api/")
                            "连接成功：${txt.take(60)}"
                        } catch (e: Exception) {
                            "连接失败：${e.message?.take(80)}"
                        }
                        ui.post { toast(msg) }
                    }
                }
            }
            body.addView(test, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(4) })

            val save = d.text("保存并连接", 15f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = d.round(Design.GOLD, 14)
                setPadding(0, d.dp(15), 0, d.dp(15))
            }
            d.touchable(save) {
                val newEntity = entity.text.toString().trim().ifBlank { DEFAULT_ENTITY }
                prefs.edit()
                    .putString("mode", mode)
                    .putString("ha_base", haBase.text.toString().trim())
                    .putString("ha_token", haToken.text.toString().trim())
                    .putString("cloud_user", cloudUser.text.toString().trim())
                    .putString("cloud_pass", cloudPass.text.toString().trim())
                    .putString("cloud_did", cloudDid.text.toString().trim())
                    .putString("server_base", serverBase.text.toString().trim())
                    .putString("entity", newEntity)
                    .apply()
                roomsSignature = ""
                selectedRooms.clear()
                mapBitmap = null
                mapImage.setImageDrawable(null)
                cloud = null
                cloudLink = null
                serverLink = null
                link = when (mode) {
                    "cloud" -> {
                        val c = MovaCloud(
                            cloudUser.text.toString().trim(),
                            cloudPass.text.toString().trim(),
                            cloudDid.text.toString().trim()
                        )
                        val cl = CloudLink(c, cachedRooms())
                        cloud = c
                        cloudLink = cl
                        cl
                    }
                    "server" -> {
                        val sl = ServerLink(serverBase.text.toString().trim())
                        serverLink = sl
                        sl
                    }
                    else -> HaLink(haBase.text.toString().trim(), haToken.text.toString().trim(), newEntity)
                }
                log("已切换到 ${link?.label}")
                applyModeChrome()
                dlg?.dismiss()
                refresh()
            }
            body.addView(save, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(18) })
        }
    }

    private fun fieldLabel(t: String): TextView = d.text(t, 11.5f, Design.TEXT2, true).apply {
        setPadding(0, d.dp(12), 0, d.dp(6))
    }

    private fun input(hint: String, value: String): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        textSize = 13f
        setSingleLine()
        setTextColor(Design.TEXT)
        setHintTextColor(Design.TEXT3)
        background = d.round(Design.MUTED, 12)
        setPadding(d.dp(12), d.dp(11), d.dp(12), d.dp(11))
        inputType = InputType.TYPE_CLASS_TEXT
    }

    // ---------------------------------------------------------------- 行为

    private fun ent(): String = prefs.getString("entity", DEFAULT_ENTITY) ?: DEFAULT_ENTITY

    /** 本地服务器模式的实体前缀固定为 mova（目录见 ServerLink.CATALOG） */
    private fun entPrefix(): String = when (link) {
        // 本地服务器与云端都用 Cat 目录生成实体，前缀统一是 mova
        is ServerLink, is CloudLink -> ServerLink.SLUG
        else -> ent().substringAfter('.')
    }

    /** 当前是不是云直连通道 */
    private fun isCloud(): Boolean = link is CloudLink

    private fun guard(): Boolean {
        if (offline) {
            toast("当前离线，只能查看存档；恢复连接后再操作")
            return false
        }
        if (devOff) {
            toast("设备离线：云端链路可能断了，指令发不出去")
            return false
        }
        return true
    }

    /** 底部右侧按钮三态：待机=基站 / 清扫或暂停=回基站 / 回充中=暂停回充 */
    private fun renderDockButton(st: VacuumState) {
        if (!::dockLabel.isInitialized) return
        val mode = when {
            st.haState == "returning" -> "pause"
            st.cleaning || st.haState == "paused" -> "back"
            else -> "station"
        }
        dockMode = mode
        val (label, icon) = when (mode) {
            "back" -> "回基站" to Icons.home()
            "pause" -> "暂停回充" to Icons.pause()
            else -> "基站" to Icons.station()
        }
        dockLabel.text = label
        dockIconBox.removeAllViews()
        dockIconBox.addView(IconView(this, icon, 0xFF9A8A6E.toInt(), d.dp(19)),
            FrameLayout.LayoutParams(d.dp(19), d.dp(19)).apply { gravity = Gravity.CENTER })
    }

    /** 底部右侧按钮点击：按当前三态分发 */
    private fun onDockTap() {
        when (dockMode) {
            "back" -> goHome()
            "pause" -> {
                if (!guard()) return
                call("vacuum", "pause", JSONObject(), "暂停回充")
            }
            else -> openDockSheet()
        }
    }

    private fun toggleCleaning() {
        if (link == null) { openChannelChoice(); return }
        if (!guard()) return
        val st = state ?: run { toast("还没连上机器人"); return }
        when {
            st.cleaning -> call("vacuum", "pause", JSONObject(), "暂停清扫")
            st.haState == "paused" -> call("vacuum", "start", JSONObject(), "继续清扫")
            st.haState == "returning" -> toast("正在回充，等它进站再操作")
            scope == 0 -> {
                if (selectedRooms.isEmpty()) { toast("先选中要清扫的房间"); return }
                cleanSelected()
            }
            else -> call("vacuum", "start", JSONObject(), "开始清洁")
        }
    }

    private fun cleanSelected() {
        if (selectedRooms.isEmpty()) return
        val st = state ?: return
        val seq = st.cleaningSequence()
        val ordered = if (seq.isEmpty()) selectedRooms.toList()
        else selectedRooms.sortedBy { id -> seq.indexOf(id).let { if (it < 0) 99 else it } }
        call("dreame_vacuum", "vacuum_clean_segment", JSONObject().put("segments", JSONArray(ordered)),
            "清扫 " + ordered.joinToString("、") { id -> st.roomName(id).ifBlank { "#$id" } })
    }

    private fun goHome() {
        if (!guard()) return
        call("vacuum", "return_to_base", JSONObject(), "回充")
    }

    private fun locate() {
        if (!guard()) return
        call("vacuum", "locate", JSONObject(), "寻找机器人")
    }

    /** 寻找会真的出声，先确认一次，避免误触把家里吵醒 */
    private fun confirmLocate() {
        if (!guard()) return
        d.confirm("寻找机器人", "机器人会播报一段语音提示自己的位置，家里有人休息时先别用。", "开始寻找") {
            locate()
        }
    }

    private fun pressButton(suffix: String, label: String) {
        if (suffix.isBlank()) return
        pressEntity("button.${entPrefix()}_$suffix", label)
    }

    private fun pressEntity(id: String, label: String) {
        if (!guard()) return
        val e = index.get(id)
        if (e != null && e.unavailable) { toast("$label 当前不可用"); return }
        call("button", "press", JSONObject().put("entity_id", id), label)
    }

    /** 开关：先改本地状态让界面立刻响应，失败回滚 */
    private fun switchEntity(id: String, on: Boolean, label: String) {
        if (!guard()) return
        val prev = index.get(id)?.state ?: "off"
        optimistic(id, if (on) "on" else "off")
        call("switch", if (on) "turn_on" else "turn_off", JSONObject().put("entity_id", id),
            "$label ${if (on) "开" else "关"}") {
            optimistic(id, prev)
        }
    }

    private fun selectOption(id: String, option: String, label: String) {
        if (!guard()) return
        val prev = index.get(id)?.state ?: ""
        optimistic(id, option)
        call("select", "select_option", JSONObject().put("entity_id", id).put("option", option), label) {
            if (prev.isNotBlank()) optimistic(id, prev)
        }
    }

    private fun setNumber(id: String, v: Int, label: String) {
        if (!guard()) return
        val prev = index.get(id)?.state ?: ""
        optimistic(id, v.toString())
        call("number", "set_value", JSONObject().put("entity_id", id).put("value", v), "$label = $v") {
            if (prev.isNotBlank()) optimistic(id, prev)
        }
    }

    private fun optimistic(id: String, state: String) {
        val old = index.get(id) ?: return
        val list = ArrayList(index.all)
        val i = list.indexOfFirst { it.id == id }
        if (i >= 0) list[i] = old.copy(state = state)
        index = EntityIndex(list)
        rebuildPages()
        this.state?.let { render(it) }
    }

    private fun confirmReset(c: Consumable) {
        d.confirm("重置${c.name}计时", "确认已更换或清洁？重置后寿命回到 100%，从现在重新计时。", "确认重置") {
            if (isCloud()) {
                // 云直连也能重置：云端就是按 siid/aiid 下发一个动作
                call(
                    "dreame_vacuum", "vacuum_reset_consumable",
                    JSONObject().put("consumable", c.key), "重置${c.name}"
                )
            } else {
                pressButton("reset_" + resetSuffix(c.key), "重置${c.name}")
            }
        }
    }

    private fun resetSuffix(key: String): String = when (key) {
        "main_brush" -> "main_brush"
        "side_brush" -> "side_brush"
        "filter" -> "filter"
        "sensor" -> "sensor"
        "mop_pad" -> "mop_pad"
        "silver_ion" -> "silver_ion"
        else -> "deodorizer"
    }

    private fun call(domain: String, service: String, body: JSONObject, desc: String,
                     onFail: (() -> Unit)? = null) {
        val l = link ?: run { toast("还没连上"); return }
        // 云直连已实现 switch / select / number 的设置项直通（落到 set_properties），
        // 这里不再拦截——之前一刀切 return，导致云模式所有开关和选项都点不动。
        if (l is CloudLink && domain == "button") {
            toast("云端不支持手动触发该动作，请切到本地服务器模式")
            onFail?.invoke()
            return
        }
        log("→ $desc")
        io.execute {
            try {
                l.call(domain, service, body)
                ui.post {
                    log("✓ $desc")
                    refresh()
                }
            } catch (e: Exception) {
                ui.post {
                    log("✗ $desc：${e.message}")
                    toast("失败：${e.message?.take(60) ?: "未知错误"}")
                    onFail?.invoke()
                }
            }
        }
    }

    private fun renderRoomLabels() {
        // 叠加层先画：即使房间列表为空（新地图/云模式），轨迹和机器人位置也该更新
        // 云模式的 roomsData 由 CloudLink 从地图帧算出来，和本地服务器同构，
        // 所以房间色块、编号气泡、房间名、机器人点在两条通道下表现一致。
        val meta = link?.roomsData()
        mapOverlay?.bind(meta)
        if (!::mapLabelLayer.isInitialized) return
        mapLabelLayer.removeAllViews()
        val bmp = mapBitmap ?: return
        val rooms = meta?.optJSONArray("rooms") ?: return
        val w = meta.optInt("width", 0)
        val h = meta.optInt("height", 0)
        android.util.Log.d("Mova", "roomsData ok=${meta != null} rooms=${rooms.length()} w=$w h=$h cloud=${isCloud()}")
        if (w <= 0 || h <= 0 || rooms.length() == 0) return

        // 地图 PNG 是 4 倍放大渲染：像素尺寸 = width*4 × height*4，房间 center 也是这个空间
        val imgW = w * 4f
        val imgH = h * 4f
        val vw = mapLabelLayer.width.toFloat()
        val vh = mapLabelLayer.height.toFloat()
        if (vw <= 0 || vh <= 0) {
            mapLabelLayer.post { renderRoomLabels() }
            return
        }
        // CENTER_CROP：按较大比例铺满再裁切，和 mapImage 的缩放方式保持一致
        val scale = maxOf(vw / imgW, vh / imgH)
        val dx = (vw - imgW * scale) / 2f
        val dy = (vh - imgH * scale) / 2f

        for (i in 0 until rooms.length()) {
            val r = rooms.optJSONObject(i) ?: continue
            val center = r.optJSONArray("center") ?: continue
            if (center.length() < 2) continue
            // 新 /api/map.png 已在服务端翻成显示方向，rooms.center 也是显示方向坐标，
            // 两者直接乘 4（PNG 放大倍数）即可对齐，无需再翻转 y
            val cx = center.optDouble(0).toFloat() * 4f
            val cy = center.optDouble(1).toFloat() * 4f
            val name = r.optString("name", "")
            if (name.isBlank()) continue
            val tv = TextView(this).apply {
                text = name
                textSize = 11f
                setTextColor(0xFFFFFFFF.toInt())
                setShadowLayer(d.dp(1.5f).toFloat(), 0f, d.dp(1).toFloat(), 0x66000000)
                gravity = Gravity.CENTER
            }
            mapLabelLayer.addView(tv, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = (dx + cx * scale - d.dp(40)).toInt()
                topMargin = (dy + cy * scale - d.dp(12)).toInt()
            })
        }
    }

    private fun loadMap(force: Boolean) {
        val l = link ?: return
        if (mapLoading) return
        mapLoading = true
        io.execute {
            val bytes = l.fetchMap()
            if (bytes != null) store.saveMap(bytes)
            val local = bytes ?: store.loadMap()
            val bmp = local?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            ui.post {
                mapLoading = false
                if (bmp != null) {
                    mapBitmap = bmp
                    mapImage.setImageBitmap(bmp)
                    mapHint.visibility = View.GONE
                    renderRoomLabels()
                    if (force) log("✓ 地图已刷新")
                } else if (isCloud()) {
                    // 云端首次建图后才有原图；没有就说清楚，别让人以为坏了
                    mapHint.visibility = View.VISIBLE
                    mapHint.text = "云端还没有返回官方地图\n建图完成后官方原图才会出现在这里"
                } else if (force) {
                    toast("地图获取失败")
                }
            }
        }
    }

    private fun refresh() {
        val l = link ?: return
        if (loading) return
        loading = true
        io.execute {
            var next = 15000L
            try {
                val st = l.fetchState()
                next = if (st.busy) 5000L else 15000L
                pollTick++
                // 实体集合不会秒变，15 秒扫一次就够，省下带宽
                if (pollTick == 1 || pollTick % 3 == 0) {
                    val fresh = try {
                        when (l) {
                            is HaLink -> l.discover()
                            is ServerLink -> l.discover()
                            is CloudLink -> l.discover()
                            else -> null
                        }
                    } catch (_: Exception) { null }
                    if (fresh != null) index = fresh
                }
                val raw = when (l) {
                    is HaLink -> l.lastRaw
                    is CloudLink -> l.lastRaw
                    is ServerLink -> l.lastRaw
                    else -> ""
                }
                if (raw.isNotBlank()) store.saveState(raw)
                // 实体清单只有 HA 侧才有；云模式别拿空索引把存档覆盖掉
                if (l is HaLink) {
                    try { store.saveEntities(index.ofDevice(entPrefix())) } catch (_: Exception) {
                    }
                }
                maybeRecord(st)
                cacheRooms(st)
                ui.post {
                    offline = false
                    cloudFails = 0
                    // HA 能应答但设备实体是 unavailable：控制链路断在 HA 之外（多为厂商云挂了）
                    devOff = st.haState == "unavailable" || st.haState == "unknown"
                    showBanner(
                        when {
                            !devOff -> null
                        isCloud() -> "设备离线 · 云端连不上机器人，指令发不出去"
                        link is ServerLink -> "机器人离线 · 未连上本地服务器（确认本地模式后重启机器人）"
                        else -> "设备离线 · 云端链路可能中断，控制已停用"
                        }
                    )
                    render(st)
                    if (mapBitmap == null) loadMap(false)
                    // fetchState 已填充 lastRooms；冷启动地图走缓存时 loadMap 不会被触发，
                    // 所以每轮刷新都重绘一次标签（幂等，先 removeAllViews）
                    renderRoomLabels()
                    rebuildPages()
                }
            } catch (e: Exception) {
                ui.post {
                    // 云直连连续失败：大概率是厂商那边挂了，切本地（如果配过）
                    if (isCloud()) {
                        cloudFails++
                        if (cloudFails >= 3) {
                            degradeToLocal(e.message?.take(40) ?: "连接中断")
                            return@post
                        }
                    }
                    val wasOnline = !offline
                    offline = true
                    if (wasOnline) {
                        log("✗ 读取失败：${e.message}")
                        // 断线后先把存档亮出来，别让界面停在旧值上还装作在线
                        val cached = store.loadState()
                        if (cached != null && state == null) render(VacuumState(cached))
                        if (mapBitmap == null) {
                            store.loadMap()?.let { b ->
                                BitmapFactory.decodeByteArray(b, 0, b.size)?.let {
                                    mapBitmap = it
                                    mapImage.setImageBitmap(it)
                                    mapHint.visibility = View.GONE
                                }
                            }
                        }
                    }
                    val ts = store.stateTs()
                    subView.text = "离线 · 显示存档"
                    showBanner(
                        if (link is ServerLink) "本地服务器不可达 · 显示 ${stamp(ts)} 的存档，控制已停用"
                        else "云端不可达 · 显示 ${stamp(ts)} 的存档，控制已停用"
                    )
                    actionWrap.alpha = 0.45f
                    if (::landingRoot.isInitialized && landingRoot.visibility == View.VISIBLE) updateLandingStatus(state)
                    rebuildPages()
                }
            } finally {
                loading = false
                ui.postDelayed({ refresh() }, next)
            }
        }
    }

    /** 清扫结束落一条本地记录：起扫时累计面积/时长，回到基站时结算 */
    private fun maybeRecord(st: VacuumState) {
        if (st.busy) {
            wasBusy = true
            runArea = maxOf(runArea, st.area)
            runMinutes = maxOf(runMinutes, st.minutes)
            val r = st.roomName(st.currentSegment)
            if (r.isNotBlank() && !runRooms.contains(r)) {
                runRooms = if (runRooms.isBlank()) r else "$runRooms、$r"
            }
        } else if (wasBusy) {
            wasBusy = false
            if (runArea > 0 || runMinutes > 0) store.addRecord(runArea, runMinutes, runRooms)
            runArea = 0
            runMinutes = 0
            runRooms = ""
        }
    }

    private fun cacheRooms(st: VacuumState) {
        val rooms = st.rooms()
        if (rooms.isEmpty()) return
        val sb = StringBuilder()
        rooms.forEach { sb.append(it.id).append('\u0001').append(it.name).append('\u0001').append(it.icon).append('\n') }
        prefs.edit().putString("rooms", sb.toString()).apply()
    }

    private fun cachedRooms(): List<Room> {
        val raw = prefs.getString("rooms", "") ?: return emptyList()
        return raw.split('\n').filter { it.isNotBlank() }.mapNotNull { line ->
            val parts = line.split('\u0001')
            if (parts.size < 2) return@mapNotNull null
            val id = parts[0].toIntOrNull() ?: return@mapNotNull null
            Room(id, parts[1], parts.getOrElse(2) { "" })
        }
    }

    private fun restoreAndConnect() {
        val mode = prefs.getString("mode", "server") ?: "server"
        val haBase = prefs.getString("ha_base", DEFAULT_BASE) ?: DEFAULT_BASE
        val haToken = prefs.getString("ha_token", "") ?: ""
        val cloudUser = prefs.getString("cloud_user", "") ?: ""
        val cloudPass = prefs.getString("cloud_pass", "") ?: ""
        val cloudDid = prefs.getString("cloud_did", "") ?: ""

        cloud = null
        cloudLink = null
        serverLink = null
        link = when {
            mode == "server" && (prefs.getString("server_base", "") ?: "").isNotBlank() -> {
                val sl = ServerLink(prefs.getString("server_base", "") ?: "")
                serverLink = sl
                sl
            }
            mode == "cloud" && cloudUser.isNotBlank() && cloudDid.isNotBlank() &&
                (cloudPass.isNotBlank() || (prefs.getString("cloud_refresh", "") ?: "").isNotBlank()) -> {
                val c = MovaCloud(cloudUser, cloudPass, cloudDid)
                // 验证码登录只有 refresh_token，没有密码；冷启动先拿它续期
                c.restoreSession(
                    prefs.getString("cloud_access", "") ?: "",
                    prefs.getString("cloud_refresh", "") ?: ""
                )
                val cl = CloudLink(c, cachedRooms())
                cloud = c
                cloudLink = cl
                cl
            }
            mode == "local" && (prefs.getString("local_host", "") ?: "").isNotBlank() ->
                LocalLink(
                    prefs.getString("local_host", "") ?: "",
                    prefs.getString("local_token", "") ?: "",
                    cachedRooms()
                )
            haToken.isNotBlank() -> HaLink(haBase, haToken, ent())
            else -> null
        }

        // 冷启动先亮存档，避免白屏等网络
        store.loadState()?.let { render(VacuumState(it)) }
        store.loadMap()?.let { b ->
            BitmapFactory.decodeByteArray(b, 0, b.size)?.let {
                mapBitmap = it
                mapImage.setImageBitmap(it)
                mapHint.visibility = View.GONE
            }
        }
        renderRooms(cachedRooms())
        subView.setOnClickListener { openChannelChoice() }
        if (link == null) {
            subView.text = "未配置连接，点这里选择服务器"
            mapHint.visibility = View.VISIBLE
            mapHint.text = "还没配置连接\n点这里选择官方服务器或本地服务器"
            mapHint.setOnClickListener { openChannelChoice() }
            actionWrap.alpha = 0.45f
            openChannelChoice()
            return
        }
        if (link?.isLocal == true && link !is ServerLink) {
            mapHint.visibility = View.VISIBLE
            if (isCloud()) {
                mapHint.text = "正在从云端取官方地图…"
                mapHint.setOnClickListener { openCloudSheet() }
            } else {
                mapHint.text = "直连模式不提供户型图\n房间来自上次本地集成的缓存"
            }
        }
        applyModeChrome()
        // 云模式：本机缓存的是本地服务器渲染的图，先让位给官方原图（否则
        // mapBitmap 非空，refresh 里就不会再去拉云端地图）
        if (isCloud()) {
            mapBitmap = null
            mapImage.setImageDrawable(null)
            mapHint.visibility = View.VISIBLE
            mapHint.text = "正在从云端取官方地图…"
        }
        log("开始连接 ${link?.label}")
        // 云模式先验登录：官方服务停了/账号失效，直接降级到本地服务器
        if (isCloud()) preverifyCloud() else refresh()
    }

    /**
     * 官方服务器先验。
     *
     * 登录失败（服务停摆、账号失效、出门在外连不上）时，如果配过本地服务器
     * 地址就自动切过去——这就是「官方登不上就切本地」的落点，不用用户手动改。
     */
    private fun preverifyCloud() {
        val c = cloud
        if (c == null) {
            refresh()
            return
        }
        subView.text = "正在登录官方服务器…"
        io.execute {
            var err: String? = null
            try {
                c.login()
                c.deviceInfo()
            } catch (e: Exception) {
                err = e.message ?: "登录失败"
            }
            ui.post post@{
                if (err == null) {
                    log("✓ 官方服务器已登录")
                    refresh()
                    return@post
                }
                log("✗ 官方服务器不可用：$err")
                val base = prefs.getString("server_base", "") ?: ""
                if (base.isBlank()) {
                    toast("官方服务器连不上，且没有配置本地服务器")
                    refresh()
                    return@post
                }
                degradeToLocal("登录失败")
            }
        }
    }

    /** 官方通道不可用时落到本地服务器：改 mode、换 link、重连 */
    private fun degradeToLocal(reason: String) {
        val base = prefs.getString("server_base", "") ?: ""
        if (base.isBlank()) {
            toast("官方服务器不可用（$reason），且没有配置本地服务器")
            return
        }
        toast("官方服务器不可用（$reason），已切到本地服务器")
        log("→ 自动降级到本地服务器 $base")
        prefs.edit().putString("mode", "server").apply()
        cloud = null
        cloudLink = null
        cloudFails = 0
        val sl = ServerLink(base)
        serverLink = sl
        link = sl
        mapHint.visibility = View.VISIBLE
        mapHint.text = "正在连接本地服务器…"
        applyModeChrome()
        refresh()
    }

    /**
     * 切换服务（唯一入口，对应官方「账号/登录」这一层）。
     *
     * 云端 = 手机号 + 短信验证码登录厂商云；本地 = 填家里的 dreema-local 地址。
     * 两条通道控制同一台机器人，清扫记录会合并显示。
     */
    private fun openChannelChoice() {
        var dlg: Dialog? = null
        dlg = d.sheet { body ->
            val cur = prefs.getString("mode", "server") ?: "server"
            val who = when (cur) {
                "cloud" -> "云端 · " + (prefs.getString("cloud_phone", "") ?: "")
                "server" -> "本地 · " + (prefs.getString("server_base", DEFAULT_SERVER) ?: "")
                else -> "本地集成"
            }
            body.addView(d.text("切换服务", 16f, Design.TEXT, true), topMargin(2))
            body.addView(d.text("当前：$who", 12f, Design.GOLD, true), topMargin(4))
            body.addView(d.text(
                "两种方式控制的是同一台机器人，清扫记录会自动合并。",
                12f, Design.TEXT3
            ), topMargin(4))

            fun entry(title: String, sub: String, onClick: () -> Unit) {
                val card = d.card(16, 14, 16)
                card.addView(d.text(title, 15f, Design.TEXT, true))
                card.addView(d.text(sub, 11.5f, Design.TEXT3), topMargin(4))
                d.touchable(card) { dlg?.dismiss(); onClick() }
                body.addView(card, topMargin(8))
            }

            entry(
                "登录云端账号",
                "手机号 + 短信验证码。离开家也能控制，地图用官方原图。"
            ) { openCloudLoginPage() }

            entry(
                "连接本地服务器",
                "填家里的 本地服务器地址。厂商停服也能用，功能最全。"
            ) { openLocalLoginPage() }
        }
    }

    /** 云端登录：手机号 + 验证码。登录成功后把设备与令牌一起落到本机。 */
    private fun openCloudLoginPage() {
        var dlgRef: Dialog? = null
        val dlg = d.page("登录云端") { content ->
            // 先把「一键登录」的位置留出来：服务器上存了 HA 带来的账号就直接给按钮
            val quickWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            content.addView(quickWrap)
            val base = prefs.getString("server_base", DEFAULT_SERVER) ?: DEFAULT_SERVER
            io.execute {
                val acc = try {
                    ServerLink(base).fetchCloudAccount()
                } catch (_: Exception) {
                    null
                }
                if (acc != null && acc.optBoolean("ok") &&
                    (acc.optString("password").isNotBlank() || acc.optString("refresh_token").isNotBlank())
                ) {
                    val u = acc.optString("username")
                    val p = acc.optString("password")
                    val rt = acc.optString("refresh_token")
                    val did = acc.optString("did")
                    ui.post {
                        val card = d.card(16, 14, 16)
                        card.addView(d.text("已保存的云端账号", 13f, Design.TEXT, true))
                        card.addView(d.text(acc.optString("masked").ifBlank { u }, 11.5f, Design.TEXT3),
                            topMargin(4))
                        val btn = d.pillButton("一键登录", Design.GOLD_SOFT, Design.GOLD) {
                            toast("正在登录…")
                            io.execute {
                                val err = try {
                                    val mc = MovaCloud(u, p, did)
                                    // 官方 App 的 refresh_token 优先：不用密码、不用验证码
                                    val byRefresh = rt.isNotBlank() && mc.loginByRefresh(rt)
                                    if (!byRefresh) mc.login()
                                    prefs.edit()
                                        .putString("mode", "cloud")
                                        .putString("cloud_phone", u)
                                        .putString("cloud_user", u)
                                        .putString("cloud_pass", p)
                                        .putString("cloud_did", did)
                                        .putString("cloud_access", mc.token)
                                        .putString("cloud_refresh", mc.refreshToken)
                                        .apply()
                                    null
                                } catch (e: Exception) {
                                    e.message ?: e.javaClass.simpleName
                                }
                                ui.post {
                                    if (err == null) {
                                        toast("已登录云端")
                                        dlgRef?.dismiss()
                                        switchHaMode(true) { restoreAndConnect() }
                                    } else {
                                        toast("登录失败：${err.take(120)}")
                                    }
                                }
                            }
                        }
                        card.addView(btn, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = d.dp(10) })
                        quickWrap.addView(card, topMargin(8))
                    }
                }
            }

            val phone = input("请输入手机号", prefs.getString("cloud_phone", "") ?: "")
            phone.inputType = android.text.InputType.TYPE_CLASS_PHONE
            val code = input("6 位验证码", "")
            code.inputType = android.text.InputType.TYPE_CLASS_NUMBER

            val card = d.card(16, 14, 18)
            card.addView(fieldLabel("手机号"))
            card.addView(phone, fullWidth())
            card.addView(fieldLabel("验证码"))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(code, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            var left = 0
            val sendBtn = d.pillButton("获取验证码", Design.GOLD_SOFT, Design.GOLD)
            row.addView(sendBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = d.dp(10) })
            card.addView(row, fullWidth())

            fun tick() {
                if (left > 0) {
                    sendBtn.text = "${left}s"
                    left--
                    ui.postDelayed({ if (sendBtn.isAttachedToWindow) tick() }, 1000)
                } else {
                    sendBtn.text = "获取验证码"
                    sendBtn.isEnabled = true
                }
            }

            d.touchable(sendBtn) {
                val p = phone.text.toString().trim()
                if (p.length < 6) {
                    toast("请先填手机号")
                    return@touchable
                }
                sendBtn.isEnabled = false
                left = 60
                tick()
                io.execute {
                    val msg = try {
                        MovaCloud(p, "", "").sendSmsCode(p)
                    } catch (e: Exception) {
                        "发送失败：${e.message?.take(120) ?: "未知错误"}"
                    }
                    ui.post {
                        toast(msg)
                        if (msg.startsWith("发送失败")) {
                            left = 0
                            sendBtn.isEnabled = true
                            sendBtn.text = "获取验证码"
                        }
                    }
                }
            }

            content.addView(card, topMargin(8))

            val go = d.text("登录", 15f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = d.round(Design.GOLD, 100)
                setPadding(0, d.dp(14), 0, d.dp(14))
            }
            d.touchable(go) {
                val p = phone.text.toString().trim()
                val c = code.text.toString().trim()
                if (p.length < 6 || c.length < 4) {
                    toast("手机号和验证码都要填")
                    return@touchable
                }
                toast("正在登录…")
                io.execute {
                    val err = try {
                        val mc = MovaCloud(p, "", "")
                        mc.loginBySms(p, c)
                        val did = mc.listDevices().optJSONObject(0)?.optString("did") ?: ""
                        if (did.isBlank()) throw MovaCloud.CloudException("这个账号下没有设备")
                        mc.did = did
                        prefs.edit()
                            .putString("mode", "cloud")
                            .putString("cloud_phone", p)
                            .putString("cloud_user", p)
                            .putString("cloud_pass", "")
                            .putString("cloud_did", did)
                            .putString("cloud_access", mc.token)
                            .putString("cloud_refresh", mc.refreshToken)
                            .apply()
                        null
                    } catch (e: Exception) {
                        e.message ?: e.javaClass.simpleName
                    }
                    ui.post {
                        if (err == null) {
                            toast("已登录云端")
                            dlgRef?.dismiss()
                            // 顺手把 HA 侧也切回官方（没配 HA 就跳过）
                            switchHaMode(true) { restoreAndConnect() }
                        } else {
                            toast("登录失败：${err.take(140)}")
                        }
                    }
                }
            }
            content.addView(go, topMargin(14))

            val pwd = d.text("用密码登录", 13f, Design.GOLD, true).apply { gravity = Gravity.CENTER }
            d.touchable(pwd) { openCloudPasswordLogin(phone.text.toString().trim()) }
            content.addView(pwd, topMargin(14))

            content.addView(d.warn(
                "验证码登录是新设备的标准方式；登录一次后令牌会存在本机，" +
                        "以后自动续期，不用反复收码。若提示验签异常，先用下面的密码登录。"
            ), topMargin(8))
        }
        dlgRef = dlg
        attachPage(dlg) { }
    }

    /**
     * 密码登录（实测可用）。
     *
     * 为什么留着：短信发码接口 `/dreame-auth/v2/oauth/sms` 的验签规则还没破，
     * 拿不到 code 就没法走验证码。密码登录是同一条 OAuth 接口的另一个 grant，
     * 已经跑通，保证新设备能登进来。
     */
    private fun openCloudPasswordLogin(prePhone: String) {
        var dlg: Dialog? = null
        dlg = d.sheet { body ->
            body.addView(d.text("密码登录", 16f, Design.TEXT, true), topMargin(2))
            val ph = input("手机号", prePhone)
            ph.inputType = android.text.InputType.TYPE_CLASS_PHONE
            val pw = input("密码", "")
            pw.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            body.addView(fieldLabel("手机号")); body.addView(ph)
            body.addView(fieldLabel("密码")); body.addView(pw)

            val go = d.pillButton("登录", Design.GOLD_SOFT, Design.GOLD)
            d.touchable(go) {
                val p = ph.text.toString().trim()
                val w = pw.text.toString().trim()
                if (p.length < 6 || w.isBlank()) {
                    toast("手机号和密码都要填")
                    return@touchable
                }
                toast("正在登录…")
                io.execute {
                    val err = try {
                        val mc = MovaCloud(p, w, "")
                        mc.login()
                        val did = mc.listDevices().optJSONObject(0)?.optString("did") ?: ""
                        if (did.isBlank()) throw MovaCloud.CloudException("这个账号下没有设备")
                        prefs.edit()
                            .putString("mode", "cloud")
                            .putString("cloud_phone", p)
                            .putString("cloud_user", p)
                            .putString("cloud_pass", w)
                            .putString("cloud_did", did)
                            .putString("cloud_access", mc.token)
                            .putString("cloud_refresh", mc.refreshToken)
                            .apply()
                        null
                    } catch (e: Exception) {
                        e.message ?: e.javaClass.simpleName
                    }
                    ui.post {
                        if (err == null) {
                            toast("已登录云端")
                            dlg?.dismiss()
                            switchHaMode(true) { restoreAndConnect() }
                        } else {
                            toast("登录失败：${err.take(140)}")
                        }
                    }
                }
            }
            body.addView(go, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = d.dp(14) })
            body.addView(d.warn("密码登录是同一条 OAuth 接口的另一个 grant，实测可用。"), topMargin(6))
        }
    }

    /** 本地登录：填地址、测一下、保存。 */
    private fun openLocalLoginPage() {
        var dlgRef: Dialog? = null
        val dlg = d.page("连接本地服务器") { content ->
            val base = input(
                "http://192.168.1.10:8099",
                prefs.getString("server_base", DEFAULT_SERVER) ?: DEFAULT_SERVER
            )
            val card = d.card(16, 14, 18)
            card.addView(fieldLabel("本地服务器地址"))
            card.addView(base, fullWidth())
            content.addView(card, topMargin(8))

            val test = d.pillButton("测试连接", Design.GOLD_SOFT, Design.GOLD)
            d.touchable(test) {
                val b = base.text.toString().trim().trimEnd('/')
                if (b.isBlank()) {
                    toast("先填地址")
                    return@touchable
                }
                io.execute {
                    val msg = try {
                        val snap = JSONObject(
                            (URL("$b/api/state").openConnection() as java.net.HttpURLConnection)
                                .also { it.connectTimeout = 6000; it.readTimeout = 6000 }
                                .inputStream.bufferedReader().use { it.readText() }
                        )
                        "连通：${snap.optString("model")} · ${if (snap.optBoolean("online")) "机器人在线" else "机器人未连本地"}"
                    } catch (e: Exception) {
                        "连不上：${e.message?.take(100)}"
                    }
                    ui.post { toast(msg) }
                }
            }
            content.addView(test, topMargin(12))

            val go = d.text("保存并连接", 15f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = d.round(Design.GOLD, 100)
                setPadding(0, d.dp(14), 0, d.dp(14))
            }
            d.touchable(go) {
                val b = base.text.toString().trim().trimEnd('/')
                if (b.isBlank()) {
                    toast("先填地址")
                    return@touchable
                }
                prefs.edit().putString("mode", "server").putString("server_base", b).apply()
                toast("已切到本地服务器")
                dlgRef?.dismiss()
                // 顺手把 HA 侧也切到本地（没配 HA 就跳过）
                switchHaMode(false) { restoreAndConnect() }
            }
            content.addView(go, topMargin(14))
            content.addView(d.warn(
                "地址是运行本地服务器的那台机器，默认 192.168.1.10:8099。"
            ), topMargin(8))
        }
        dlgRef = dlg
        attachPage(dlg) { }
    }

    // ------------------------------------------------------------------ 工具

    /** 只读状态/数值的中文化：枚举值翻成中文，纯数字原样返回。 */
    private fun stateText(objId: String, raw: String): String {
        val v = raw.trim()
        if (v.isEmpty()) return "—"
        if (v.toDoubleOrNull() != null) return v
        // 有些只读项（定时任务、DND）是整段 JSON，原样铺在界面上没法看
        if (v.startsWith("{") || v.startsWith("[")) {
            return if (v == "{}" || v == "[]") "—" else if (v.length > 42) v.take(42) + "…" else v
        }
        val key = v.lowercase().replace('-', '_').replace(' ', '_')
        val hit = mapState[key]
        if (hit != null) return hit
        // 个别实体用的是自己的一套枚举，交给选项映射兜底
        val opt = optionLabel(objId, v)
        return if (opt == v && v.any { it.isLetter() }) opt.replace('_', ' ') else opt
    }

    private fun optionLabel(objId: String, value: String): String {
        val key = objId.substringAfter(entPrefix()).trimStart('_')
        val map = when {
            key.contains("water_temperature") -> mapTemp
            key.contains("mop_wash") -> mapWash
            key.contains("drying_time") -> mapHours
            key.contains("auto_empty") -> mapEmpty
            key.contains("recleaning") -> mapReclean
            key.contains("cleangenius_mode") -> mapGenius
            key.contains("fan_speed") -> VacuumState.FAN_TEXT
            key.contains("mop_pad_humidity") -> VacuumState.HUMIDITY_TEXT
            key.contains("cleaning_mode") -> mapMode
            else -> null
        }
        // 本地服务器给的是语义字符串（hot / daily），云端属性返回的是档位序号（3 / 1）。
        // 下面顺序全部按 12-03 官方 App 实机逐项点选核对：
        //   水温 0常温/1微温/2温热/3高温；水量 0节水/1日常/2深度；
        //   烘干时长 2→2h / 3→3h / 4→4h（值就是小时数）；集尘 0关闭/1日常/2智能/3舒适。
        val semantic: String = if (value.toIntOrNull() != null) {
            val seq: List<String?>? = when {
                key.contains("water_temperature") -> listOf("normal", "mild", "warm", "hot")
                key.contains("mop_wash") -> listOf("water_saving", "daily", "deep")
                key.contains("drying_time") -> listOf(null, null, "2h", "3h", "4h")
                key.contains("auto_empty") -> listOf("off", "daily", "smart", "comfort")
                else -> null
            }
            seq?.getOrNull(value.toInt()) ?: value
        } else value
        return map?.get(semantic) ?: semantic.ifBlank { "—" }
    }

    private fun log(line: String) {
        val t = DateFormat.format("HH:mm:ss", System.currentTimeMillis()).toString()
        logs.add(0, "$t  $line")
        while (logs.size > 30) logs.removeAt(logs.size - 1)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val DEFAULT_BASE = "http://192.168.1.10:8123"
        private const val DEFAULT_SERVER = "http://192.168.1.10:8099"
        private const val DEFAULT_ENTITY = "vacuum.p10s_pro_ultra"

        private val mapTemp = mapOf("normal" to "常温", "mild" to "微温", "warm" to "温热", "hot" to "高温")
        /** 洗拖布水温的官方说明文案（截自官方 App 16:03），key 为云端档位数字 */
        private val tempDesc = mapOf(
            "0" to "关闭加热，常温洗布省电节能。",
            "1" to "温水洗拖布，溶解常见污渍。",
            "2" to "热水洗拖布，瓦解顽固污渍。",
            "3" to "高温洗拖布，深度消杀除菌。"
        )
        private val mapWash = mapOf("deep" to "深度", "daily" to "日常", "water_saving" to "节水")
        private val mapHours = mapOf("2h" to "2h", "3h" to "3h", "4h" to "4h")
        /** 官方「自动集尘」四项（实机核对 12-03） */
        private val mapEmpty = mapOf(
            "off" to "关闭", "daily" to "日常", "smart" to "智能", "comfort" to "舒适",
            "standard" to "标准", "high_frequency" to "高频", "low_frequency" to "低频"
        )
        private val mapReclean = mapOf("off" to "关闭", "in_deep_mode" to "深度模式", "in_all_modes" to "所有模式")
        private val mapGenius = mapOf(
            "routine_cleaning" to "日常清扫", "deep_cleaning" to "深度清扫",
            "vacuum_and_mop" to "扫拖同时", "mop_after_vacuum" to "先扫后拖", "off" to "关闭"
        )
        private val mapMode = mapOf(
            "Sweeping" to "单扫", "Mopping" to "单拖",
            "Sweeping and mopping" to "扫拖", "Mopping after sweeping" to "先扫后拖"
        )

        /** 只读实体的通用枚举 → 中文。 */
        private val mapState = mapOf(
            "installed" to "已安装", "not_installed" to "未安装", "missing" to "未安装",
            "on" to "开", "off" to "关", "yes" to "是", "no" to "否",
            "true" to "开", "false" to "关",
            "enabled" to "已开启", "disabled" to "已关闭",
            "docked" to "在基站", "charging" to "充电中", "charging_complete" to "充电完成",
            "charging_completed" to "充电完成",
            "cleaning" to "清扫中", "paused" to "已暂停", "returning" to "回充中",
            "returning_to_wash" to "回基站洗拖布", "back_home" to "返回基站中",
            "idle" to "待机", "error" to "故障", "unavailable" to "不可用",
            "emptying" to "集尘中", "washing" to "洗拖布中", "drying" to "烘干中",
            "sweeping" to "清扫中", "mopping" to "拖地中",
            "second_cleaning" to "二次清洁中", "spot_cleaning" to "定点清洁中",
            "building" to "建图中", "updating" to "升级中", "sleeping" to "休眠",
            "unknown" to "未知", "full" to "已满", "empty" to "空",
            "normal" to "正常", "abnormal" to "异常", "none" to "无",
            "ready" to "就绪", "running" to "进行中", "completed" to "已完成",
            "stopped" to "已停止", "standby" to "待机", "ota" to "固件升级中",
            "low" to "低", "medium" to "中", "high" to "高", "max" to "最高", "min" to "最低",
            "light" to "轻度", "heavy" to "重度",
            "silent" to "静音", "standard" to "标准", "strong" to "强力", "turbo" to "超强",
            "deep" to "深度", "daily" to "日常", "water_saving" to "节水",
            "mild" to "微温", "warm" to "温热", "hot" to "高温",
            "2h" to "2 小时", "3h" to "3 小时", "4h" to "4 小时",
            "slightly_dry" to "偏干", "moist" to "适中", "wet" to "偏湿",
            "vacuum_and_mop" to "扫拖同时", "mop_after_vacuum" to "先扫后拖",
            "routine_cleaning" to "日常清扫", "deep_cleaning" to "深度清扫",
            "in_deep_mode" to "深度模式", "in_all_modes" to "所有模式",
            "high_frequency" to "高频", "low_frequency" to "低频",
            "sweeping_and_mopping" to "扫拖", "mopping_after_sweeping" to "先扫后拖"
        )
    }
}
