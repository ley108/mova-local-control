package com.mova.local

import org.json.JSONArray
import org.json.JSONObject

/**
 * 云端直连通道：不经过 Home Assistant，直接用 MOVA 账号和厂商云对话。
 *
 * 存在的理由很直接——HA 是单点。HA 升级、容器挂了、树莓派断电，
 * 原来的 App 就彻底失明。而厂商云的两个通道里，HTTP RPC 那条是可以被第三方复用的
 * （MQTT 那条被 TLS 客户端证书锁死，见 README 第十二节）。
 *
 * 它能做什么：状态、电量、面积、时长、耗材、开始/暂停/回充/寻找、耗材重置。
 * 它做不到什么：户型图、房间列表、选区清扫、基站细项开关——这些要么走 MQTT 推送，
 * 要么是集成自己维护的状态，云端 HTTP 通道没有对应接口。做不到就明说，不假装。
 */
class CloudLink(
    private val cloud: MovaCloud,
    private val cachedRooms: List<Room>
) : RobotLink {

    override val label: String = "MOVA 云端直连"
    override val isLocal: Boolean = true

    /** 最近一次属性快照，归档和内置服务都用它 */
    @Volatile
    var lastProps: Map<String, Any?> = emptyMap()
        private set

    @Volatile
    var lastRaw: String = ""
        private set

    private var infoAt: Long = 0L

    /**
     * 指令网关的域名前缀来自设备信息（bindDomain 的第一段），没拿到之前不能下发任何指令。
     * 顺便每 10 分钟刷一次，保持 online / 固件号是最新的。
     */
    private fun ensureReady() {
        if (cloud.hostTag.isNotBlank() && System.currentTimeMillis() - infoAt < 10 * 60 * 1000L) return
        cloud.deviceInfo()
        infoAt = System.currentTimeMillis()
    }

    // ---------------------------------------------------------------- 状态

    override fun fetchState(): VacuumState {
        ensureReady()
        val props = try {
            cloud.getProps(MovaCloud.POLL_KEYS)
        } catch (e: Exception) {
            // 机器人离线时云端会拒掉指令，这时不该当成「App 连不上云」
            val msg = e.message ?: ""
            if (msg.contains("80001") || msg.contains("离线") || msg.contains("offline")) {
                return VacuumState(
                    JSONObject().put("state", "unavailable").put("attributes", JSONObject())
                )
            }
            throw e
        }
        lastProps = props
        val payload = buildPayload(props)
        lastRaw = payload.toString()
        return VacuumState(payload)
    }

    private fun int(props: Map<String, Any?>, key: String): Int {
        val v = props[key] ?: return -1
        return when (v) {
            is Int -> v
            is Long -> v.toInt()
            is Double -> v.toInt()
            is String -> v.toIntOrNull() ?: -1
            is Boolean -> if (v) 1 else 0
            else -> -1
        }
    }

    private fun str(props: Map<String, Any?>, key: String): String =
        when (val v = props[key]) {
            null -> ""
            is String -> v
            else -> v.toString()
        }

    /**
     * 把云端属性翻译成 HA 的属性结构。这样 [VacuumState] 只有一套解析逻辑，
     * 界面也完全不需要知道当前走哪条通道——这是这套 App 能同时支持三种后端的关键。
     */
    private fun buildPayload(p: Map<String, Any?>): JSONObject {
        val state = int(p, MovaCloud.STATE)
        val status = int(p, MovaCloud.STATUS)
        val charging = int(p, MovaCloud.CHARGING_STATUS)
        val errorCode = int(p, MovaCloud.ERROR)
        val faults = str(p, MovaCloud.FAULTS)

        val attrs = JSONObject()
        attrs.put("battery", int(p, MovaCloud.BATTERY))
        attrs.put("cleaned_area", int(p, MovaCloud.CLEAN_AREA))
        // 云端是秒，HA 那边是分钟，统一成分钟
        val secs = int(p, MovaCloud.CLEAN_TIME)
        if (secs >= 0) attrs.put("cleaning_time", secs / 60)
        attrs.put("cleaning_progress", int(p, MovaCloud.PROGRESS))
        attrs.put("fan_speed", FAN_KEYS.getOrElse(int(p, MovaCloud.SUCTION)) { "" })
        attrs.put("status", STATUS_KEYS[status] ?: "")
        attrs.put("vacuum_state", VACUUM_STATE[state] ?: "")

        // 2.2 在非故障状态下经常留着上一次任务的码（比如 68 = 请取下拖布），
        // 设备回到基站充电也不会自动清零。只有 status 4/12 才是真在报故障，
        // 否则界面会一直顶着一行并不存在的错误。
        val hasError = (status == 4 || status == 12) && errorCode > 0 && errorCode != 101
        attrs.put("has_error", hasError)
        if (hasError) attrs.put("error", faults.ifBlank { "错误码 $errorCode" })

        attrs.put("main_brush_left", int(p, MovaCloud.MAIN_BRUSH))
        attrs.put("side_brush_left", int(p, MovaCloud.SIDE_BRUSH))
        attrs.put("filter_left", int(p, MovaCloud.FILTER))
        attrs.put("sensor_dirty_left", int(p, MovaCloud.SENSOR))
        attrs.put("mop_pad_left", int(p, MovaCloud.MOP_PAD))
        attrs.put("main_brush_time_left", int(p, MovaCloud.MAIN_BRUSH_H))
        attrs.put("side_brush_time_left", int(p, MovaCloud.SIDE_BRUSH_H))
        attrs.put("filter_time_left", int(p, MovaCloud.FILTER_H))
        attrs.put("sensor_dirty_time_left", int(p, MovaCloud.SENSOR_H))
        attrs.put("mop_pad_time_left", int(p, MovaCloud.MOP_PAD_H))

        attrs.put("cleaning_count", int(p, MovaCloud.CLEAN_COUNT))
        attrs.put("total_cleaned_area", int(p, MovaCloud.TOTAL_AREA))
        attrs.put("firmware_version", cloud.firmware)

        // 基站面板的四个状态点：云端 27.x 返回数字（0=已安装），转成统一口径
        attrs.put("clean_water_tank_status", str(p, MovaCloud.CLEAN_TANK))
        attrs.put("dirty_water_tank_status", str(p, MovaCloud.DIRTY_TANK))
        attrs.put("dust_bag_status", str(p, MovaCloud.DUST_BAG))
        attrs.put("detergent_status", str(p, MovaCloud.DETERGENT_STATUS))

        if (cachedRooms.isNotEmpty()) {
            val arr = JSONArray()
            cachedRooms.forEach { r ->
                arr.put(JSONObject().put("id", r.id).put("name", r.name).put("icon", r.icon))
            }
            attrs.put("rooms", JSONObject().put("云端缓存", arr))
        }

        return JSONObject()
            .put("state", haStateOf(state, status, charging))
            .put("attributes", attrs)
    }

    /**
     * 云端有两套状态量：STATE(2.1) 是细粒度状态机，STATUS(4.1) 是粗粒度阶段。
     * HA 的 vacuum 实体只认 cleaning/paused/docked/idle/returning/error 这几个，
     * 所以这里把两套合起来归一到那六个词上。
     */
    private fun haStateOf(state: Int, status: Int, charging: Int): String = when {
        state == 4 || status == 12 -> "error"
        state == 3 || status == 1 -> "paused"
        state == 1 || state == 7 || state == 12 || state == 25 || state == 27 -> "cleaning"
        status == 2 || status == 4 || status == 5 || status == 18 ||
                status == 19 || status == 20 || status == 21 || status == 25 -> "cleaning"
        state == 5 || state == 10 || state == 17 || state == 18 || status == 3 -> "returning"
        state == 6 || state == 8 || state == 9 || state == 13 || state == 21 ||
                state == 22 || state == 24 -> "docked"
        status == 0 || status == 6 || status == 14 || status == 17 -> "docked"
        charging == 1 -> "docked"
        else -> "idle"
    }

    // ---------------------------------------------------------------- 动作

    override fun call(domain: String, service: String, body: JSONObject): String {
        ensureReady()
        when {
            domain == "vacuum" && service == "start" -> cloud.action(2, 1)
            domain == "vacuum" && service == "pause" -> cloud.action(2, 2)
            domain == "vacuum" && service == "stop" -> cloud.action(4, 2)
            domain == "vacuum" && service == "return_to_base" -> cloud.action(3, 1)
            domain == "vacuum" && service == "locate" -> cloud.action(7, 1)

            domain == "vacuum" && service == "set_fan_speed" -> {
                val idx = FAN_KEYS.indexOf(body.optString("fan_speed")).let { if (it < 0) 1 else it }
                cloud.setProp(4, 4, idx)
            }

            domain == "dreame_vacuum" && service == "vacuum_reset_consumable" -> {
                val key = body.optJSONObject("consumable")
                val name = key?.optString("key") ?: body.optString("consumable")
                val map = MovaCloud.CONSUMABLE_ACTION[name]
                    ?: throw MovaCloud.CloudException("不认识耗材：$name")
                cloud.action(map.first, map.second)
            }

            domain == "dreame_vacuum" && service == "vacuum_clean_segment" ->
                throw MovaCloud.CloudException(
                    "云直连不支持选区清扫（房间分组存在集成里）。\n用「开始清洁」跑全屋，或切到 HA 模式选房间。"
                )

            // 设置项直通：和本地服务器用同一份 Cat 目录，落到 set_properties
            domain == "switch" && (service == "turn_on" || service == "turn_off") -> {
                val spec = specOf(body) ?: throw MovaCloud.CloudException("云端不支持该开关")
                if (!setProp(spec.prop, if (service == "turn_on") 1 else 0)) {
                    throw MovaCloud.CloudException("这个属性没有 siid/piid 映射")
                }
            }

            domain == "select" && service == "select_option" -> {
                val spec = specOf(body) ?: throw MovaCloud.CloudException("云端不支持该选项")
                val v = body.optString("option").toIntOrNull()
                    ?: throw MovaCloud.CloudException("选项值不是数字：${body.optString("option")}")
                if (!setProp(spec.prop, v)) {
                    throw MovaCloud.CloudException("这个属性没有 siid/piid 映射")
                }
            }

            domain == "number" && service == "set_value" -> {
                val spec = specOf(body) ?: throw MovaCloud.CloudException("云端不支持该数值项")
                if (!setProp(spec.prop, body.optInt("value"))) {
                    throw MovaCloud.CloudException("这个属性没有 siid/piid 映射")
                }
            }

            else -> throw MovaCloud.CloudException("云直连模式不支持 $domain.$service")
        }
        return "ok"
    }

    /** entity_id "switch.mova_child_lock" → 目录项 */
    private fun specOf(body: JSONObject): Cat.Spec? {
        val tail = body.optString("entity_id", "")
            .substringAfter('.', "")
            .removePrefix("mova_")
        return Cat.ITEMS[tail]
    }

    /**
     * 官方地图原图。
     *
     * v5.x 之前这里直接返回 null（当时以为云端没有地图）。实际云端把地图放在
     * 自家 OSS，`iotfile/getDownloadUrl` 能给签名 URL，拿到的是官方 App 首页
     * 那张原图（含家具轮廓、房间编号、纹理）。下载一次缓存 10 分钟，
     * 云端暂时失败就退回上一次成功的，不至于让地图变白。
     */
    @Volatile
    private var mapCache: ByteArray? = null
    private var mapAt: Long = 0L

    override fun fetchMap(): ByteArray? {
        val now = System.currentTimeMillis()
        if (mapCache != null && now - mapAt < 10 * 60 * 1000L) return mapCache
        // 云端给的是原始帧，不是 PNG：一次下载同时拿到「图」和「房间数据」
        val fresh = try {
            cloud.mapRaw()?.let { raw ->
                parseFrame(raw)?.let {
                    frameCache = it
                    frameAt = now
                }
                MapRender.renderPng(raw)
            }
        } catch (_: Exception) {
            null
        }
        if (fresh != null) {
            mapCache = fresh
            mapAt = now
            return fresh
        }
        return mapCache
    }

    /** 地图是否有官方原图（没有时界面要说明"云模式暂无地图"） */
    fun hasMap(): Boolean = mapCache != null

    /**
     * 云模式的功能清单。
     *
     * 官方 App 登在云上照样有地毯/地面/仿生贴边/基站/语音助手这些设置项，
     * 因为它读的是设备属性，不是某个本地集成。这里用和本地服务器同一份
     * [Cat] 目录去云端批量读值，生成同样的实体 —— 菜单两边就一致了。
     */
    fun discover(): EntityIndex {
        ensureReady()
        val values = HashMap<String, Any?>()
        try {
            val raw = cloud.getProps(Cat.PROPS.values.toList())
            for ((name, key) in Cat.PROPS) {
                if (raw.containsKey(key)) values[name] = raw[key]
            }
        } catch (_: Exception) {
            // 云端读不到就退化成空索引，设置页会按「这台机器没有这些能力」处理
        }
        // 顺手刷新机器人位姿（这里是 io 线程），房间叠加层读缓存就行
        robotCache = try {
            cloud.robotPose()
        } catch (_: Exception) {
            null
        }
        return EntityIndex(Cat.buildEntities(ServerLink.SLUG, values))
    }

    // ------------------------------------------------------------ 地图叠加

    private class Frame(
        val w: Int,
        val h: Int,
        val raw: ByteArray,
        val ox: Int,
        val oy: Int,
        val grid: Int,
        val info: JSONObject?
    )

    @Volatile
    private var frameCache: Frame? = null
    private var frameAt = 0L

    /** 机器人位姿缓存：由 io 线程（discover）更新，界面线程只读 */
    @Volatile
    private var robotCache: JSONObject? = null

    private fun i16(b: ByteArray, off: Int, signed: Boolean = false): Int {
        val v = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
        return if (signed && v >= 0x8000) v - 0x10000 else v
    }

    /** 解析一次原始帧，图和房间数据共用（避免每轮都去云端重复下载） */
    private fun parseFrame(raw: ByteArray): Frame? {
        if (raw.size < 27) return null
        val w = i16(raw, 19)
        val h = i16(raw, 21)
        if (w <= 0 || h <= 0 || raw.size < 27 + w * h) return null
        val info = try {
            JSONObject(String(raw, 27 + w * h, raw.size - 27 - w * h, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
        val grid = i16(raw, 17).let { if (it <= 0) 50 else it }
        return Frame(w, h, raw, i16(raw, 23, signed = true), i16(raw, 25, signed = true), grid, info)
    }

    /** 只用缓存：房间叠加层在界面线程跑，绝不能在这里发网络请求 */
    private fun frame(): Frame? {
        val f = frameCache ?: return null
        return if (System.currentTimeMillis() - frameAt < 15 * 60_000L) f else null
    }

    /**
     * 房间 + 机器人位置，结构和 `/api/rooms` 一模一样。
     *
     * 这样首页的房间色块、编号气泡、房间名、机器人点在云模式下也有了——
     * 之前云模式只有一张 PNG，看着比官方空一大截。
     */
    override fun roomsData(): JSONObject? {
        val f = frame() ?: return null
        val img = 27
        val boxes = HashMap<Int, IntArray>()
        for (gy in 0 until f.h) {
            val base = img + gy * f.w
            for (gx in 0 until f.w) {
                val v = f.raw[base + gx].toInt() and 0xFF
                if (v in 1..63) {
                    val b = boxes[v]
                    if (b == null) {
                        boxes[v] = intArrayOf(gx, gy, gx, gy)
                    } else {
                        if (gx < b[0]) b[0] = gx
                        if (gy < b[1]) b[1] = gy
                        if (gx > b[2]) b[2] = gx
                        if (gy > b[3]) b[3] = gy
                    }
                }
            }
        }
        val segInf = f.info?.optJSONObject("seg_inf")
        val rooms = JSONArray()
        for ((rid, b) in boxes.entries.sortedBy { it.key }) {
            // 帧自下而上存，显示坐标要翻 y（与服务端 render/rooms 口径一致）
            val dx1 = b[0]
            val dx2 = b[2]
            val dy1 = f.h - 1 - b[3]
            val dy2 = f.h - 1 - b[1]
            // 官方 App 的气泡编号和设备帧里的 segment id 不是一套：
            // 帧 1=阳台/3=客厅/4=厨房/5=次卧/6=主卧/7=卫浴，
            // 官方显示 1=主卧/2=次卧/3=客厅/4=厨房/5=阳台/6=卫浴。
            // 用官方编号查中文名并渲染气泡，才和官方地图一致。
            val displayId = SEG_TO_OFFICIAL[rid] ?: rid
            val name = RoomNames.resolve(displayId, segInf?.optJSONObject(rid.toString())?.optString("name").orEmpty())
            rooms.put(
                JSONObject().put("id", displayId).put("name", name)
                    .put("center", JSONArray().put((dx1 + dx2) / 2.0).put((dy1 + dy2) / 2.0))
                    .put("bbox", JSONArray().put(dx1).put(dy1).put(dx2).put(dy2))
            )
        }
        val out = JSONObject().put("ok", true)
            .put("width", f.w).put("height", f.h)
            .put("origin", JSONArray().put(f.ox).put(f.oy))
            .put("grid", f.grid)
            .put("rooms", rooms)
        robotCache?.let { p ->
            val x = p.optInt("x")
            val y = p.optInt("y")
            out.put(
                "robot",
                JSONObject().put("x", x).put("y", y).put("a", p.optInt("a"))
                    .put("px", (x - f.ox).toDouble() / f.grid)
                    .put("py", f.h - 1 - (y - f.oy).toDouble() / f.grid)
            )
        }
        return out
    }

    /** 云端发指令：设置项改值走 set_properties（云模式没有 /api/command） */
    fun setProp(name: String, value: Int): Boolean {
        val key = Cat.PROPS[name] ?: return false
        val siid = key.substringBefore('.').toIntOrNull() ?: return false
        val piid = key.substringAfter('.').toIntOrNull() ?: return false
        cloud.setProp(siid, piid, value)
        return true
    }

    /** 归档用：一次把能读的全读出来 */
    fun snapshot(): JSONObject {
        val props = cloud.getProps(SNAPSHOT_KEYS)
        val o = JSONObject()
        props.forEach { (k, v) -> o.put(k, v ?: JSONObject.NULL) }
        return o
    }

    companion object {
        val FAN_KEYS = listOf("silent", "standard", "strong", "turbo")

        /** 地图帧 segment id → 官方 App 显示的房间编号（实机对照 12-03） */
        private val SEG_TO_OFFICIAL = mapOf(
            1 to 5, 3 to 3, 4 to 4, 5 to 2, 6 to 1, 7 to 6
        )

        private val STATUS_KEYS = mapOf(
            0 to "idle", 1 to "paused", 2 to "cleaning", 3 to "back_home",
            6 to "charging", 7 to "ota", 12 to "error", 14 to "sleeping", 17 to "standby"
        )

        private val VACUUM_STATE = mapOf(
            1 to "sweeping", 7 to "mopping", 8 to "drying", 9 to "washing",
            10 to "returning_to_wash", 13 to "charging_completed", 22 to "emptying",
            21 to "washing", 25 to "second_cleaning", 27 to "spot_cleaning"
        )

        private val SNAPSHOT_KEYS = MovaCloud.POLL_KEYS + listOf(
            MovaCloud.SN, MovaCloud.FILTER_H, MovaCloud.SILVER_ION, MovaCloud.SILVER_ION_H,
            MovaCloud.DEODORIZER, MovaCloud.DEODORIZER_H
        )
    }
}
