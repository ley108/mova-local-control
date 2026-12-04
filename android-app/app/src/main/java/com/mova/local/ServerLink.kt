package com.mova.local

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 本地服务器通道：直连 本地服务器容器（默认 http://192.168.1.10:8099）。
 *
 * 这是 v5 的主通道。机器人 MQTT 长连接被本地 broker 接管后，所有状态和指令
 * 都从这台服务器进出——App 不再依赖厂商云，也不依赖 Home Assistant。
 *
 * 服务器接口（research/Dreame-local/dreame_local/app/web.py）：
 *   GET  /api/state          设备快照（含在线判断）
 *   POST /api/command        action / set / get / method 四种
 *   GET  /api/map.png        当前地图渲染
 *   GET  /api/rooms          房间 + 机器人实时位置 + 轨迹
 *   POST /api/rooms/action   选房清扫 / 划区 / 建图 / 地图请求
 *   GET  :8098/history       本地清扫记录（recorder.py）
 *
 * 翻译层职责与 [CloudLink] 相同：把服务器快照翻译成 HA 的属性结构，
 * 界面与 [VacuumState] 一行不用改。
 */
class ServerLink(private val base: String) : RobotLink {

    override val label: String = "本地服务器"
    override val isLocal: Boolean = true

    @Volatile
    var lastRaw: String = ""
        private set

    /** 最近一次 /api/rooms 的原始响应（含机器人位置与轨迹），地图页直接用 */
    @Volatile
    var lastRooms: JSONObject? = null
        private set

    private fun join(path: String): String {
        val b = base.trimEnd('/')
        return if (path.startsWith(":")) {
            // ":8098/history" 这类写法：换端口、复用主机
            val host = b.substringAfter("://").substringBefore('/')
            b.substringBefore("://") + "://" + host + path
        } else if (path.startsWith("/")) b + path else "$b/$path"
    }

