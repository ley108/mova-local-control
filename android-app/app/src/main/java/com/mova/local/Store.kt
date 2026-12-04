package com.mova.local

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 本地存档层。
 *
 * 这一层的存在理由只有一个：**云/HA 断掉时，App 不能变成一块白屏**。
 *
 * 存四样东西：
 *  1. 最后一次完整状态（JSON），冷启动先渲染它，再等网络刷新；
 *  2. 最后一次户型图（PNG 文件），断云仍可看；
 *  3. 全部实体快照，断云时设置页仍能列出所有项（值灰掉）；
 *  4. 清洁记录（本地累计，不依赖任何云端历史）。
 *
 * 全部落在应用私有目录，卸载即清，不上传。
 */
class Store(ctx: Context) {

    private val prefs = ctx.getSharedPreferences("mova", Context.MODE_PRIVATE)
    private val mapFile = File(ctx.filesDir, "map_last.png")

    // ------------------------------------------------------------ 状态快照

    fun saveState(json: String) {
        prefs.edit()
            .putString("last_state", json)
            .putLong("last_state_ts", System.currentTimeMillis())
            .apply()
    }

    fun loadState(): JSONObject? = try {
        prefs.getString("last_state", null)?.let { JSONObject(it) }
    } catch (e: Exception) {
        null
    }

    fun stateTs(): Long = prefs.getLong("last_state_ts", 0L)

    // ------------------------------------------------------------ 地图存档

    fun saveMap(bytes: ByteArray) {
        try {
            mapFile.writeBytes(bytes)
            prefs.edit().putLong("last_map_ts", System.currentTimeMillis()).apply()
        } catch (_: Exception) {
        }
    }

    fun loadMap(): ByteArray? = try {
        if (mapFile.exists() && mapFile.length() > 0) mapFile.readBytes() else null
    } catch (e: Exception) {
        null
    }

    fun mapTs(): Long = prefs.getLong("last_map_ts", 0L)

    fun cacheSizeKb(): Int {
        val stateLen = (prefs.getString("last_state", "") ?: "").length
        val entLen = (prefs.getString("last_entities", "") ?: "").length
        return ((mapFile.length() + stateLen + entLen) / 1024).toInt()
    }

    // -------------------------------------------------------- 实体快照

    fun saveEntities(list: List<Ent>) {
        val arr = JSONArray()
        list.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("state", e.state)
                    .put("name", e.name)
                    .put("attrs", e.attrs)
            )
        }
        prefs.edit().putString("last_entities", arr.toString()).apply()
    }

    fun loadEntities(): List<Ent> {
        val out = ArrayList<Ent>()
        val raw = prefs.getString("last_entities", null) ?: return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Ent(
                        o.optString("id"),
                        o.optString("state"),
                        o.optString("name"),
                        o.optJSONObject("attrs") ?: JSONObject()
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    // ------------------------------------------------------------ 清洁记录

    /**
     * 记录一次完整的清扫。字段与官方 App 的「清洁记录」一致：时间、面积、时长、次数。
     * 本地累计，断云后仍然可查，这是本地化最实在的一块。
     */
    fun addRecord(area: Int, minutes: Int, rooms: String) {
        if (area <= 0 && minutes <= 0) return
        val raw = prefs.getString("records", "") ?: ""
        val line = "${System.currentTimeMillis()}|$area|$minutes|${rooms.replace("|", " ")}|local"
        val lines = (listOf(line) + raw.split('\n').filter { it.isNotBlank() }).take(120)
        prefs.edit().putString("records", lines.joinToString("\n")).apply()
    }

    /**
     * 按指定时间落一条（云端补录/导入用）。
     * 同一时间点同一面积视为同一条，重复补录不会堆脏数据。
     */
    fun addRecordAt(ts: Long, area: Int, minutes: Int, rooms: String, source: String = "cloud") {
        if (area <= 0 && minutes <= 0) return
        val raw = prefs.getString("records", "") ?: ""
        val lines = raw.split('\n').filter { it.isNotBlank() }.toMutableList()
        if (lines.any { it.startsWith("$ts|$area|") }) return
        lines.add(0, "$ts|$area|$minutes|${rooms.replace("|", " ")}|$source")
        prefs.edit().putString("records", lines.take(300).joinToString("\n")).apply()
    }

    fun records(): List<CleanRecord> {
        val raw = prefs.getString("records", "") ?: return emptyList()
        return raw.split('\n').filter { it.isNotBlank() }.mapNotNull { line ->
            val p = line.split('|')
            if (p.size < 3) return@mapNotNull null
            CleanRecord(
                p[0].toLongOrNull() ?: 0L,
                p[1].toIntOrNull() ?: 0,
                p[2].toIntOrNull() ?: 0,
                p.getOrElse(3) { "" },
                p.getOrElse(4) { "local" }
            )
        }
    }

    fun clearRecords() {
        prefs.edit().remove("records").apply()
    }
}

/**
 * 一条清扫记录。
 * @param source local = 本机/本地服务自己攒的；cloud = 从云端补录或外部导入的
 */
data class CleanRecord(
    val ts: Long,
    val area: Int,
    val minutes: Int,
    val rooms: String,
    val source: String = "local"
)
