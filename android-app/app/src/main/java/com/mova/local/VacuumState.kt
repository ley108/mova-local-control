package com.mova.local

import org.json.JSONArray
import org.json.JSONObject

/** 一个房间（segment）。icon 是集成的 mdi 名，用来挑 emoji。 */
data class Room(val id: Int, val name: String, val icon: String = "")

/**
 * 房间名解析。地图帧的 seg_inf 里只有 type/index/nei_id，name 恒为空，
 * 所以按「调用方给的候选名 → 本机实测映射 → 房间 n」的顺序兜底。
 * 映射按 12-03 实机进入官方 App 截图校正（1主卧/2次卧/3客厅/4厨房/5阳台/6卫浴间）。
 * 之前用的 ha/rooms.json（1阳台/5次卧/6主卧/7卫浴）与官方地图编号对不上，
 * 地图上「主卧」显示成阳台。用户改过名的通道（服务器 /api/rooms、缓存）优先命中。
 */
object RoomNames {
    private const val PREFIX = "房间 "
    private val BUILTIN = mapOf(
        1 to "主卧", 2 to "次卧", 3 to "客厅", 4 to "厨房", 5 to "阳台", 6 to "卫浴间", 7 to "卫浴间"
    )

    fun resolve(id: Int, vararg candidates: String?): String {
        for (c in candidates) {
            if (c.isNullOrBlank() || c.startsWith(PREFIX)) continue
            return c
        }
        return BUILTIN[id] ?: "$PREFIX$id"
    }
}

/**
 * 一项耗材。
 * [key] 是 HA 重置服务 vacuum_reset_consumable 认的标识，
 * [hours] 是集成给出的剩余可用小时数，用来显示"还能用多久"。
 */
data class Consumable(
    val key: String,
    val name: String,
    val percent: Int,
    val hours: Int
)

/**
 * 解析 HA /api/states/vacuum.xxx 的返回。
 *
 * 属性名以 dreame_vacuum 集成**实测输出**为准（本机固件 1241 的 P10 Pro Ultra，188 个属性）：
 *   电量 battery、耗材 main_brush_left/side_brush_left/filter_left/sensor_dirty_left、
 *   拖布湿度 mop_pad_humidity（字符串）、进度 cleaning_progress、当前房间 current_segment。
 * 同时保留旧命名兜底，避免换集成版本就崩。
 */
class VacuumState(raw: JSONObject) {

    val haState: String = raw.optString("state", "unknown")
    private val a: JSONObject = raw.optJSONObject("attributes") ?: JSONObject()

    private fun num(vararg keys: String): Int {
        for (k in keys) if (a.has(k) && !a.isNull(k)) return a.optInt(k, -1)
        return -1
    }

    private fun str(vararg keys: String): String {
        for (k in keys) {
            if (a.has(k) && !a.isNull(k)) {
                val v = a.optString(k, "")
                if (v.isNotBlank()) return v
            }
        }
        return ""
    }

    private fun bool(key: String): Boolean = a.optBoolean(key, false)

    val status: String = str("status")
    val vacuumState: String = str("vacuum_state")
    val battery: Int = num("battery", "battery_level")
    val fault: String = str("error")
    val hasError: Boolean = a.optBoolean("has_error", false)
    val area: Int = num("cleaned_area")
    val minutes: Int = num("cleaning_time")
    val fanSpeed: String = str("fan_speed")
    val humidity: String = str("mop_pad_humidity")
    val cleaningMode: String = str("cleaning_mode")
    val firmware: String = str("firmware_version")
    val progress: Int = num("cleaning_progress")
    val currentSegment: Int = num("current_segment")

    val mainBrush: Int = num("main_brush_left", "main_brush_life_level")
    val sideBrush: Int = num("side_brush_left", "side_brush_life_level")
    val filter: Int = num("filter_left", "filter_life_level")
    val sensorDirty: Int = num("sensor_dirty_left", "sensor_dirty_life_level")
    val mopPad: Int = num("mop_pad_left")
    val silverIon: Int = num("silver_ion_left")
    val deodorizer: Int = num("deodorizer_left")

