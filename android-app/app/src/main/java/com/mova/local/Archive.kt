package com.mova.local

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 归档导出。
 *
 * 厂商要倒了，能带走的只有数据。这里把「这台机器身上所有还拿得到的东西」
 * 打成一个 JSON + 一张地图 PNG，落到一个能拷出来的目录：
 *
 *   /sdcard/Android/data/com.mova.local/files/archive/
 *
 * 内容包括：设备身份、全部云端属性、最后一次 HA 状态原文、实体清单、
 * 本地累计的清扫记录、房间缓存、以及当前这份 App 的连接配置（令牌不外带）。
 *
 * 之所以放在 external files 目录：Android 11 之后写公共「下载」目录要 MediaStore，
 * 而 external files 用文件管理器 / USB 就能直接拷走，卸载才会清。
 */
object Archive {

    fun dir(ctx: Context): File {
        val base = ctx.getExternalFilesDir("archive") ?: File(ctx.filesDir, "archive")
        if (!base.exists()) base.mkdirs()
        return base
    }

    /**
     * 导出一次。返回写好的文件。
     * [cloud] 传 null 表示当前不是云直连模式，那就只导本地存档。
     */
    fun export(
        ctx: Context,
        store: Store,
        prefs: android.content.SharedPreferences,
        cloud: MovaCloud?,
        cloudLink: CloudLink?
    ): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        val root = JSONObject()
        root.put("exported_at", stamp)
        root.put("app", "com.mova.local / MOVA 控制")
        root.put("note", "本地归档：厂商云停服后这份数据仍可读，但设备将失去远程控制能力。")

        // ---- 设备身份与云端属性
        if (cloud != null) {
            val dev = JSONObject()
            try {
                val info = cloud.deviceInfo()
                info.keys().forEach { k -> dev.put(k, info.opt(k)) }
            } catch (e: Exception) {
                dev.put("error", e.message ?: "读取失败")
            }
            dev.put("gateway_tag", cloud.hostTag)
            dev.put("bind_domain", cloud.bindDomain)
            root.put("device", dev)
            try {
                cloudLink?.let { root.put("cloud_props", it.snapshot()) }
            } catch (e: Exception) {
                root.put("cloud_props_error", e.message ?: "读取失败")
            }
        }

        // ---- 最后一次 HA 状态原文
        store.loadState()?.let { root.put("last_ha_state", it) }
        root.put("last_state_at", store.stateTs())

        // ---- 实体清单
        val ents = JSONArray()
        store.loadEntities().forEach { e ->
            ents.put(JSONObject().put("entity_id", e.id).put("name", e.name).put("state", e.state))
        }
        root.put("entities", ents)

        // ---- 本地清扫记录
        val recs = JSONArray()
        store.records().forEach { r ->
            recs.put(
                JSONObject()
                    .put("ts", r.ts)
                    .put("area_m2", r.area)
                    .put("minutes", r.minutes)
                    .put("rooms", r.rooms)
            )
        }
        root.put("clean_records", recs)

        // ---- 连接配置（不含任何令牌）
        val cfg = JSONObject()
            .put("mode", prefs.getString("mode", "ha"))
            .put("ha_base", prefs.getString("ha_base", ""))
            .put("entity", prefs.getString("entity", ""))
            .put("cloud_user", prefs.getString("cloud_user", ""))
            .put("cloud_did", prefs.getString("cloud_did", ""))
            .put("server_port", prefs.getInt("srv_port", 8088))
        root.put("config", cfg)

        val file = File(dir(ctx), "mova-archive-$stamp.json")
        file.writeText(root.toString(2), Charsets.UTF_8)

        // 地图一起搬过去，断云后还能看
        try {
            store.loadMap()?.let { bytes ->
                File(dir(ctx), "map-$stamp.png").writeBytes(bytes)
            }
        } catch (_: Exception) {
        }

        // 顺手留一份最新指针，方便脚本找
        try {
            File(dir(ctx), "latest.json").writeText(file.name, Charsets.UTF_8)
        } catch (_: Exception) {
        }

        return file
    }

    fun copyToClipboard(ctx: Context, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("MOVA 归档", text))
    }
}