    private fun http(
        path: String,
        method: String = "GET",
        body: String? = null,
        timeout: Int = 9000
    ): String {
        val conn = URL(join(path)).openConnection() as HttpURLConnection
        conn.connectTimeout = timeout
        conn.readTimeout = timeout
        conn.requestMethod = method
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) throw RuntimeException("HTTP $code：${text.take(140)}")
        return text
    }

    private fun command(body: JSONObject): JSONObject {
        val o = JSONObject(http("/api/command", "POST", body.toString()))
        if (!o.optBoolean("ok", false)) {
            throw RuntimeException(o.optString("error", "机器人拒绝了指令"))
        }
        return o
    }

    // ---------------------------------------------------------------- 状态

    override fun fetchState(): VacuumState {
        val snap = JSONObject(http("/api/state"))

        // 先抓房间，再拼状态——buildPayload 依赖 lastRooms 填 attributes.rooms，
        // 顺序反了首拍会缺房间，房间名条就空了。
        try {
            val r = JSONObject(http("/api/rooms"))
            if (r.optBoolean("ok", false)) lastRooms = r
        } catch (_: Exception) {
        }

        val payload = buildPayload(snap)
        lastRaw = payload.toString()
        return VacuumState(payload)
    }

    private fun i(o: JSONObject, k: String): Int {
        val v = o.opt(k) ?: return -1
        return when (v) {
            is Int -> v; is Long -> v.toInt(); is Double -> v.toInt()
            is String -> v.toIntOrNull() ?: -1
            else -> -1
        }
    }

    private fun buildPayload(s: JSONObject): JSONObject {
        val props = s.optJSONObject("props") ?: JSONObject()
        val attrs = JSONObject()

        attrs.put("battery", i(s, "battery"))
        attrs.put("cleaned_area", i(s, "cleaned_area"))
        // 设备是秒，界面按分钟显示
        val secs = i(s, "cleaning_time")
        if (secs >= 0) attrs.put("cleaning_time", secs / 60)
        attrs.put("cleaning_progress", i(props, "CLEANING_PROGRESS"))

        // 档位名对齐：服务器给 quiet，界面认 silent
        val suction = s.optString("suction", "")
        if (suction.isNotBlank()) attrs.put("fan_speed", SUCTION_MAP[suction] ?: suction)
        val water = s.optString("water", "")
        if (water.isNotBlank()) attrs.put("mop_pad_humidity", WATER_MAP[water] ?: water)
        val mode = s.optString("mode", "")
        if (mode.isNotBlank()) attrs.put("cleaning_mode", MODE_MAP[mode] ?: mode)

        // 状态：服务器已归一到 HA 词汇；细状态用 STATE 码翻译补上
        val stCode = i(s, "state_code")
        attrs.put("vacuum_state", STATE_NAME[stCode] ?: "")
        attrs.put("status", if (i(s, "charging") == 1) "charging" else "")

        val errCode = i(s, "error_code")
        val hasErr = errCode > 0 && errCode != 101
        attrs.put("has_error", hasErr)
        if (hasErr) attrs.put("error", s.optString("error", "").ifBlank { "错误码 $errCode" })

        // 耗材：百分比 + 剩余小时
        attrs.put("main_brush_left", i(props, "MAIN_BRUSH_LEFT"))
        attrs.put("side_brush_left", i(props, "SIDE_BRUSH_LEFT"))
        attrs.put("filter_left", i(props, "FILTER_LEFT"))
        attrs.put("sensor_dirty_left", i(props, "SENSOR_DIRTY_LEFT"))
        attrs.put("mop_pad_left", i(props, "MOP_PAD_LEFT"))
        attrs.put("silver_ion_left", i(props, "SILVER_ION_LEFT"))
        attrs.put("deodorizer_left", i(props, "DEODORIZER_LEFT"))
        attrs.put("main_brush_time_left", i(props, "MAIN_BRUSH_TIME_LEFT"))
        attrs.put("side_brush_time_left", i(props, "SIDE_BRUSH_TIME_LEFT"))
        attrs.put("filter_time_left", i(props, "FILTER_TIME_LEFT"))
        attrs.put("sensor_dirty_time_left", i(props, "SENSOR_DIRTY_TIME_LEFT"))
        attrs.put("mop_pad_time_left", i(props, "MOP_PAD_TIME_LEFT"))
        attrs.put("silver_ion_time_left", i(props, "SILVER_ION_TIME_LEFT"))
        attrs.put("deodorizer_time_left", i(props, "DEODORIZER_TIME_LEFT"))

        // 累计
        attrs.put("cleaning_count", i(s, "total_count"))
        attrs.put("total_cleaned_area", i(s, "total_area"))
        attrs.put("total_cleaning_time", i(s, "total_time") / 60)
        attrs.put("firmware_version", s.optString("ver", ""))

        // 常用开关状态
        attrs.put("child_lock", i(props, "CHILD_LOCK") == 1)
        attrs.put("resume_cleaning", i(props, "RESUME_CLEANING") == 1)
        attrs.put("carpet_boost", i(props, "CARPET_BOOST") == 1)
        attrs.put("dnd", props.optJSONArray("DND"))

        // 水箱 / 尘袋
        attrs.put("clean_water_tank_status", props.optString("CLEAN_WATER_TANK_STATUS", ""))
        attrs.put("dirty_water_tank_status", props.optString("DIRTY_WATER_TANK_STATUS", ""))
        attrs.put("dust_bag_status", props.optString("DUST_BAG_STATUS", ""))
        attrs.put("detergent_status", props.optString("DETERGENT_STATUS", ""))

        // 房间（HA 结构：{"地图名":[{id,name,icon}]}）
        val rooms = lastRooms?.optJSONArray("rooms")
        if (rooms != null && rooms.length() > 0) {
            val arr = JSONArray()
            for (k in 0 until rooms.length()) {
                val r = rooms.optJSONObject(k) ?: continue
                arr.put(JSONObject()
                    .put("id", r.optInt("id"))
                    .put("name", r.optString("name", "房间 ${r.optInt("id")}"))
                    .put("icon", ""))
            }
            attrs.put("rooms", JSONObject().put("本地地图", arr))
        }

        val online = s.optBoolean("online", false)
        return JSONObject()
            .put("state", if (online) s.optString("ha_state", "idle") else "unavailable")
            .put("attributes", attrs)
    }

    // ---------------------------------------------------------------- 动作

    override fun call(domain: String, service: String, body: JSONObject): String {
        when {
            domain == "vacuum" && service == "start" ->
                command(JSONObject().put("action", "start"))
            domain == "vacuum" && service == "pause" ->
                command(JSONObject().put("action", "pause"))
            domain == "vacuum" && service == "stop" ->
                command(JSONObject().put("action", "stop"))
            domain == "vacuum" && service == "return_to_base" ->
                command(JSONObject().put("action", "charge"))
            domain == "vacuum" && service == "locate" ->
                command(JSONObject().put("action", "LOCATE"))

            domain == "vacuum" && service == "set_fan_speed" -> {
                val key = body.optString("fan_speed")
                val name = SUCTION_REV[key] ?: throw RuntimeException("不认识吸力档：$key")
                command(JSONObject().put("set", "SUCTION_LEVEL").put("value", name))
            }

            domain == "vacuum" && service == "set_water" -> {
                val key = body.optString("water")
                val name = WATER_REV[key] ?: throw RuntimeException("不认识水量档：$key")
                command(JSONObject().put("set", "WATER_VOLUME").put("value", name))
            }

            domain == "vacuum" && service == "set_mode" -> {
                val key = body.optString("mode")
                val name = MODE_REV[key] ?: throw RuntimeException("不认识清洁模式：$key")
                command(JSONObject().put("set", "CLEANING_MODE").put("value", name))
            }

            domain == "dreame_vacuum" && service == "vacuum_clean_segment" -> {
                val arr = body.optJSONArray("segments") ?: JSONArray()
                val ids = JSONArray()
                for (k in 0 until arr.length()) ids.put(arr.optInt(k))
                if (ids.length() == 0) throw RuntimeException("没有选中房间")
                // 选房清扫走服务器的 rooms/action：它会自动带当前吸力水量
                JSONObject(http("/api/rooms/action", "POST",
                    JSONObject().put("action", "clean").put("ids", ids).toString()))
            }

            domain == "dreame_vacuum" && service == "vacuum_reset_consumable" -> {
                val key = body.optJSONObject("consumable")?.optString("key")
                    ?: body.optString("consumable")
                val act = RESET_ACTION[key] ?: throw RuntimeException("不认识耗材：$key")
                command(JSONObject().put("action", act))
            }

            // ------------------------------------------------ 本地模式直通层
            // 服务器 /api/command 的 action|set|get 是通用协议，下面把 HA 的
            // button/switch/select/number 四类域翻译过去。实体目录见 CATALOG。

            domain == "button" && service == "press" -> {
                val tail = entityTail(body)
                val act = BUTTON_ACTIONS[tail] ?: tail.uppercase()
                command(JSONObject().put("action", act))
            }

            domain == "switch" && (service == "turn_on" || service == "turn_off") -> {
                val spec = Cat.ITEMS[entityTail(body)] ?: throw RuntimeException("本地服务器不支持该开关")
                command(JSONObject().put("set", spec.prop)
                    .put("value", if (service == "turn_on") 1 else 0))
            }

            domain == "select" && service == "select_option" -> {
                val spec = Cat.ITEMS[entityTail(body)] ?: throw RuntimeException("本地服务器不支持该选项")
                val opt = body.optString("option")
                val v: Any = opt.toIntOrNull() ?: opt
                command(JSONObject().put("set", spec.prop).put("value", v))
            }

            domain == "number" && service == "set_value" -> {
                val spec = Cat.ITEMS[entityTail(body)] ?: throw RuntimeException("本地服务器不支持该数值项")
                command(JSONObject().put("set", spec.prop).put("value", body.optInt("value")))
            }

            else -> throw RuntimeException("本地服务器模式不支持：$domain.$service")
        }
        return "ok"
    }

    /** entity_id "switch.mova_child_lock" → 目录键 "child_lock" */
    private fun entityTail(body: JSONObject): String =
        body.optString("entity_id", "").substringAfter('.').removePrefix(SLUG + "_")

    /**
     * 合成实体索引：本地服务器模式没有 HA，功能清单由这份目录生成。
     * 目录里的属性名与机器人 MIoT 规格一一对应，读不到的项（机型不支持）
     * 会自动降级为只读或隐藏——效果等同于官方 App 按机型下发功能。
     */
    fun discover(): EntityIndex {
        val names = Cat.ITEMS.values.map { it.prop }.distinct()
        val values = HashMap<String, Any?>()
        try {
            val res = command(JSONObject().put("get", JSONArray(names)))
            val arr = res.optJSONArray("result") ?: JSONArray()
            var k = 0
            for (name in names) {
                val item = arr.optJSONObject(k)
                k++
                if (item == null) continue
                if (item.optInt("code", -1) == 0) {
                    values[name] = if (item.isNull("value")) null else item.opt("value")
                }
            }
        } catch (_: Exception) {
            // 读不到就用缓存快照里的 props 兜底
            try {
                val props = JSONObject(http("/api/state")).optJSONObject("props") ?: JSONObject()
                for (name in names) if (props.has(name)) values[name] = props.opt(name)
            } catch (_: Exception) {
            }
        }
        return EntityIndex(Cat.buildEntities(SLUG, values))
    }

    /** 划区清扫：areas 为地图坐标 [x1,y1,x2,y2]（毫米） */
    fun zoneClean(areas: JSONArray) {
        http("/api/rooms/action", "POST",
            JSONObject().put("action", "zone_clean").put("areas", areas).toString())
    }

    override fun roomsData(): JSONObject? = lastRooms

    override fun fetchMap(): ByteArray? = try {
        val conn = URL(join("/api/map.png")).openConnection() as HttpURLConnection
        conn.connectTimeout = 9000
        conn.readTimeout = 9000
        val data = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        if (conn.responseCode in 200..299) data else null
    } catch (_: Exception) {
        null
    }

    // ---------------------------------------------------------------- 附加能力

    /**
     * 本地清扫记录。
     *
     * v5 时代记录器是独立的 :8098 进程（容器重启后要手动拉起），现在记录功能
     * 并进了主服务（history.py，SQLite），所以先问 8099 的 /api/history，
     * 老部署（只有 :8098）才回退过去。
     */
    fun fetchHistory(): JSONArray? {
        try {
            val o = JSONObject(http("/api/history?limit=500", timeout = 6000))
            o.optJSONArray("history")?.let { if (it.length() > 0) return it }
        } catch (_: Exception) {
        }
        return try {
            val o = JSONObject(http(":8098/history", timeout = 6000))
            o.optJSONArray("history") ?: o.optJSONArray("records")
        } catch (_: Exception) {
            null
        }
    }

    /** 记录汇总（次数/面积/时长/来源计数），记录页顶部用 */
    fun fetchHistorySummary(): JSONObject? = try {
        JSONObject(http("/api/history?limit=1", timeout = 6000)).optJSONObject("summary")
    } catch (_: Exception) {
        null
    }

    /** 把云端补录/外部导入的记录推进服务器，服务端按 (start,end,source) 去重 */
    fun importHistory(records: JSONArray, source: String = "cloud"): JSONObject {
        if (records.length() == 0) return JSONObject().put("inserted", 0).put("skipped", 0)
        val body = JSONObject().put("source", source).put("records", records)
        return JSONObject(http("/api/history/import", "POST", body.toString(), timeout = 15000))
    }

    /** 清空服务器记录（source 为空则全清） */
    fun clearHistory(source: String = "") {
        val q = if (source.isBlank()) "" else "?source=$source"
        http("/api/history$q", "DELETE", null, timeout = 10000)
    }

    /** 服务器生成的 CSV（带 BOM，Excel 直接认中文），用于导出/分享 */
    fun historyCsv(): String = http("/api/history.csv", timeout = 15000)

    /**
     * 服务器上导出的云端账号（来自 HA 集成），用于「一键登录」。
     * 没有文件会返回 ok=false，调用方照常让用户手填。
     */
    fun fetchCloudAccount(): JSONObject = JSONObject(http("/api/cloud/account", timeout = 8000))

    // ------------------------------------------------------------ 摄像头抓拍

    /**
     * 触发机器人摄像头拍一张。
     *
     * 视频流本身走厂商云 P2P（阿里视频 + 腾讯 TRTC），本地没有中转能力；
     * 但 10001.5 = TAKE_PHOTO 是普通的可写属性，机器人拍完会把图传到上传
     * 目录（就是我们接管的 OSS 上传口），所以「抓拍」本地是能做到的。
     */
    fun takePhoto() {
        command(JSONObject().put("set", "TAKE_PHOTO").put("value", 1))
    }

    /** 上传目录里的图片清单（只返回照片，排除地图分片和日志）。 */
    fun fetchPhotoNames(sinceSec: Long = 0L): List<Pair<String, Long>> {
        val o = JSONObject(http("/api/uploads", timeout = 10000))
        val files = o.optJSONArray("files") ?: return emptyList()
        val out = ArrayList<Pair<String, Long>>()
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val n = f.optString("name")
            val t = f.optLong("mtime")
            if (t < sinceSec) continue
            val low = n.lowercase()
            if (!(low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png"))) continue
            if (n.endsWith("/8") || n.endsWith("/9")) continue
            if (low.contains("map") || low.contains("log")) continue
            out.add(n to t)
        }
        return out.sortedByDescending { it.second }
    }

    /** 取照片字节（走 /api/files，路径限制在服务器 uploads 内）。 */
    fun fetchPhotoBytes(name: String): ByteArray {
        val conn = URL(join("/api/files/" + name)).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        val data = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        return data
    }

    /** 机器人实时位置与轨迹（像素坐标），地图页叠加用 */
    fun robotLive(): Pair<JSONObject?, JSONArray?> {
        val r = lastRooms ?: return null to null
        return r.optJSONObject("robot") to r.optJSONArray("path")
    }

    companion object {
        const val SLUG = "mova"

        // 目录已抽到 Cat.kt（本地服务器与云端共用同一份）

        /** 基站任务按钮 → 服务器 ACTIONS 名。目录外按钮按 object_id 大写直发。 */
        private val BUTTON_ACTIONS = mapOf(
            "start_auto_empty" to "START_AUTO_EMPTY",
            "wash_mop_pad" to "START_WASHING",
            "self_clean" to "START_WASHING",
            "play_sound" to "PLAY_SOUND"
        )

        private val SUCTION_MAP = mapOf(
            "quiet" to "silent", "standard" to "standard",
            "strong" to "strong", "turbo" to "turbo"
        )
        private val SUCTION_REV = mapOf(
            "silent" to "QUIET", "standard" to "STANDARD",
            "strong" to "STRONG", "turbo" to "TURBO"
        )
        private val WATER_MAP = mapOf(
            "low" to "Slightly dry", "medium" to "Moist", "high" to "Wet"
        )
        private val WATER_REV = mapOf(
            "Slightly dry" to "LOW", "Moist" to "MEDIUM", "Wet" to "HIGH",
            "low" to "LOW", "medium" to "MEDIUM", "high" to "HIGH"
        )
        private val MODE_MAP = mapOf(
            "sweeping" to "Sweeping", "mopping" to "Mopping",
            "sweeping_and_mopping" to "Sweeping and mopping",
            "mopping_after_sweeping" to "Mopping after sweeping"
        )
        private val MODE_REV = mapOf(
            "Sweeping" to "SWEEPING", "Mopping" to "MOPPING",
            "Sweeping and mopping" to "SWEEPING_AND_MOPPING",
            "Mopping after sweeping" to "MOPPING_AFTER_SWEEPING"
        )
        private val RESET_ACTION = mapOf(
            "main_brush" to "RESET_MAIN_BRUSH",
            "side_brush" to "RESET_SIDE_BRUSH",
            "filter" to "RESET_FILTER",
            "sensor" to "RESET_SENSOR",
            "mop_pad" to "RESET_MOP_PAD",
            "silver_ion" to "RESET_SILVER_ION",
            "deodorizer" to "RESET_DEODORIZER",
            "tank_filter" to "RESET_TANK_FILTER",
            "squeegee" to "RESET_SQUEEGEE"
        )
        private val STATE_NAME = mapOf(
            1 to "sweeping", 2 to "idle", 3 to "paused", 4 to "error",
            5 to "returning", 6 to "charging", 7 to "mopping",
            8 to "drying", 9 to "washing", 10 to "returning_to_wash",
            12 to "sweeping", 13 to "charging_completed", 22 to "emptying",
            25 to "second_cleaning", 27 to "spot_cleaning"
        )
    }
}