    /** 剩余小时数。集成对每项都提供了 *_time_left，比百分比更能说明"还能用多久"。 */
    val mainBrushHours: Int = num("main_brush_time_left")
    val sideBrushHours: Int = num("side_brush_time_left")
    val filterHours: Int = num("filter_time_left")
    val sensorHours: Int = num("sensor_dirty_time_left")
    val mopPadHours: Int = num("mop_pad_time_left")
    val silverIonHours: Int = num("silver_ion_time_left")
    val deodorizerHours: Int = num("deodorizer_time_left")

    /** 耗材照片里那张地图的名字，直连模式缓存房间时用来做标识 */
    val mapName: String
        get() {
            val obj = a.optJSONObject("rooms") ?: return ""
            val it = obj.keys()
            return if (it.hasNext()) it.next() else ""
        }

    val totalArea: Int = num("total_cleaned_area")
    val totalMinutes: Int = num("total_cleaning_time")
    val cleanCount: Int = num("cleaning_count")

    // 常用开关（对应 switch.* 实体）
    val dnd: Boolean = dndEnabled()
    val childLock: Boolean = bool("child_lock")
    val autoDrying: Boolean = bool("auto_drying")
    val resumeCleaning: Boolean = bool("resume_cleaning")
    val mopPadInstalled: Boolean = bool("mop_pad")
    val lowWater: Boolean = bool("low_water")

    // 水箱 / 尘袋状态
    val cleanTank: String = str("clean_water_tank_status")
    val dirtyTank: String = str("dirty_water_tank_status")
    val dustBag: String = str("dust_bag_status")
    val detergent: String = str("detergent_status")

