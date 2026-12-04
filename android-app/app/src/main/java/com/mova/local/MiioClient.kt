package com.mova.local

import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 本地 miIO 客户端（UDP 54321），不经过任何厂商服务器。
 *
 * 协议要点：
 *   包结构 = header(16) + token(16) + checksum(16) + AES-CBC(payload)
 *   header = magic(0x2131, BE) + length(BE, = payload+32) + unknown(4, 0) + deviceId(4) + timestamp(4)
 *   checksum = MD5(header + token + payload)
 *   key = MD5(token)，iv = MD5(key + token)，算法 AES-128-CBC + PKCS7
 */
class MiioException(message: String) : Exception(message)

class MiioClient(
    private val host: String,
    tokenHex: String,
    private val deviceId: Int = 0,
    private val timeoutMs: Int = 5000
) {
    companion object {
        private const val PORT = 54321
        private const val MAGIC_HI: Byte = 0x21
        private const val MAGIC_LO: Byte = 0x31
    }

    private val token: ByteArray = hexToBytes(tokenHex.trim())
    private val key: ByteArray
    private val iv: ByteArray
    private var msgId = 1

    init {
        if (token.size != 16) throw MiioException("token 必须是 32 位十六进制字符")
        key = md5(token)
        iv = md5(key + token)
    }

    // ------------------------------------------------------------ 对外 API

    fun readStatus(): RobotStatus {
        val pairs = RobotProfile.STATUS_PAIRS
        val resp = getProperties(pairs)
        val result = resp.optJSONArray("result") ?: throw MiioException("响应中没有 result 字段")
        val values = HashMap<Pair<Int, Int>, Int>()
        for (i in 0 until minOf(result.length(), pairs.size)) {
            val item = result.optJSONObject(i) ?: continue
            if (item.optInt("code", -1) == 0) {
                values[pairs[i]] = item.optInt("value", -1)
            }
        }
        if (values.isEmpty()) throw MiioException("设备返回了空数据，token 可能不正确")
        return RobotStatus(values)
    }

    fun start() = action(RobotProfile.SIID_ROBOT, RobotProfile.AIID_START)
    fun pause() = action(RobotProfile.SIID_ROBOT, RobotProfile.AIID_PAUSE)
    fun stop() = action(RobotProfile.SIID_CLEAN, RobotProfile.AIID_STOP)
    fun goHome() = action(RobotProfile.SIID_BATTERY, RobotProfile.AIID_CHARGE)
    fun findMe() = action(RobotProfile.SIID_LOCATE, RobotProfile.AIID_LOCATE)

    fun setSuction(level: Int): JSONObject =
        setProperty(RobotProfile.SIID_CLEAN, RobotProfile.PIID_SUCTION, level)

    fun setWater(level: Int): JSONObject =
        setProperty(RobotProfile.SIID_CLEAN, RobotProfile.PIID_WATER, level)

    /**
     * 按房间清扫。segmentIds 来自云端地图缓存（见 README 的"抓 segment id"章节）。
     * 默认负载 {"selects":[[ids]]}；若设备不认，改用 RobotProfile.segmentPayloadAlt。
     */
    fun cleanSegments(segmentIds: List<Int>): JSONObject {
        val value = JSONObject()
            .put("selects", JSONArray().put(JSONArray(segmentIds)))
            .toString()
        val params = JSONArray().put(JSONObject().put("piid", 1).put("value", value))
        return action(RobotProfile.SIID_CLEAN, RobotProfile.AIID_START_CUSTOM, params)
    }

    fun rawRequest(method: String, params: Any?): JSONObject = request(method, params)

    fun getProperties(pairs: List<Pair<Int, Int>>): JSONObject {
        val arr = JSONArray()
        pairs.forEach { arr.put(JSONObject().put("siid", it.first).put("piid", it.second)) }
        return request("get_properties", arr)
    }

    fun setProperty(siid: Int, piid: Int, value: Any): JSONObject {
        val arr = JSONArray().put(JSONObject().put("siid", siid).put("piid", piid).put("value", value))
        return request("set_properties", arr)
    }

    fun action(siid: Int, aiid: Int, params: JSONArray? = null): JSONObject {
        val body = JSONObject().put("siid", siid).put("aiid", aiid)
        if (params != null) body.put("in", params)
        return request("action", body)
    }

    // ------------------------------------------------------------ 收发实现

    fun request(method: String, params: Any?): JSONObject {
        val id = msgId++
        val body = JSONObject()
            .put("id", id)
            .put("method", method)
            .put("params", params ?: JSONArray())
        val plain = body.toString().toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        val packet = buildPacket(encrypt(plain))

        val socket = DatagramSocket()
        socket.soTimeout = timeoutMs
        try {
            val address = InetAddress.getByName(host)
            socket.send(DatagramPacket(packet, packet.size, address, PORT))
            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val incoming = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(incoming)
                } catch (e: SocketTimeoutException) {
                    break
                }
                val data = incoming.data.copyOf(incoming.length)
                val msg = try {
                    parse(data)
                } catch (e: Exception) {
                    null   // 可能是同网段其他设备的广播，忽略
                } ?: continue
                if (msg.optInt("id", -1) == id) return msg
            }
            throw MiioException("设备无响应。检查：IP 是否正确 / 手机与机器是否同一网段 / 2.4G 与 5G 是否被隔离")
        } finally {
            socket.close()
        }
    }

    private fun buildPacket(payload: ByteArray): ByteArray {
        val length = 32 + payload.size
        val out = ByteArray(48 + payload.size)

        out[0] = MAGIC_HI
        out[1] = MAGIC_LO
        out[2] = ((length ushr 8) and 0xFF).toByte()
        out[3] = (length and 0xFF).toByte()
        // 4..7 unknown 保持 0
        putInt(out, 8, deviceId)
        putInt(out, 12, (System.currentTimeMillis() / 1000).toInt())
        token.copyInto(out, 16)

        val digest = MessageDigest.getInstance("MD5")
        digest.update(out, 0, 32)
        digest.update(payload)
        digest.digest().copyInto(out, 32)

        payload.copyInto(out, 48)
        return out
    }

    private fun parse(raw: ByteArray): JSONObject {
        if (raw.size < 48) throw MiioException("响应过短")
        if (raw[0] != MAGIC_HI || raw[1] != MAGIC_LO) throw MiioException("magic 不匹配")

        val tokenIn = raw.copyOfRange(16, 32)
        if (!tokenIn.contentEquals(token)) throw MiioException("响应 token 与本地不一致")

        val digest = MessageDigest.getInstance("MD5")
        digest.update(raw, 0, 32)
        digest.update(raw, 48, raw.size - 48)
        if (!digest.digest().contentEquals(raw.copyOfRange(32, 48))) {
            throw MiioException("checksum 校验失败，token 可能不正确")
        }

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = cipher.doFinal(raw, 48, raw.size - 48)
        val text = String(plain, Charsets.UTF_8).trimEnd('\u0000')
        return JSONObject(text)
    }

    private fun encrypt(data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    // ------------------------------------------------------------ 工具

    private fun putInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 3] = (value and 0xFF).toByte()
    }

    private fun md5(data: ByteArray): ByteArray =
        MessageDigest.getInstance("MD5").digest(data)

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").replace(":", "")
        if (clean.length % 2 != 0) throw MiioException("token 长度不对")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
