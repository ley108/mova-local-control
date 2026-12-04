package com.mova.local

import org.json.JSONArray
import org.json.JSONObject

/**
 * 连接抽象。界面只认这个接口，不关心背后是 HA 还是局域网。
 *
 * 两种实现：
 *  - [HaLink]     走 Home Assistant REST，能力最全（地图、房间、基站、耗材重置）
 *  - [LocalLink]  走局域网 miIO UDP 54321，不依赖 HA 也不依赖厂商云，但只有基础控制
 *
 * 之所以要两套：HA 是单点，升级/改配置/容器挂掉时会整体失联；
 * 而机器人本身一直在局域网里，只要 token 在手就能直接对话。
 */
interface RobotLink {
    val label: String
    val isLocal: Boolean

    /** 读一次状态。内部自行把底层协议翻译成 HA 的属性结构，界面无需分支。 */
    fun fetchState(): VacuumState

    /** 执行动作。domain/service 沿用 HA 的命名，便于界面统一调用。 */
    fun call(domain: String, service: String, body: JSONObject): String

    /** 地图截图。直连模式拿不到，返回 null。 */
    fun fetchMap(): ByteArray?

    /**
     * 地图叠加数据（房间清单 + 机器人位置），与本地服务器 `/api/rooms` 同构。
     * 云模式也能给出这份数据，这样首页的房间编号气泡、房间名、机器人点在
     * 任何通道下都长一样。
     */
    fun roomsData(): JSONObject? = null
}

// ------------------------------------------------------------------ HA 通道

class HaLink(
    baseUrl: String,
    token: String,
    private val entityId: String
) : RobotLink {

    private val client = HaClient(baseUrl, token)

    override val label: String = "Home Assistant"
    override val isLocal: Boolean = false

    /** 最近一次读取的原始属性，界面用它取房间表缓存给直连模式用 */
    var lastAttributes: JSONObject? = null
        private set

    /** 上一次全量扫描的结果。设置页的「能有什么功能」由它决定。 */
    var index: EntityIndex = EntityIndex(emptyList())
        private set

    /** 上一次 /api/states/vacuum.xxx 的原始响应，用于写本地存档 */
    var lastRaw: String = ""
        private set

    override fun fetchState(): VacuumState {
        val body = client.get("/api/states/$entityId")
        lastRaw = body
        val raw = JSONObject(body)
        lastAttributes = raw.optJSONObject("attributes")
        return VacuumState(raw)
    }

    /** 读任意实体状态。开关、下拉、按钮这些非 vacuum 实体都走这里。 */
    fun entity(id: String): JSONObject = JSONObject(client.get("/api/states/$id"))

    /**
     * 全量扫描一次 /api/states，把属于这台设备的实体都建进索引。
     *
     * 这是「功能不写死」的关键：不同机型/固件暴露的实体不同（地毯增压、UV 杀菌、
     * 毛发压缩只有部分机型有）。扫到什么就显示什么，等价于官方 App 按机型下发。
     */
    fun discover(): EntityIndex {
        val arr = JSONArray(client.get("/api/states"))
        val slug = entityId.substringAfter('.')
        val out = ArrayList<Ent>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("entity_id")
            if (id.isBlank()) continue
            val attrs = o.optJSONObject("attributes") ?: JSONObject()
            val friendly = attrs.optString("friendly_name", "")
            val obj = id.substringAfter('.')
            // 只收这台设备的实体：要么 object_id 带 slug 前缀，要么是它自己的 sensor
            if (!obj.startsWith(slug)) continue
            out.add(
                Ent(
                    id = id,
                    state = o.optString("state"),
                    name = EntityIndex.cnName(slug, obj, friendly),
                    attrs = attrs
                )
            )
        }
        index = EntityIndex(out)
        return index
    }

    override fun call(domain: String, service: String, body: JSONObject): String {
        val payload = JSONObject(body.toString())
        if (!payload.has("entity_id")) payload.put("entity_id", entityId)
        return client.callService(domain, service, payload)
    }

    override fun fetchMap(): ByteArray? = try {
        client.bytes("/api/camera_proxy/camera.${entityId.substringAfter('.')}_map")
    } catch (e: Exception) {
        null
    }
}