    private fun dndEnabled(): Boolean {
        val arr = a.optJSONArray("dnd") ?: return false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optBoolean("enabled", false)) return true
        }
        return false
    }

    /** 是否正在干活（含暂停、返航） */
    val busy: Boolean
        get() = haState == "cleaning" || haState == "paused" || haState == "returning"

    val cleaning: Boolean get() = haState == "cleaning"

    /** 当前地图里的房间列表；拿不到返回空表 */
    fun rooms(): List<Room> {
        val out = ArrayList<Room>()
        val obj = a.optJSONObject("rooms") ?: return out
        val keys = obj.keys()
        while (keys.hasNext()) {
            val mapName = keys.next()
            val arr = obj.optJSONArray(mapName) ?: continue
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val id = r.optInt("id", -1)
                if (id < 0) continue
                out.add(Room(id, RoomNames.resolve(id, r.optString("name", "")), r.optString("icon", "")))
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    /** 房间清扫顺序（全屋时机器人的实际走法） */
    fun cleaningSequence(): List<Int> {
        val arr: JSONArray = a.optJSONArray("cleaning_sequence") ?: return emptyList()
        val out = ArrayList<Int>()
        for (i in 0 until arr.length()) out.add(arr.optInt(i, -1))
        return out
    }

    fun roomName(id: Int): String {
        // -1 表示属性里没有 current_segment，不能兜底成"房间 -1"
        if (id < 0) return ""
        val hit = rooms().firstOrNull { it.id == id }?.name
        if (!hit.isNullOrBlank() && !hit.startsWith("房间 ")) return hit
        return RoomNames.resolve(id)
    }

    /** 耗材清单。key 是 HA 重置服务认的标识，hours 是剩余可用小时数。 */
    fun consumables(): List<Consumable> = listOf(
        Consumable("main_brush", "主刷", mainBrush, mainBrushHours),
        Consumable("side_brush", "边刷", sideBrush, sideBrushHours),
        Consumable("filter", "滤网", filter, filterHours),
        Consumable("sensor", "传感器", sensorDirty, sensorHours),
        Consumable("mop_pad", "拖布", mopPad, mopPadHours),
        Consumable("silver_ion", "银离子", silverIon, silverIonHours),
        Consumable("deodorizer", "除味剂", deodorizer, deodorizerHours)
    ).filter { it.percent >= 0 }

    /** 云端有时直接给错误码数字（如 68），翻成中文再说 */
    private fun faultLabel(raw: String): String {
        val code = raw.trim().toIntOrNull() ?: return raw
        return RobotProfile.FAULT_TEXT[code] ?: "故障码 $code"
    }

    /** 主状态文案，尽量说人话 */
    val stateText: String
        get() {
            // 只有真进了故障状态才顶这行；否则设备在基站待机时会一直挂着上次的残留码
            if (hasError && haState == "error" && !fault.equals("No error", true) && fault.isNotBlank()) {
                return "故障：${faultLabel(fault)}"
            }
            return when (haState) {
                "cleaning" -> when (vacuumState) {
                    "washing" -> "正在清洗拖布"
                    "returning_to_wash" -> "回基站洗拖布"
                    "emptying" -> "正在集尘"
                    else -> {
                        val room = roomName(currentSegment)
                        if (room.isBlank()) "清扫中" else "正在清扫 · $room"
                    }
                }
                "paused" -> "已暂停"
                "returning" -> "返回基站中"
                "docked" -> when {
                    vacuumState == "washing" -> "基站清洗中"
                    vacuumState == "drying" -> "基站烘干中"
                    vacuumState == "charging_completed" -> "充电完成，随时可扫"
                    status == "charging" -> "充电中"
                    else -> "在基站待命"
                }
                "idle" -> "空闲"
                "error" -> "故障：${faultLabel(fault)}"
                "unavailable" -> "设备离线（云端未连上）"
                "unknown" -> "状态未知"
                else -> haState
            }
        }

    /** 一句话副标题：有任务就报进度，闲着就报环境状态 */
    val subtitle: String
        get() {
            if (cleaning || haState == "paused") {
                val room = roomName(currentSegment)
                val where = if (room.isBlank()) "" else "${room} · "
                return "${where}${area} m² / ${minutes} 分钟" + if (progress in 1..99) " · 进度 $progress%" else ""
            }
            return when {
                hasError -> "需要处理：$fault"
                lowWater -> "清水箱水量不足"
                !tankInstalled(cleanTank) && cleanTank.isNotBlank() -> "清水箱未安装"
                !tankInstalled(dirtyTank) && dirtyTank.isNotBlank() -> "污水箱未安装"
                !tankInstalled(dustBag) && dustBag.isNotBlank() -> "尘袋未安装"
                else -> if (cleanCount > 0) {
                    "已清洁 $cleanCount 次 · 累计 $totalArea m²"
                } else "机器人在基站待命"
            }
        }

    val fanText: String get() = FAN_TEXT[fanSpeed] ?: fanSpeed.ifBlank { "-" }

    val humidityText: String get() = HUMIDITY_TEXT[humidity] ?: humidity.ifBlank { "-" }

    fun warnings(): List<String> {
        val out = ArrayList<String>()
        if (sideBrush in 0..20) out.add("边刷只剩 $sideBrush%，建议更换")
        if (mainBrush in 0..20) out.add("主刷只剩 $mainBrush%，建议更换")
        if (filter in 0..20) out.add("滤网只剩 $filter%，建议更换")
        if (sensorDirty in 0..20) out.add("传感器清洁度 $sensorDirty%，建议擦拭")
        if (mopPad in 0..20 && mopPad >= 0) out.add("拖布只剩 $mopPad%，建议更换")
        return out
    }

    companion object {
        val FAN_TEXT = mapOf(
            "silent" to "静音",
            "standard" to "标准",
            "strong" to "强力",
            "turbo" to "超强"
        )
        val FAN_OPTIONS = listOf("silent", "standard", "strong", "turbo")

        val HUMIDITY_TEXT = mapOf(
            "Slightly dry" to "偏干",
            "Moist" to "适中",
            "Wet" to "偏湿"
        )

        /**
         * 水箱/尘袋安装状态：HA 给 installed/not_installed，云端 27.x 给数字（0=已安装）。
         * 两种口径统一成「是否装好」，供面板绿点与副标题共用。
         */
        fun tankInstalled(v: String): Boolean = when {
            v.isBlank() -> false
            v.equals("installed", true) || v.equals("available", true) -> true
            v.equals("not_installed", true) || v.equals("missing", true) -> false
            else -> v.toDoubleOrNull() == 0.0
        }
    }
}
