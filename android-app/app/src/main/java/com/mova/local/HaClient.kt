package com.mova.local

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Home Assistant REST API 客户端。
 *
 * 走这条路而不是直连机器人，原因有三：
 *  1. HA 里的 dreame_vacuum 集成已经和机器人建立了**本地连接**（MQTT），控制指令不经厂商云；
 *  2. 房间列表（segment id + 名称 + 图标）由集成维护，不需要我们自己去云里抓；
 *  3. 不需要 device token，只要 HA 的长期访问令牌，机器人换固件也不用改 App。
 */
class HaClient(baseUrl: String, token: String) {

    private val base: String = baseUrl.trim().trimEnd('/')
    private val token: String = token.trim()

    class HaException(message: String) : Exception(message)

    private fun open(path: String, method: String): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 6000
        c.readTimeout = 25000
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        c.doInput = true
        if (method != "GET") c.doOutput = true
        return c
    }

    private fun fail(c: HttpURLConnection): Nothing {
        val text = try {
            c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: Exception) {
            ""
        }
        throw HaException("HTTP ${c.responseCode} ${text.take(300)}")
    }

    /** GET，返回原始 JSON 文本 */
    fun get(path: String): String {
        val c = open(path, "GET")
        try {
            if (c.responseCode !in 200..299) fail(c)
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** GET，返回二进制（地图截图走这里） */
    fun bytes(path: String): ByteArray {
        val c = open(path, "GET")
        try {
            if (c.responseCode !in 200..299) fail(c)
            val out = ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        } finally {
            c.disconnect()
        }
    }

    /** 调用 HA 服务，返回原始响应文本 */
    fun callService(domain: String, service: String, body: JSONObject): String {
        val c = open("/api/services/$domain/$service", "POST")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode !in 200..299) fail(c)
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
