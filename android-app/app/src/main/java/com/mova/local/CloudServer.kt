package com.mova.local

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * 内置的局域网控制服务。手写 HTTP，不引任何依赖。
 *
 * 为什么要在手机上再开一个 HTTP 服务？因为「自建服务器」的真实价值在于**统一入口**：
 *  - HA 挂了、App 卸了、手机换了，只要这台手机还插着电，`http://<手机IP>:8088/status` 就还在；
 *  - 家里的快捷指令、桌面小组件、树莓派脚本、`curl` 都只需要一个 URL；
 *  - 它把「登录 → 签名 → 下发 → 回读」这一整套封装成一个 GET，别人不用懂 MOVA 协议。
 *
 * 端点一律 GET，方便浏览器直接点：
 *   GET /                帮助
 *   GET /status          状态摘要
 *   GET /props           全部属性原始值
 *   GET /start           开始/继续清扫
 *   GET /pause           暂停
 *   GET /charge          回充
 *   GET /locate          让它出声
 *   GET /stop            停止当前任务
 *
 * 鉴权：`?token=xxx` 或请求头 `X-Mova-Token`，token 在 App 里生成，可随时更换。
 */
class CloudServer(
    private val port: Int,
    private val authToken: String,
    private val link: CloudLink,
    private val log: (String) -> Unit
) {

    @Volatile
    private var running = false
    private var server: ServerSocket? = null
    private val lock = Any()

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        thread(name = "mova-http", isDaemon = true) { loop() }
        log("局域网服务已启动 :$port")
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        log("局域网服务已停止")
    }

    private fun loop() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            server = ss
            while (running) {
                val sock = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (running) log("accept 失败：${e.message}")
                    break
                }
                thread(isDaemon = true) { handle(sock) }
            }
        } catch (e: Exception) {
            log("端口 $port 绑定失败：${e.message}")
            running = false
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 15000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            // 读掉请求头（本地服务不需要 body）
            var headerToken = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0 && line.substring(0, idx).trim().equals("X-Mova-Token", true)) {
                    headerToken = line.substring(idx + 1).trim()
                }
            }

            val path = target.substringBefore('?')
            val query = parseQuery(target.substringAfter('?', ""))
            val given = headerToken.ifBlank { query["token"] ?: "" }

            if (authToken.isNotBlank() && given != authToken) {
                reply(sock, 401, json().put("ok", false).put("error", "token 不对，加 ?token=… 再试"))
                return
            }
            if (method != "GET") {
                reply(sock, 405, json().put("ok", false).put("error", "只支持 GET"))
                return
            }

            when (path) {
                "/", "/help" -> reply(sock, 200, help())
                "/status" -> reply(sock, 200, status())
                "/props" -> reply(sock, 200, json().put("ok", true)
                    .put("props", synchronized(lock) { link.snapshot() }))
                "/start", "/pause", "/charge", "/locate", "/stop" -> reply(sock, 200, act(path.drop(1)))
                else -> reply(sock, 404, json().put("ok", false).put("error", "没有这个端点：$path"))
            }
        } catch (e: Exception) {
            log("请求出错：${e.message}")
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------- 端点

    private fun help(): JSONObject {
        val eps = JSONObject()
            .put("/status", "状态摘要")
            .put("/props", "全部属性原始值")
            .put("/start", "开始/继续清扫")
            .put("/pause", "暂停")
            .put("/charge", "回充")
            .put("/locate", "让它出声（会播放语音，慎用）")
            .put("/stop", "停止当前任务")
        return json().put("ok", true)
            .put("name", "MOVA 本地控制服务")
            .put("device", link.label)
            .put("endpoints", eps)
            .put("auth", "所有请求都要带 ?token=…")
    }

    private fun status(): JSONObject {
        val st = synchronized(lock) { link.fetchState() }
        val o = json().put("ok", true)
            .put("state", st.haState)
            .put("text", st.stateText)
            .put("subtitle", st.subtitle)
            .put("battery", st.battery)
            .put("area", st.area)
            .put("minutes", st.minutes)
            .put("fan_speed", st.fanSpeed)
            .put("progress", st.progress)
            .put("has_error", st.hasError)
            .put("firmware", st.firmware)
            .put("ts", System.currentTimeMillis())
        if (st.hasError) o.put("error", st.fault)
        return o
    }

    private fun act(name: String): JSONObject {
        val service = when (name) {
            "start" -> "start"
            "pause" -> "pause"
            "charge" -> "return_to_base"
            "locate" -> "locate"
            else -> "stop"
        }
        return try {
            synchronized(lock) { link.call("vacuum", service, JSONObject()) }
            log("HTTP 指令：$name")
            json().put("ok", true).put("action", name)
        } catch (e: Exception) {
            json().put("ok", false).put("action", name).put("error", e.message ?: "失败")
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun json(): JSONObject = JSONObject()

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        val out = HashMap<String, String>()
        q.split('&').forEach { kv ->
            if (kv.isBlank()) return@forEach
            val k = kv.substringBefore('=')
            val v = kv.substringAfter('=', "")
            out[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
        }
        return out
    }

    private fun reply(sock: Socket, code: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "ERR"}\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n" +
                "Access-Control-Allow-Origin: *\r\n\r\n"
        val out: OutputStream = sock.getOutputStream()
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}
