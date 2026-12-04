package com.mova.local

/**
 * Dreame / MOVA 平台的 MIoT 地址映射。
 *
 * 数值取自 dreame-vacuum 集成的属性表，MOVA 与 Dreame 同平台。
 * 若某个字段在你的机器上读不到（返回 code != 0），用 [MiioClient.getProperties]
 * 逐个探测 siid/piid，改这里即可，不需要动协议层。
 */
object RobotProfile {

    // 服务 2：机器人主服务
    const val SIID_ROBOT = 2
    const val PIID_STATE = 1
    const val PIID_ERROR = 2
    const val AIID_START = 1
    const val AIID_PAUSE = 2

    // 服务 3：电池（属性 1 = 电量，动作 1 = 回充）
    const val SIID_BATTERY = 3
    const val PIID_BATTERY = 1
    const val AIID_CHARGE = 1

    // 服务 4：清扫控制
    const val SIID_CLEAN = 4
    const val PIID_CLEANING_TIME = 2
    const val PIID_CLEANED_AREA = 3
    const val PIID_SUCTION = 4
    const val PIID_WATER = 5
    const val PIID_CLEANING_MODE = 23
    const val AIID_START_CUSTOM = 1
    const val AIID_STOP = 2

    // 服务 5：定位（寻找机器）
    const val SIID_LOCATE = 5
    const val AIID_LOCATE = 1

    // 服务 9/10/11：耗材剩余百分比
    const val SIID_MAIN_BRUSH = 9
    const val PIID_MAIN_BRUSH = 2
    const val SIID_SIDE_BRUSH = 10
    const val PIID_SIDE_BRUSH = 2
    const val SIID_FILTER = 11
    const val PIID_FILTER = 1

    val STATUS_PAIRS = listOf(
        SIID_ROBOT to PIID_STATE,
        SIID_ROBOT to PIID_ERROR,
        SIID_BATTERY to PIID_BATTERY,
        SIID_CLEAN to PIID_CLEANED_AREA,
        SIID_CLEAN to PIID_CLEANING_TIME,
        SIID_CLEAN to PIID_SUCTION,
        SIID_CLEAN to PIID_WATER,
        SIID_CLEAN to PIID_CLEANING_MODE,
        SIID_MAIN_BRUSH to PIID_MAIN_BRUSH,
        SIID_SIDE_BRUSH to PIID_SIDE_BRUSH,
        SIID_FILTER to PIID_FILTER
    )

    val STATE_TEXT = mapOf(
        1 to "空闲", 2 to "清扫中", 3 to "已暂停", 4 to "故障",
        5 to "回充中", 6 to "充电中", 7 to "待机", 8 to "充电中",
        9 to "建图中", 10 to "待机", 11 to "清扫中", 12 to "充电中",
        13 to "故障", 14 to "已暂停", 15 to "回充中", 16 to "充电中",
        17 to "测试中", 18 to "远程控制", 19 to "空闲"
    )

    val FAULT_TEXT = mapOf(
        0 to "无故障", 1 to "激光雷达被遮挡", 2 to "碰撞传感器异常", 3 to "轮子悬空",
        4 to "悬崖传感器异常", 5 to "主机被困", 6 to "尘盒未装",         7 to "边刷卡住",
        8 to "主刷卡住", 10 to "水箱未装", 11 to "滤网异常", 12 to "边刷卡住",
        13 to "机器倾斜", 14 to "电池异常", 15 to "充电座异常",
        // 60+ 这批最常见的是「拖布没取/没装」类，官方文案就是这么分的
        61 to "无法规划路线", 62 to "无法规划路线", 63 to "前方受阻", 64 to "前方受阻",
        65 to "受限区域，无法通过", 66 to "受限区域，无法通过", 67 to "受限区域，无法通过",
        68 to "请取下拖布（当前任务不能装拖布盘）",
        69 to "拖布已取下", 70 to "拖布已取下",
        71 to "拖布盘被卡住，已停止旋转", 72 to "拖布盘被卡住，已停止旋转",
        74 to "拖布安装失败，请重新安装",
        75 to "电量过低，已自动关机"
    )

    val SUCTION_TEXT = listOf("静音", "标准", "强力", "超强")
}

class RobotStatus(private val values: Map<Pair<Int, Int>, Int>) {

    private fun v(siid: Int, piid: Int): Int? = values[siid to piid]

    val state: Int? = v(RobotProfile.SIID_ROBOT, RobotProfile.PIID_STATE)
    val error: Int? = v(RobotProfile.SIID_ROBOT, RobotProfile.PIID_ERROR)
    val battery: Int? = v(RobotProfile.SIID_BATTERY, RobotProfile.PIID_BATTERY)
    val area: Int? = v(RobotProfile.SIID_CLEAN, RobotProfile.PIID_CLEANED_AREA)
    val minutes: Int? = v(RobotProfile.SIID_CLEAN, RobotProfile.PIID_CLEANING_TIME)
    val suction: Int? = v(RobotProfile.SIID_CLEAN, RobotProfile.PIID_SUCTION)
    val water: Int? = v(RobotProfile.SIID_CLEAN, RobotProfile.PIID_WATER)
    val mode: Int? = v(RobotProfile.SIID_CLEAN, RobotProfile.PIID_CLEANING_MODE)
    val mainBrush: Int? = v(RobotProfile.SIID_MAIN_BRUSH, RobotProfile.PIID_MAIN_BRUSH)
    val sideBrush: Int? = v(RobotProfile.SIID_SIDE_BRUSH, RobotProfile.PIID_SIDE_BRUSH)
    val filter: Int? = v(RobotProfile.SIID_FILTER, RobotProfile.PIID_FILTER)

    val stateText: String
        get() = state?.let { RobotProfile.STATE_TEXT[it] } ?: "未知($state)"

    val faultText: String
        get() {
            val code = error ?: 0
            if (code == 0) return "无故障"
            return RobotProfile.FAULT_TEXT[code] ?: "故障码 $code"
        }

    val suctionText: String
        get() = suction?.let { RobotProfile.SUCTION_TEXT.getOrNull(it) } ?: "-"

    fun summary(): String = buildString {
        appendLine("状态    ${stateText}")
        appendLine("电量    ${battery ?: "-"}%")
        appendLine("故障    $faultText")
        appendLine("面积    ${area ?: "-"} m²   时长 ${minutes ?: "-"} 分钟")
        appendLine("吸力    $suctionText   水量 ${water ?: "-"} 档")
        append("耗材    主刷 ${mainBrush ?: "-"}% · 边刷 ${sideBrush ?: "-"}% · 滤网 ${filter ?: "-"}%")
    }
}
