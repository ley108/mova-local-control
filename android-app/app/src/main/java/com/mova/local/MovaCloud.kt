package com.mova.local

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * MOVA 云 API 客户端（纯标准库，零依赖）。
 *
 * 为什么这条路成立：控制指令**不需要 MQTT**。云端有两个通道：
 *   1. MQTT（19974）：官方 App 用来收实时推送，TLS + 客户端证书校验，第三方接不进去；
 *   2. HTTP RPC（13267）：`/dreame-iot-com-{host}/device/sendCommand`，和状态查询同一套鉴权。
 * 实测通道 2 可以下发 action 并拿回设备响应，所以 App 可以完全绕开 HA 直接控制机器人。
 *
 * 鉴权：
 *   - 登录 `POST /dreame-auth/oauth/token`，密码 = md5(明文 + 盐)，拿 access_token；
 *   - 之后所有请求把 access_token 放在 **`dreame-auth`** 头里（不是 Authorization）；
 *   - body 里带 `sign = md5(spliced(body) + 毫秒时间戳 + CID)` 和 `timestamp`。
 *
 * 这套参数是逆原版 App + 对照 dreame_vacuum 集成源码确认的，不是猜的。
 */
class MovaCloud(
    var user: String,
    var pass: String,
    var did: String
) {

    class CloudException(message: String) : Exception(message)

    /** 账号令牌 */
    var token: String = ""
        private set

    /** 云端 uid，MQTT 的 username 用的就是它（这里用不到，留作诊断） */
    var uid: String = ""
        private set

    /** 刷新令牌：官方 App 也是靠它续期，存下来可以免验证码重登 */
    var refreshToken: String = ""
        private set

    /** 指令网关的域名前缀，登录后从 bindDomain 取到，形如 "-20000" */
    var hostTag: String = ""
        private set

    var model: String = ""
        private set

    var bindDomain: String = ""
        private set

    /** 设备是否在线（云端视角）*/
    var online: Boolean = true
        private set

    var firmware: String = ""
        private set

    private var loginAt: Long = 0L
    private var seq: Int = (System.currentTimeMillis() % 100000).toInt()

    // ---------------------------------------------------------------- 登录

    fun login() {
        // 验证码登录没有密码可填，令牌过期只能重新收码
        if (pass.isBlank()) throw CloudException("登录已过期，请重新用手机号验证码登录")
        val pw = md5(pass + SALT)
        val form = "grant_type=password&scope=all&platform=ANDROID&type=account" +
                "&username=" + URLEncoder.encode(user, "UTF-8") +
                "&password=" + pw + "&country=cn&lang=zh_CN"
        val (code, body) = http(
            "POST", "$BASE/dreame-auth/oauth/token", form.toByteArray(Charsets.UTF_8),
            headers(null, "application/x-www-form-urlencoded")
        )
        if (code != 200) throw CloudException("登录失败 HTTP $code：${body.take(150)}")
        val j = JSONObject(body)
        if (j.optString("access_token").isBlank()) {
            throw CloudException("登录没有返回令牌：${body.take(150)}")
        }
        adopt(j)
    }

    fun ensureToken() {
        // 令牌 2 小时有效，提前 30 分钟换：先用 refresh_token，换不动再走原登录
        if (token.isNotBlank() && System.currentTimeMillis() - loginAt <= 90L * 60 * 1000) return
        if (refreshToken.isNotBlank() && loginByRefresh(refreshToken)) return
        login()
    }

    // ------------------------------------------------------------ 短信验证码

    /**
     * 发送短信验证码。
     *
     * 官方 App 是手机号 + 验证码登录，但接口字段名没有公开文档，也没抓到过发码
     * 报文。这里按 Dreame 系同源实现（`/dreame-auth/v2/oauth/sms`）把常见的
     * 字段组合依次试一遍，哪个返回成功就用哪个。失败时把最后一次云端的原文
     * 抛出去，用户能直接看到 code/msg，方便继续定位。
     */
    fun sendSmsCode(phone: String, areaCode: String = "86"): String {
        val base = linkedMapOf("country" to "cn", "lang" to "zh_CN")
        val variants = listOf(
            linkedMapOf("phone" to phone, "areaCode" to areaCode, "type" to "login"),
            linkedMapOf("phone" to phone, "phoneCode" to areaCode, "type" to "1"),
            linkedMapOf("phone" to phone, "countryCode" to areaCode, "scene" to "1"),
            linkedMapOf("mobile" to phone, "areaCode" to areaCode, "type" to "login")
        )
        var last = "没有可选接口"
        for (v in variants) {
            v.putAll(base)
            val body = v.entries.joinToString("&") {
                it.key + "=" + URLEncoder.encode(it.value, "UTF-8")
            }
            val (code, text) = http(
                "POST", "$BASE/dreame-auth/v2/oauth/sms", body.toByteArray(Charsets.UTF_8),
                headers(null, "application/x-www-form-urlencoded")
            )
            last = "HTTP $code ${text.take(140)}"
            if (looksOk(code, text)) return "验证码已发送"
        }
        throw CloudException(last)
    }

    /** 验证码换令牌。grant_type 与字段名的组合也按常见顺序试。 */
    fun loginBySms(phone: String, code: String, areaCode: String = "86") {
        val tail = "&scope=all&platform=ANDROID&type=account&country=cn&lang=zh_CN"
        val head = "phone=" + URLEncoder.encode(phone, "UTF-8") + "&areaCode=" + areaCode
        val tries = listOf(
            "grant_type=sms&$head&code=" + URLEncoder.encode(code, "UTF-8") + tail,
            "grant_type=sms&$head&smsCode=" + URLEncoder.encode(code, "UTF-8") + tail,
            "grant_type=sms_code&$head&code=" + URLEncoder.encode(code, "UTF-8") + tail,
            "grant_type=mobile&$head&code=" + URLEncoder.encode(code, "UTF-8") + tail
        )
        var last = "登录失败"
        for (form in tries) {
            val (c, text) = http(
                "POST", "$BASE/dreame-auth/oauth/token", form.toByteArray(Charsets.UTF_8),
                headers(null, "application/x-www-form-urlencoded")
            )
            val j = try {
                JSONObject(text)
            } catch (_: Exception) {
                null
            }
            if (j != null && j.optString("access_token").isNotBlank()) {
                adopt(j)
                return
            }
            last = "HTTP $c ${text.take(140)}"
        }
        throw CloudException(last)
    }

    /** 用刷新令牌续期。官方 App 的登录态就是这么保住的。 */
    fun loginByRefresh(rt: String): Boolean {
        val form = "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(rt, "UTF-8") +
                "&scope=all&platform=ANDROID&type=account&country=cn&lang=zh_CN"
        val (c, text) = http(
            "POST", "$BASE/dreame-auth/oauth/token", form.toByteArray(Charsets.UTF_8),
            headers(null, "application/x-www-form-urlencoded")
        )
        val j = try {
            JSONObject(text)
        } catch (_: Exception) {
            null
        } ?: return false
        val at = j.optString("access_token")
        if (at.isBlank()) return false
        adopt(j)
        return true
    }

    private fun adopt(j: JSONObject) {
        token = j.optString("access_token")
        uid = j.optString("uid").ifBlank { uid }
        val rt = j.optString("refresh_token")
        if (rt.isNotBlank()) refreshToken = rt
        loginAt = System.currentTimeMillis()
    }

    private fun looksOk(code: Int, text: String): Boolean {
        if (code !in 200..299) return false
        return try {
            val j = JSONObject(text)
            val c = j.optInt("code", 0)
            c == 0 || j.optBoolean("success", false)
        } catch (_: Exception) {
            true
        }
    }

    /** 删除设备（云端账号侧操作，本地服务器模式没有意义） */
    fun deleteDevice() {
        ensureToken()
        post("/dreame-user-iot/iotuserbind/device/del", JSONObject().put("did", did))
    }

    /** 登录后取设备列表，用来把 did 自动填上（官方 App 也是登录后自动带出设备） */
    fun listDevices(): JSONArray {
        ensureToken()
        val r = post(
            "/dreame-user-iot/iotuserbind/device/listV2",
            JSONObject().put("page", 1).put("size", 20)
        )
        val page = r.optJSONObject("data")?.optJSONObject("page") ?: return JSONArray()
        return page.optJSONArray("records") ?: JSONArray()
    }

    /**
     * 冷启动时把本机存的令牌灌进来。
     * loginAt 置 0 是故意的：存的 access_token 大概率已过期，先走一次 refresh 更稳。
     */
    fun restoreSession(access: String, refresh: String) {
        if (access.isNotBlank()) token = access
        if (refresh.isNotBlank()) refreshToken = refresh
        loginAt = 0L
    }

    // ------------------------------------------------------------ 设备信息

    fun deviceInfo(): JSONObject {
        ensureToken()
        val r = post("/dreame-user-iot/iotuserbind/device/info", JSONObject().put("did", did))
        val data = r.optJSONObject("data") ?: JSONObject()
        bindDomain = data.optString("bindDomain", bindDomain)
        if (bindDomain.isNotBlank()) hostTag = "-" + bindDomain.substringBefore(".")
        model = data.optString("model", model)
        firmware = data.optString("ver", firmware)
        online = data.optBoolean("online", online)
        return data
    }

    // ------------------------------------------------------ 云端清扫记录

    /**
     * 探测云端可能存在的清扫记录。
     *
     * 事实前提：这个机型**没有**可查询的任务列表（`/iotstatus/history` 恒返回
     * 空数组，`cleanRecord` 一类路径 404），官方 App 的“清洁记录”读的是手机
     * 本地库。这里只把剩下两条线索试全：消息中心，以及 getDeviceData 的若干
     * type。只有能解析出面积（+时长可选）的条目才会返回，解析不出就是空，
     * 绝不编造记录。
     */
    fun cloudHistory(): JSONArray {
        ensureToken()
        val out = JSONArray()
        val seen = HashSet<String>()
        for (p in listOf(
            "/dreame-messaging/user/device-messages/v2",
            "/dreame-messaging/user/device-messages"
        )) {
            try {
                collectMessages(
                    post(p, JSONObject().put("did", didValue()).put("page", 1).put("size", 50)),
                    out, seen
                )
            } catch (_: Exception) {
            }
        }
        for (t in listOf("history", "cleanRecord", "clean_record", "record", "task")) {
            try {
                collectMessages(
                    post(
                        "/dreame-user-iot/iotuserdata/getDeviceData",
                        JSONObject().put("did", did).put("type", t).put("limit", 50)
                            .put("timeStart", 0).put("timeEnd", 9999999999L)
                    ), out, seen
                )
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun didValue(): Any = did.toLongOrNull() ?: did

    /** 递归找“像一条记录”的节点；找到就不再往下钻它的子节点。 */
    private fun collectMessages(node: Any?, out: JSONArray, seen: MutableSet<String>) {
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) collectMessages(node.opt(i), out, seen)
            is JSONObject -> {
                val rec = parseRecord(node)
                if (rec != null) {
                    val key = rec.optLong("start").toString() + "/" + rec.optInt("area")
                    if (seen.add(key)) out.put(rec)
                    return
                }
                for (k in listOf("data", "list", "records", "messages", "items", "rows", "result")) {
                    if (node.has(k)) collectMessages(node.opt(k), out, seen)
                }
            }
        }
    }

    private fun parseRecord(o: JSONObject): JSONObject? {
        var area = -1
        for (k in listOf("area", "clean_area", "cleanArea", "cleaned_area")) {
            val v = o.opt(k)
            if (v is Number && v.toInt() >= 0) {
                area = v.toInt(); break
            }
        }
        val text = listOf("content", "title", "message", "msg", "body", "desc", "text")
            .map { o.optString(it, "") }.firstOrNull { it.isNotBlank() } ?: ""
        if (area < 0) {
            // 只认这一层自己的文本，别把整包 JSON 拼起来搜（会把多条串成一条）
            if (text.isBlank()) return null
            val m = AREA_RE.find(text) ?: return null
            area = m.groupValues[1].toDoubleOrNull()?.toInt() ?: return null
        }
        var minutes = 0
        val minDirect = o.optInt("minutes", 0)
        if (minDirect > 0) minutes = minDirect
        if (minutes == 0 && text.isNotBlank()) {
            MIN_RE.find(text)?.let { minutes = it.groupValues[1].toIntOrNull() ?: 0 }
            if (minutes == 0) {
                HOUR_RE.find(text)?.let {
                    minutes = ((it.groupValues[1].toDoubleOrNull() ?: 0.0) * 60).toInt()
                }
            }
        }
        if (minutes == 0) {
            val secs = o.optInt("duration", o.optInt("seconds", 0))
            if (secs > 0) minutes = secs / 60
        }
        var ts = 0L
        for (k in listOf("timestamp", "time", "createTime", "create_time", "ts", "pushTime", "sendTime")) {
            val v = o.opt(k)
            if (v is Number && v.toLong() > 0) {
                ts = v.toLong()
                if (ts > 10_000_000_000L) ts /= 1000
                break
            }
            if (v is String && v.toLongOrNull() != null && v.toLong() > 0) {
                ts = v.toLong()
                if (ts > 10_000_000_000L) ts /= 1000
                break
            }
        }
        if (ts <= 0L) ts = System.currentTimeMillis() / 1000
        return JSONObject()
            .put("start", ts)
            .put("end", ts + minutes * 60L)
            .put("duration", minutes * 60)
            .put("area", area)
            .put("minutes", minutes)
            .put("rooms", "")
            .put("mode", "")
            .put("error", "")
            .put("battery_start", -1)
            .put("battery_end", -1)
    }

    // ------------------------------------------------------ 官方地图数据

    /**
     * 拉官方地图。
     *
     * 云端把地图存在自家 OSS 上，取文件的唯一口子是
     * `POST /dreame-user-iot/iotfile/getDownloadUrl {filename}`，返回一个带签名
     * 的临时 URL，再 GET 那个 URL 才是真正的字节。官方 App 首页那套房间配色、
     * 家具轮廓、房间编号都在这个文件里，本地渲染只能做到配色对齐，做不到
     * 家具/纹理逐像素一致——所以云模式下优先用这份原图。
     *
     * 文件编号沿用官方约定：`ali_dreame/<uid>/<did>/8`（9 是帧/扩展，也试一下）。
     * 返回 PNG/JPEG 才算成功；云端偶尔给的是 JSON（内含 base64 图），也一并解。
     */
    fun officialMap(): ByteArray? {
        ensureToken()
        if (uid.isBlank()) {
            try {
                deviceInfo()
            } catch (_: Exception) {
            }
        }
        val u = uid.ifBlank { "0" }
        val names = listOf(
            "ali_dreame/$u/$did/8",
            "ali_dreame/$u/$did/9",
            "ali_dreame/$u/$did/8.png",
            "ali_dreame/$u/$did/map.png"
        )
        for (name in names) {
            val bytes = try {
                downloadByName(name)
            } catch (_: Exception) {
                null
            } ?: continue
            val img = asImage(bytes) ?: continue
            return img
        }
        return null
    }

    /**
     * 云端地图原始帧。
     *
     * 9 号文件是 `{"mapstr":[{"id":0,"angle":"0","map":"<base64 zlib>"}]}`，
     * 解出来的 raw 和本地服务器上传的帧完全同构（27 字节头 + 栅格 + JSON 元数据）。
     * 拿到它就能用 [MapRender] 按官方配色画图 —— 云模式的地图就是这么来的。
     */
    fun mapRaw(): ByteArray? {
        ensureToken()
        if (uid.isBlank()) {
            try {
                deviceInfo()
            } catch (_: Exception) {
            }
        }
        val u = uid.ifBlank { "0" }
        val blob = try {
            downloadByName("ali_dreame/$u/$did/9")
        } catch (e: Exception) {
            android.util.Log.w("MovaMap", "下载 9 失败: $e")
            null
        } ?: run {
            android.util.Log.w("MovaMap", "9 号文件为空（uid=$u did=$did）")
            return null
        }
        val obj = try {
            JSONObject(String(blob, Charsets.UTF_8))
        } catch (_: Exception) {
            return null
        }
        val arr = obj.optJSONArray("mapstr") ?: return null
        if (arr.length() == 0) return null
        val mapText = arr.optJSONObject(0)?.optString("map") ?: return null
        if (mapText.isBlank()) return null
        return decodeZlib(mapText)
    }

    /** base64(URL-safe) + zlib → 原始字节。地图帧和实时帧都是这个编码。 */
    fun decodeZlib(text: String): ByteArray? = try {
        var b64 = text.replace('_', '/').replace('-', '+')
        val pad = (4 - b64.length % 4) % 4
        if (pad > 0) b64 += "=".repeat(pad)
        val data = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        val inflater = java.util.zip.Inflater()
        inflater.setInput(data)
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16384)
        while (!inflater.finished()) {
            val n = inflater.inflate(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        inflater.end()
        out.toByteArray()
    } catch (e: Exception) {
        android.util.Log.w("MovaMap", "解压帧失败: $e")
        null
    }

    /**
     * 实时帧（属性 6.1）里的机器人位姿：x/y 毫米、a 度。
     * 值和地图帧同一套 base64+zlib，前 5 字节是头，接着 3 个 int16。
     */
    fun robotPose(): JSONObject? {
        ensureToken()
        val values = try {
            getProps(listOf("6.1"))
        } catch (_: Exception) {
            return null
        }
        val text = values["6.1"] as? String ?: return null
        val obj = try {
            JSONObject(text)
        } catch (_: Exception) {
            return null
        }
        val mapText = obj.optJSONArray("mapstr")?.optJSONObject(0)?.optString("map") ?: return null
        val raw = decodeZlib(mapText) ?: return null
        if (raw.size < 11) return null
        fun i16at(off: Int): Int {
            val v = (raw[off].toInt() and 0xFF) or ((raw[off + 1].toInt() and 0xFF) shl 8)
            return if (v >= 0x8000) v - 0x10000 else v
        }
        val x = i16at(5)
        val y = i16at(7)
        val a = i16at(9)
        if (x == 32767 || y == 32767) return null
        return JSONObject().put("x", x).put("y", y).put("a", a)
    }

    private fun downloadByName(name: String): ByteArray? {
        // model 是必填的：少了云端会回 10007 "model:must not be null"
        val r = post(
            "/dreame-user-iot/iotfile/getDownloadUrl",
            JSONObject().put("did", did)
                .put("model", model.ifBlank { "dreame.vacuum.r9406" })
                .put("filename", name)
        )
        val data = r.opt("data")
        val url = when (data) {
            is String -> data
            is JSONObject -> data.optString("url").ifBlank {
                data.optString("downloadUrl").ifBlank { data.optString("fileUrl") }
            }
            else -> ""
        }
        if (!url.startsWith("http")) return null
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 20000
        conn.instanceFollowRedirects = true
        val code = conn.responseCode
        val bytes = try {
            if (code in 200..299) conn.inputStream.use { it.readBytes() } else null
        } finally {
            conn.disconnect()
        }
        return if (bytes != null && bytes.size > 512) bytes else null
    }

    /** 只接受图片：PNG/JPEG 魔数，或 JSON 里给的 base64 图。 */
    private fun asImage(bytes: ByteArray): ByteArray? {
        if (bytes.size < 8) return null
        val png = bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte()
        val jpg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        if (png || jpg) return bytes
        val text = try {
            String(bytes, 0, minOf(bytes.size, 4 * 1024 * 1024), Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        if (!text.trimStart().startsWith("{")) return null
        return try {
            val o = JSONObject(text)
            val b64 = listOf("image", "img", "mapImage", "map_image", "picture")
                .map { o.optString(it, "") }.firstOrNull { it.length > 512 }
                ?: return null
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- 指令

    /**
     * 下发指令。method 常用：
     *   get_properties / set_properties / action
     * params 可以是 JSONArray（get_properties 的属性清单）或 JSONObject（action 的 in 参数）。
     */
    fun sendCommand(method: String, params: Any): JSONObject {
        ensureToken()
        seq += 1
        if (seq > 999999) seq = 1
        val inner = JSONObject()
            .put("did", did)
            .put("id", seq)
            .put("method", method)
            .put("params", params)
        val body = JSONObject().put("did", did).put("id", seq).put("data", inner)
        val r = post("/dreame-iot-com$hostTag/device/sendCommand", body)
        val code = r.optInt("code", -1)
        if (code != 0) {
            // 401/10001 之类：令牌过期，重登一次再试
            if (code == 401 || code == 10001) {
                token = ""
                login()
                return sendCommand(method, params)
            }
            throw CloudException("云端返回 $code：${r.optString("msg").ifBlank { r.optString("description") }}")
        }
        return r
    }

    /** 批量读属性。keys 形如 ["4.1", "3.1"]（siid.piid）。 */
    fun getProps(keys: List<String>): MutableMap<String, Any?> {
        val arr = JSONArray()
        keys.forEach { k ->
            val s = k.substringBefore('.').toIntOrNull() ?: return@forEach
            val p = k.substringAfter('.').toIntOrNull() ?: return@forEach
            arr.put(JSONObject().put("did", did).put("siid", s).put("piid", p))
        }
        val r = sendCommand("get_properties", arr)
        val out = HashMap<String, Any?>()
        val res = (r.optJSONObject("data") ?: JSONObject()).optJSONArray("result") ?: JSONArray()
        for (i in 0 until res.length()) {
            val o = res.optJSONObject(i) ?: continue
            val key = "${o.optInt("siid")}.${o.optInt("piid")}"
            if (o.optInt("code", 0) == 0) out[key] = o.opt("value")
        }
        return out
    }

    /** 写一个属性 */
    fun setProp(siid: Int, piid: Int, value: Any) {
        val arr = JSONArray().put(
            JSONObject().put("did", did).put("siid", siid).put("piid", piid).put("value", value)
        )
        sendCommand("set_properties", arr)
    }

    /** 执行一个动作 */
    fun action(siid: Int, aiid: Int, input: JSONArray? = null) {
        val p = JSONObject()
            .put("did", did)
            .put("siid", siid)
            .put("aiid", aiid)
            .put("in", input ?: JSONArray())
        sendCommand("action", p)
    }

    // ------------------------------------------------------------ 签名与 HTTP

    private fun post(path: String, body: JSONObject): JSONObject {
        val payload = signed(body).toString().toByteArray(Charsets.UTF_8)
        val (code, text) = http("POST", BASE + path, payload, headers(token, "application/json"))
        if (text.isBlank()) throw CloudException("云端无响应 HTTP $code")
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            throw CloudException("云端返回非 JSON（HTTP $code）：${text.take(150)}")
        }
    }

    private fun signed(body: JSONObject): JSONObject {
        val ms = System.currentTimeMillis()
        val base = spliced(body, true) + ms.toString() + CID
        return JSONObject(body.toString()).put("sign", md5(base)).put("timestamp", ms)
    }

    /**
     * 签名用的拼接规则，逐字段对齐原版实现：
     *  顶层：字符串/数字原样，布尔转 true/false，null 转 null，字典包成 `k=[内层]`；
     *  非顶层：字符串要带引号（等价 JSON 编码），**数组整段跳过**。
     * 顺序按 key 排序，用 & 连接。写错一个字符就是 401，所以这里不图省事。
     */
    private fun spliced(o: JSONObject, top: Boolean): String {
        val keys = ArrayList<String>()
        val it = o.keys()
        while (it.hasNext()) keys.add(it.next())
        keys.sort()
        val parts = ArrayList<String>(keys.size)
        for (k in keys) {
            val v = o.opt(k)
            when {
                v is JSONObject -> {
                    val inner = spliced(v, false)
                    parts.add(if (inner.isEmpty()) "$k=]" else "$k=[$inner]")
                }
                v is JSONArray -> if (top) parts.add("$k=" + canon(v))
                v == null || v == JSONObject.NULL -> parts.add("$k=null")
                v is Boolean -> parts.add("$k=" + if (v) "true" else "false")
                v is String -> parts.add(if (top) "$k=$v" else "$k=" + JSONObject.quote(v))
                else -> parts.add("$k=$v")
            }
        }
        return parts.joinToString("&")
    }

    /** 数组按 key 排序、紧凑序列化（与参考实现的 json.dumps(sort_keys=True) 等价） */
    private fun canon(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val ks = ArrayList<String>()
            val it = v.keys()
            while (it.hasNext()) ks.add(it.next())
            ks.sort()
            ks.joinToString(",", "{", "}") { k -> JSONObject.quote(k) + ":" + canon(v.opt(k)) }
        }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canon(v.opt(it)) }
        is String -> JSONObject.quote(v)
        is Boolean -> if (v) "true" else "false"
        is Number -> v.toString()
        else -> JSONObject.quote(v.toString())
    }

    private fun headers(tk: String?, ctype: String): Map<String, String> {
        val meta = "cv=a_$VID" +
                ";canvasHash=" + md5(user + "c").take(8) +
                ";webglHash=" + md5(user + "w").take(8) +
                ";visitorIdHash=$VS"
        val h = LinkedHashMap<String, String>()
        h["user-agent"] = UA
        h["dreame-meta"] = meta
        h["accept-encoding"] = "identity"
        h["content-type"] = ctype
        h["tenant-id"] = TENANT
        h["authorization"] = "Basic $AU"
        h["dreame-psd"] = "new"
        if (tk != null && tk.isNotBlank()) h["dreame-auth"] = tk
        return h
    }

    private fun http(
        method: String, url: String, body: ByteArray?, hdrs: Map<String, String>
    ): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 8000
            c.readTimeout = 20000
            c.setRequestProperty("Connection", "close")
            hdrs.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
            val out = ByteArrayOutputStream()
            stream.use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            return code to String(out.toByteArray(), Charsets.UTF_8)
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val BASE = "https://cn.iot.mova-tech.com:13267"
        private const val SALT = "RAylYC%fmSKp7%Tq"
        private const val CID = "gigxlmqwZ]7oWZUF"
        private const val VID = "10605530"
        private const val AU = "bW92YV9hcHA6VjdLb0NoTFc4dkhBQ3FHYg=="
        private const val UA = "Mova_Smarthome/1.2.4 (iPhone; iOS 18.4.1; Scale/3.00)"
        private const val TENANT = "000002"
        private const val VS = "10000000000000000000000000000000"

        /** 云端消息里的面积/时长：只用来补录历史，宁可漏也不猜。 */
        private val AREA_RE = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(?:m²|㎡|平方米|平米)")
        private val MIN_RE = Regex("([0-9]+)\\s*(?:分钟|min)")
        private val HOUR_RE = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(?:小时|h)")

        fun md5(s: String): String {
            val md = MessageDigest.getInstance("MD5")
            val bytes = md.digest(s.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) sb.append(String.format("%02x", b))
            return sb.toString()
        }

        // ---- 属性表（siid.piid），来源 dreame_vacuum 的 DreameVacuumPropertyMapping
        const val STATE = "2.1"
        const val ERROR = "2.2"
        const val BATTERY = "3.1"
        const val CHARGING_STATUS = "3.2"
        const val STATUS = "4.1"
        const val CLEAN_TIME = "4.2"
        const val CLEAN_AREA = "4.3"
        const val SUCTION = "4.4"
        const val WATER_VOLUME = "4.5"
        const val TASK_STATUS = "4.7"
        const val SN = "4.14"
        const val FAULTS = "4.18"
        const val CLEANING_MODE = "4.23"
        const val WARN = "4.35"
        const val PROGRESS = "4.63"
        const val CLEAN_COUNT = "12.3"
        const val TOTAL_AREA = "12.4"

        const val MAIN_BRUSH = "9.2"
        const val MAIN_BRUSH_H = "9.1"
        const val SIDE_BRUSH = "10.2"
        const val SIDE_BRUSH_H = "10.1"
        const val FILTER = "11.1"
        const val FILTER_H = "11.2"
        const val SENSOR = "16.1"
        const val SENSOR_H = "16.2"
        const val MOP_PAD = "18.1"
        const val MOP_PAD_H = "18.2"
        const val SILVER_ION = "19.2"
        const val SILVER_ION_H = "19.1"
        const val DEODORIZER = "29.2"
        const val DEODORIZER_H = "29.1"
        const val CLEAN_TANK = "27.1"
        const val DIRTY_TANK = "27.2"
        const val DUST_BAG = "27.3"
        const val DETERGENT_STATUS = "27.4"

        /** 一次轮询要读的全部属性 */
        val POLL_KEYS = listOf(
            STATE, ERROR, BATTERY, CHARGING_STATUS, STATUS, CLEAN_TIME, CLEAN_AREA,
            SUCTION, WATER_VOLUME, TASK_STATUS, FAULTS, CLEANING_MODE, WARN, PROGRESS,
            CLEAN_COUNT, TOTAL_AREA, MAIN_BRUSH, SIDE_BRUSH, FILTER, SENSOR, MOP_PAD,
            CLEAN_TANK, DIRTY_TANK, DUST_BAG, DETERGENT_STATUS
        )

        /** 云端耗材位（重置用） */
        val CONSUMABLE_ACTION = mapOf(
            "main_brush" to Pair(9, 1),
            "side_brush" to Pair(10, 1),
            "filter" to Pair(11, 1),
            "sensor" to Pair(16, 1),
            "mop_pad" to Pair(18, 1),
            "silver_ion" to Pair(19, 1),
            "deodorizer" to Pair(29, 1)
        )
    }
}
