package com.mova.local

import org.json.JSONObject

/**
 * 功能目录：本地服务器与云端直连共用的一份「属性 → 控件」清单。
 *
 * 为什么要共用：官方 App 不管走云还是走本地，设置页都是同一套（地毯/地面/
 * 仿生贴边/基站/AI避障/语音助手…）。之前云模式没有实体索引，菜单被砍成一页，
 * 看起来像「基站设置没了」。把这份目录抽出来，云模式也用同一套属性去云端
 * 读值、生成同样的实体，菜单就一致了。
 *
 * 设备不支持某项时，读回来是空值，[buildEntities] 会跳过 —— 不会出现点不动的项。
 */
object Cat {

    /** 目录项：HA 域 + 机器人属性名 + 选项范围 */
    class Spec(
        val domain: String,
        val prop: String,
        val options: List<Int> = emptyList(),
        val min: Int = 0,
        val max: Int = 0,
        val unit: String = ""
    )

    /** object_id（去掉前缀）→ 控件规格 */
    val ITEMS: Map<String, Spec> = linkedMapOf(
        // —— 开关 ——
        "child_lock" to Spec("switch", "CHILD_LOCK"),
        "resume_cleaning" to Spec("switch", "RESUME_CLEANING"),
        "carpet_boost" to Spec("switch", "CARPET_BOOST"),
        "obstacle_avoidance" to Spec("switch", "OBSTACLE_AVOIDANCE"),
        "self_clean" to Spec("switch", "SELF_CLEAN"),
        "detergent" to Spec("switch", "AUTO_ADD_DETERGENT"),
        "auto_mount_mop" to Spec("switch", "AUTO_MOUNT_MOP"),
        "dynamic_edge_extension" to Spec("switch", "DYNAMIC_EDGE_EXTENSION"),
        "stain_recognition" to Spec("switch", "STAIN_RECOGNITION"),
        "y_clean" to Spec("switch", "Y_CLEAN"),
        "voice_assistant" to Spec("switch", "VOICE_ASSISTANT"),
        // —— 选项 ——
        "water_temperature" to Spec("select", "WATER_TEMPERATURE", listOf(0, 1, 2, 3)),
        "mop_wash_level" to Spec("select", "MOP_WASH_LEVEL", listOf(0, 1, 2)),
        "carpet_sensitivity" to Spec("select", "CARPET_SENSITIVITY", listOf(0, 1, 2)),
        "carpet_recognition" to Spec("select", "CARPET_RECOGNITION", listOf(0, 1, 2, 3)),
        "auto_empty" to Spec("select", "AUTO_DUST_COLLECTING", listOf(0, 1, 2, 3)),
        "auto_empty_frequency" to Spec("select", "AUTO_EMPTY_FREQUENCY", listOf(1, 2, 3)),
        "drying_time" to Spec("select", "DRYING_TIME", listOf(2, 3, 4)),
        // —— 数值 ——
        "volume" to Spec("number", "VOLUME", min = 0, max = 100),
        // —— 只读 ——
        "scheduled_clean" to Spec("sensor", "SCHEDULED_CLEAN"),
        "ai_obstacle_detection" to Spec("sensor", "AI_OBSTACLE_DETECTION"),
        "off_peak_charging" to Spec("sensor", "OFF_PEAK_CHARGING"),
        "clean_water_tank_status" to Spec("sensor", "CLEAN_WATER_TANK_STATUS"),
        "dirty_water_tank_status" to Spec("sensor", "DIRTY_WATER_TANK_STATUS"),
        "dust_bag_status" to Spec("sensor", "DUST_BAG_STATUS"),
        "detergent_status" to Spec("sensor", "DETERGENT_STATUS"),
        "hot_water_status" to Spec("sensor", "HOT_WATER_STATUS")
    )

    /**
     * 属性名 → "siid.piid"。
     * 云端读属性只认数字坐标，本地服务器认属性名，这张表把两边接起来。
     * 值来自 local-server/app/mapping.json（别手改，改完跑一次生成脚本）。
     */
    val PROPS: Map<String, String> = mapOf(
        "CHILD_LOCK" to "4.27",
        "RESUME_CLEANING" to "4.11",
        "CARPET_BOOST" to "4.12",
        "OBSTACLE_AVOIDANCE" to "4.21",
        "SELF_CLEAN" to "4.34",
        "AUTO_ADD_DETERGENT" to "4.37",
        "AUTO_MOUNT_MOP" to "4.45",
        "DYNAMIC_EDGE_EXTENSION" to "28.107",
        "STAIN_RECOGNITION" to "28.106",
        "Y_CLEAN" to "4.31",
        "VOICE_ASSISTANT" to "7.5",
        "WATER_TEMPERATURE" to "28.8",
        "MOP_WASH_LEVEL" to "4.46",
        "CARPET_SENSITIVITY" to "4.28",
        "CARPET_RECOGNITION" to "4.33",
        "AUTO_DUST_COLLECTING" to "15.1",
        "AUTO_EMPTY_FREQUENCY" to "15.2",
        "DRYING_TIME" to "4.40",
        "VOLUME" to "7.1",
        "SCHEDULED_CLEAN" to "4.47",
        "AI_OBSTACLE_DETECTION" to "4.22",
        "OFF_PEAK_CHARGING" to "3.3",
        "CLEAN_WATER_TANK_STATUS" to "27.1",
        "DIRTY_WATER_TANK_STATUS" to "27.2",
        "DUST_BAG_STATUS" to "27.3",
        "DETERGENT_STATUS" to "27.4",
        "HOT_WATER_STATUS" to "27.15"
    )

    /**
     * 把一批属性值变成实体列表。键是属性名（如 CHILD_LOCK），值是设备返回的原始值。
     * 读不到（null / 空串）的项直接跳过，菜单里就不会出现点不动的开关。
     */
    fun buildEntities(slug: String, values: Map<String, Any?>): List<Ent> {
        val out = ArrayList<Ent>()
        for ((obj, spec) in ITEMS) {
            val id = "${spec.domain}.${slug}_$obj"
            val raw = values[spec.prop]
            when (spec.domain) {
                "switch" -> {
                    val on = when (raw) {
                        is Boolean -> raw
                        is Int -> raw == 1
                        is Long -> raw.toInt() == 1
                        is String -> raw == "1" || raw == "true"
                        else -> continue
                    }
                    out.add(Ent(id, if (on) "on" else "off", EntityIndex.cnName(slug, obj)))
                }
                "select" -> {
                    val v = when (raw) {
                        is Int -> raw
                        is Long -> raw.toInt()
                        is String -> raw.toIntOrNull()
                        else -> null
                    } ?: continue
                    val attrs = JSONObject()
                        .put("options", org.json.JSONArray(spec.options.map { it.toString() }))
                    out.add(Ent(id, v.toString(), EntityIndex.cnName(slug, obj), attrs))
                }
                "number" -> {
                    val v = when (raw) {
                        is Int -> raw
                        is Long -> raw.toInt()
                        is String -> raw.toIntOrNull()
                        else -> null
                    } ?: continue
                    val attrs = JSONObject().put("min", spec.min).put("max", spec.max)
                    if (spec.unit.isNotBlank()) attrs.put("unit_of_measurement", spec.unit)
                    out.add(Ent(id, v.toString(), EntityIndex.cnName(slug, obj), attrs))
                }
                "sensor" -> {
                    if (raw == null || raw == JSONObject.NULL) continue
                    val text = raw.toString()
                    if (text.isBlank()) continue
                    out.add(Ent(id, text, EntityIndex.cnName(slug, obj)))
                }
            }
        }
        return out
    }
}
