package com.mova.local

import org.json.JSONObject

/**
 * 一个 HA 实体的最简投影。
 * [name] 优先用中文映射表，其次用 HA 的 friendly_name，最后退化成去掉下划线的英文。
 */
data class Ent(
    val id: String,
    val state: String,
    val name: String,
    val attrs: JSONObject = JSONObject()
) {
    val domain: String get() = id.substringBefore('.')
    val obj: String get() = id.substringAfter('.')

    val on: Boolean get() = state == "on"
    /** 只有 HA 明确报 unavailable 才算不可用；button 实体常态就是 unknown，不能被当成坏了。 */
    val unavailable: Boolean get() = state == "unavailable"
    val unknown: Boolean get() = state == "unknown"
}

/**
 * 实体索引 —— App 的「能有什么功能」不再由代码写死，而是由设备实际暴露的实体决定。
 *
 * 为什么这么做：dreame_vacuum 集成对不同机型、不同固件暴露的实体集合是不一样的
 * （地毯增压、UV 杀菌、毛发压缩这些 AI 机型才有）。写死一份清单，换台机器就会缺项；
 * 而官方 App 是根据机型下发的。这里改成「扫到什么就显示什么」，
 * 效果等价，且新增固件特性不用改 App。
 */
class EntityIndex(val all: List<Ent>) {

    private val byId = HashMap<String, Ent>().apply { all.forEach { put(it.id, it) } }

    fun get(id: String): Ent? = byId[id]

    fun stateOf(id: String, fallback: String = ""): String = byId[id]?.state ?: fallback

    fun isOn(id: String): Boolean = byId[id]?.on == true

    /**
     * 只要属于这台设备的实体。object_id 形如 `p10s_pro_ultra_child_lock`，
     * 用 slug 前缀匹配，避免把同房间其他设备的实体也收进来。
     */
    fun ofDevice(slug: String): List<Ent> =
        if (slug.isBlank()) emptyList()
        else all.filter { it.obj.startsWith(slug + "_") || it.obj == slug }.sortedBy { it.id }

    /** 按关键字挑实体（用于设置页分组），keys 任意命中即可 */
    fun matching(slug: String, keys: List<String>): List<Ent> {
        val dev = ofDevice(slug)
        val hit = if (keys.isEmpty()) dev
        else dev.filter { e ->
            val tail = e.obj.removePrefix(slug).trimStart('_')
            keys.any { k -> tail.contains(k) }
        }
        // 按中文映射表的排列顺序输出，读起来才像人排的，而不是按字母排
        return hit.sortedWith(compareBy({ orderRank(slug, it.obj) }, { it.id }))
    }

    private fun orderRank(slug: String, objId: String): Int {
        val tail = if (slug.isNotBlank() && objId.startsWith(slug)) objId.removePrefix(slug).trimStart('_') else objId
        CN[tail]?.let { return CN.keys.indexOf(tail) }
        val hit = CN.keys
            .filter { tail.endsWith("_$it") || tail.startsWith("${it}_") }
            .maxByOrNull { it.length }
        return if (hit != null) CN.keys.indexOf(hit) else 900
    }