// ------------------------------------------------------------- 局域网直连通道

class LocalLink(
    host: String,
    token: String,
    private val cachedRooms: List<Room>
) : RobotLink {

    private val client = MiioClient(host, token)

    override val label: String = "局域网直连"
    override val isLocal: Boolean = true

    override fun fetchState(): VacuumState = VacuumState(buildPayload())

    /**
     * 把 miIO 的属性值翻译成 HA 的属性结构。
     * 这样做的好处是 [VacuumState] 只需要一套解析逻辑，界面也不需要知道当前走哪条通道。
     */
    private fun buildPayload(): JSONObject {
        val st = client.readStatus()
        val attrs = JSONObject()

        st.battery?.let { attrs.put("battery", it) }
        st.area?.let { attrs.put("cleaned_area", it) }
        st.minutes?.let { attrs.put("cleaning_time", it) }

        val code = st.error ?: 0
        attrs.put("has_error", code != 0)
        if (code != 0) attrs.put("error", st.faultText)

        st.suction?.let { attrs.put("fan_speed", FAN_KEYS.getOrElse(it) { "standard" }) }
        st.water?.let { attrs.put("mop_pad_humidity", HUM_KEYS.getOrElse(it) { "Moist" }) }
        st.mainBrush?.let { attrs.put("main_brush_left", it) }
        st.sideBrush?.let { attrs.put("side_brush_left", it) }
        st.filter?.let { attrs.put("filter_left", it) }

        if (cachedRooms.isNotEmpty()) {
            val arr = JSONArray()
            cachedRooms.forEach { r ->
                arr.put(JSONObject().put("id", r.id).put("name", r.name).put("icon", r.icon))
            }
            attrs.put("rooms", JSONObject().put("本地缓存", arr))
        }

        return JSONObject()
            .put("state", haStateOf(st.state))
            .put("attributes", attrs)
    }

    private fun haStateOf(code: Int?): String = when (code) {
        2, 9, 11, 18 -> "cleaning"
        3, 14 -> "paused"
        4, 13 -> "error"
        5, 15 -> "returning"
        else -> "docked"
    }

    override fun call(domain: String, service: String, body: JSONObject): String {
        when {
            domain == "vacuum" && service == "start" -> client.start()
            domain == "vacuum" && service == "pause" -> client.pause()
            domain == "vacuum" && service == "stop" -> client.stop()
            domain == "vacuum" && service == "return_to_base" -> client.goHome()
            domain == "vacuum" && service == "locate" -> client.findMe()

            domain == "vacuum" && service == "set_fan_speed" -> {
                val idx = FAN_KEYS.indexOf(body.optString("fan_speed")).coerceAtLeast(1)
                client.setSuction(idx)
            }

            domain == "dreame_vacuum" && service == "vacuum_clean_segment" -> {
                val arr = body.optJSONArray("segments") ?: JSONArray()
                val ids = ArrayList<Int>()
                for (i in 0 until arr.length()) ids.add(arr.optInt(i))
                if (ids.isEmpty()) throw MiioException("没有选中房间")
                client.cleanSegments(ids)
            }

            domain == "dreame_vacuum" && service == "vacuum_reset_consumable" ->
                throw MiioException("直连模式下重置耗材需要写设备属性，暂未开放。请切到 HA 模式操作。")

            else -> throw MiioException("直连模式不支持：$domain.$service")
        }
        return "ok"
    }

    override fun fetchMap(): ByteArray? = null

    companion object {
        val FAN_KEYS = listOf("silent", "standard", "strong", "turbo")
        val HUM_KEYS = listOf("Slightly dry", "Moist", "Wet")
    }
}