    /**
     * 取实体的可选项集合：select 用 options 属性，number 用 min/max/step。
     * 地图旋转这类固定四值的没有 options 属性，单独兜底。
     */
    fun optionsOf(e: Ent): List<String> {
        val arr = e.attrs.optJSONArray("options")
        if (arr != null) {
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) out.add(arr.optString(i))
            return out
        }
        if (e.obj.endsWith("map_rotation")) return listOf("0", "90", "180", "270")
        return emptyList()
    }

    fun unitOf(e: Ent): String = e.attrs.optString("unit_of_measurement", "")

    fun minOf(e: Ent): Int = e.attrs.optInt("min", 0)

    fun maxOf(e: Ent): Int = e.attrs.optInt("max", 100)

    companion object {

        /**
         * 中英文对照。键是 object_id 去掉设备前缀后的部分，值是对外显示的中文。
         * 命中规则是「后缀包含」，所以 `_auto_drying` 与 `auto_drying` 都能命中。
         * 表里没有的，用 HA 的 friendly_name（中文环境下集成大多也是英文，会再退化成可读英文）。
         */
        private val CN = linkedMapOf(
            // —— 清洁行为 ——
            "cleaning_mode" to "清洁模式",
            "cleangenius_mode" to "托管清洁模式",
            "cleangenius" to "智能托管",
            "auto_recleaning" to "自动二次清洁",
            "resume_cleaning" to "断点续扫",
            "collision_avoidance" to "少碰撞模式",
            "floor_direction_cleaning" to "沿地板方向清洁",
            "large_particles_boost" to "大颗粒增压",
            "stain_avoidance" to "污渍识别",
            "obstacle_avoidance" to "AI 智能避障",
            "ai_pet_detection" to "宠物识别",
            "hair_compression" to "毛发压缩",
            "mop_extend" to "仿生贴边",
            "edge_cleaning" to "边角清洁",
            "corner_cleaning" to "角落清洁",
            "fan_speed" to "吸力档位",
            "mop_pad_humidity" to "拖布湿度",
            "water_volume" to "拖地水量",

            // —— 地毯 ——
            "carpet_recognition" to "地毯识别",
            "carpet_boost" to "地毯增压",
            "carpet_avoidance" to "避开地毯",
            "carpet_sensitivity" to "地毯灵敏度",
            "carpet_cleaning" to "地毯清洁设置",
            "carpet" to "地毯",

            // —— 基站 ——
            "self_clean" to "自动洗拖布",
            "self_cleaning" to "自动洗拖布",
            "hot_washing" to "热水洗拖布",
            "water_temperature" to "洗拖布水温",
            "mop_wash_level" to "洗拖布水量",
            "auto_drying" to "自动烘干",
            "drying_time" to "烘干时长",
            "intelligent_drying" to "智能烘干",
            "silent_drying" to "静音烘干",
            "auto_water_refilling" to "自动补水",
            "auto_empty" to "自动集尘",
            "auto_empty_mode" to "自动集尘模式",
            "detergent" to "自动添加清洁液",
            "uv_sterilization" to "紫外线杀菌",
            "base_station_cleaning" to "基站自清洁",
            "start_auto_empty" to "开始集尘",
            "manual_drying" to "手动烘干",
            "wash_mop_pad" to "清洗拖布",
            "empty_dust_bag" to "清空尘袋",

            // —— 通用 ——
            "child_lock" to "童锁",
            "dnd" to "勿扰模式",
            "volume" to "语音音量",
            "voice_volume" to "语音音量",
            "voice" to "语音助手",
            "language" to "语音语言",
            "led" to "指示灯",
            "indicator" to "指示灯",
            "smart_charging" to "智能充电",
            "map_rotation" to "地图旋转",
            "scheduling" to "定时清洁",
            "clean_count" to "清扫次数",

            // —— 耗材重置 ——
            "reset_main_brush" to "重置主刷计时",
            "reset_side_brush" to "重置边刷计时",
            "reset_filter" to "重置滤网计时",
            "reset_sensor" to "重置传感器计时",
            "reset_mop_pad" to "重置拖布计时",
            "reset_silver_ion" to "重置银离子计时",
            "reset_deodorizer" to "重置除味剂计时",

            // —— 状态量 ——
            "clean_water_tank_status" to "清水箱",
            "dirty_water_tank_status" to "污水箱",
            "dust_bag_status" to "尘袋",
            "detergent_status" to "清洁液",
            "battery" to "电量",
            "battery_level" to "电量",
            "cleaned_area" to "本次面积",
            "cleaning_time" to "本次时长",
            "cleaning_progress" to "清扫进度",
            "current_segment" to "当前房间",
            "current_room" to "当前房间",
            "status" to "运行状态",
            "state" to "运行状态",
            "task_status" to "任务状态",
            "station_status" to "基站状态",
            "error" to "故障",
            "error_message" to "故障信息",
            "fault" to "故障",
            "warning" to "提醒",
            "firmware_version" to "固件版本",
            "total_cleaned_area" to "累计面积",
            "total_cleaning_time" to "累计时长",
            "cleaning_count" to "清扫次数",
            "total_cleaning_count" to "累计清扫次数",
            "cleaning_history" to "清洁记录",
            "map" to "户型图",
            "main_brush" to "主刷",
            "side_brush" to "边刷",
            "filter" to "滤网",
            "sensor_dirty" to "传感器",
            "mop_pad" to "拖布",
            "silver_ion" to "银离子",
            "deodorizer" to "除味剂",

            // —— 耗材剩余（传感器） ——
            "main_brush_left" to "主刷剩余",
            "side_brush_left" to "边刷剩余",
            "filter_left" to "滤网剩余",
            "sensor_dirty_left" to "传感器剩余",
            "mop_pad_left" to "拖布剩余",
            "silver_ion_left" to "银离子剩余",
            "deodorizer_left" to "除味剂剩余",
            "main_brush_time_left" to "主刷可用时长",
            "side_brush_time_left" to "边刷可用时长",
            "filter_time_left" to "滤网可用时长",
            "sensor_dirty_time_left" to "传感器可用时长",
            "mop_pad_time_left" to "拖布可用时长",

            // —— 基站状态 ——
            "mop_wash_status" to "洗拖布状态",
            "drying_progress" to "烘干进度",
            "auto_empty_status" to "集尘状态",
            "wash_tank_status" to "清洗盘状态",
            "smart_mop_washing" to "智能洗拖布",
            "mop_wash_temperature" to "洗拖布水温",
            "water_tank" to "水箱",
            "dirty_water_tank" to "污水箱",
            "clean_water_tank" to "清水箱",
            "dust_bag" to "尘袋",
            "self_repair" to "自检修复",

            // —— 识别与避障 ——
            "ai_obstacle_detection" to "AI 避障",
            "obstacle_detection" to "障碍识别",
            "pet_detection" to "宠物识别",
            "furniture_detection" to "家具识别",
            "dirt_detection" to "脏污识别",
            "object_detection" to "物体识别",
            "carpet_detection" to "地毯识别",
            "camera" to "摄像头",
            "camera_stream" to "实时画面",

            // —— 清洁参数 ——
            "cleaning_sequence" to "清扫顺序",
            "cleaning_times" to "清扫遍数",
            "mop_pad_lift" to "拖布抬升",
            "auto_mount_mop" to "自动装卸拖布",
            "water_volume_level" to "拖地水量",
            "suction_level" to "吸力档位",
            "custom_cleaning_mode" to "自定义清洁模式",
            "voice_assistant" to "语音助手",
            "voice_prompt" to "语音提示",
            "do_not_disturb" to "勿扰模式",
            "dnd_start" to "勿扰开始时间",
            "dnd_end" to "勿扰结束时间",
            "resume" to "断点续扫",
            "auto_charge" to "自动回充",
            "off_peak_charging" to "错峰充电",
            "child_lock_switch" to "童锁",
            "led_switch" to "指示灯",
            "total_statistics" to "累计统计",
            "first_cleaning_date" to "首次使用日期"
        )

        /** 把英文 object_id 变成中文；查不到就给一个去下划线的可读英文 */
        fun cnName(slug: String, objId: String, friendly: String = ""): String {
            val tail = if (slug.isNotBlank() && objId.startsWith(slug)) objId.removePrefix(slug).trimStart('_') else objId
            // 先精确，再逐个后缀模糊（越长的键越优先，避免 "carpet" 抢先命中 "carpet_boost"）
            CN[tail]?.let { return it }
            val hit = CN.entries
                .filter { (k, _) -> tail == k || tail.endsWith("_$k") || tail.startsWith("${k}_") }
                .maxByOrNull { it.key.length }
            if (hit != null) return hit.value
            val clean = friendly
                .replace(Regex("(?i)^{0,1}"), "")
                .trim()
            if (clean.isNotBlank() && clean.any { it.code in 0x4E00..0x9FFF }) return clean
            return tail.split('_').joinToString(" ") { w ->
                if (w.isEmpty()) w else w[0].uppercase() + w.substring(1)
            }
        }
    }
}
