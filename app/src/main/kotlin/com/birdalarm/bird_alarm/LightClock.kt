package com.birdalarm.bird_alarm

import java.net.URI
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** 灯开始亮之后这段时间内不改它的设置：日出最长持续 30 分钟，改时间会打断正在亮的日出。HA 侧用同一个值。 */
const val LIGHT_GLOW_MINUTES = 40L

/** 在日出前留出一次蓝牙连接时间，避免上次复查后 HA 断电，或重试时间越过日出。 */
internal fun lightCheckDelay(times: List<Long>, now: Long, normal: Duration): Duration {
    val next = times.filter { it > now }.minOrNull() ?: return normal
    val remaining = Duration.ofMillis(next - now)
    val advance = listOf(Duration.ofMinutes(15), Duration.ofMinutes(4))
        .firstOrNull { remaining > it } ?: return normal
    return minOf(normal, remaining.minus(advance))
}

internal data class LightStatus(val message: String, val times: List<Long>? = null) {
    fun text(now: Long): String {
        if (times == null) return message
        val next = times.firstOrNull { it > now } ?: return "$message，暂无要亮灯的闹钟"
        return "$message，下次亮灯 ${shortDateTime(millisToLocal(next), millisToLocal(now).toLocalDate())}"
    }
}

internal fun lightEndpoint(url: String) = runCatching { URI(url) }.getOrNull()
    ?.takeIf { it.scheme?.lowercase() in listOf("http", "https") && !it.host.isNullOrEmpty() }
    ?.takeIf { it.port == -1 || it.port in 1..65535 }

internal fun lightEndpointError(value: String): String? =
    if (value.isBlank() || lightEndpoint(value.trim()) != null) null
    else "请填写完整的 HTTP 或 HTTPS 地址，端口范围为 1 至 65535"

internal fun directDeviceKey(bindId: String, endpoint: String): String =
    java.util.UUID.nameUUIDFromBytes("$bindId\n$endpoint".toByteArray()).toString()

internal fun pendingDirectEndpoint(
    linked: Boolean, endpoint: String, bindId: String, pending: Set<String>, device: String?,
    plan: LightPlan? = null,
): String? {
    if (bindId.isBlank() || device == null) return null
    // 新地址仍在联动时，只有明确算出无需亮灯才能取消旧地址写给同一设备的日出。
    if (linked && endpoint.isNotBlank() && plan != LightPlan.Off) return null
    return pending.singleOrNull { device == directDeviceKey(bindId, it) }
}

internal fun unlinkRetryDelay(pending: Set<String>, retryUntil: Long, now: Long, direct: String?): Duration? = when {
    pending.isEmpty() -> null
    retryUntil > now -> Duration.ofMinutes(30)
    direct in pending -> Duration.ofHours(6)
    else -> null
}

/** 灯里只有一个“日出唤醒”（一个时刻加星期），这是它现在该有的样子。 */
sealed interface LightPlan {
    /** 蓝牙设备只保存一个时分和星期，不能把其它候选时间当作正在亮灯。 */
    fun programmedTimes(times: List<LocalDateTime>): List<LocalDateTime> = when (this) {
        is On -> times.filter { at ->
            at >= next && at < next.plusWeeks(1) && at.toLocalTime() == next.toLocalTime() &&
                weekdays and (1 shl (at.dayOfWeek.value - 1)) != 0
        }
        Off -> emptyList()
        is Glowing -> error("日出期间不能写入计划")
    }

    /** 在 [next] 的时刻亮，[weekdays] 是星期掩码：bit0 = 周一 … bit6 = 周日。 */
    data class On(val next: LocalDateTime, val weekdays: Int) : LightPlan {
        fun isGlowing(now: LocalDateTime, zone: ZoneId = ZoneId.systemDefault()): Boolean {
            val latest = now.toLocalDate().atTime(next.toLocalTime()).let { if (it > now) it.minusDays(1) else it }
            return latest >= next && now.epochMillis(zone) - latest.epochMillis(zone) in 0 until LIGHT_GLOW_MINUTES * 60_000L &&
                weekdays and (1 shl (latest.dayOfWeek.value - 1)) != 0
        }
    }
    data object Off : LightPlan

    /** 正在亮，[until] 之后才能改。 */
    data class Glowing(val until: LocalDateTime) : LightPlan
}

/**
 * 从亮灯时刻表算出要写进灯里的设置。星期只勾 7 天内同一时刻真正要亮的那几天：
 * 手机之后连不上灯时，不该亮的日子也不会亮。
 */
fun lightPlan(times: List<LocalDateTime>, now: LocalDateTime): LightPlan {
    times.lastOrNull { !it.isAfter(now) && it.isAfter(now.minusMinutes(LIGHT_GLOW_MINUTES)) }
        ?.let { return LightPlan.Glowing(it.plusMinutes(LIGHT_GLOW_MINUTES)) }
    val week = times.filter { it.isAfter(now) && it.isBefore(now.plusDays(7)) }
    val next = week.minOrNull() ?: return LightPlan.Off
    val weekdays = week.filter { it.toLocalTime() == next.toLocalTime() }.fold(0) { mask, at -> mask or (1 shl (at.dayOfWeek.value - 1)) }
    return LightPlan.On(next, weekdays)
}

/** “日出唤醒”的全部字段。设备一次收全部 9 个字节，改时间也要把铃声、音量、持续时间原样带上。 */
data class SunriseAlarm(
    val ring: Int,
    val ringType: Int,
    val volume: Int,
    val time: LocalTime,
    val weekdays: Int,
    val duration: Int,
    val enabled: Boolean,
) {
    fun with(plan: LightPlan): SunriseAlarm = when (plan) {
        is LightPlan.On -> copy(time = plan.next.toLocalTime(), weekdays = plan.weekdays, enabled = true)
        LightPlan.Off -> copy(enabled = false)
        is LightPlan.Glowing -> this
    }

    fun matches(plan: LightPlan.On): Boolean =
        enabled && time == plan.next.toLocalTime() && weekdays == plan.weekdays

    fun isGlowing(now: LocalDateTime): Boolean =
        enabled && LightPlan.On(now.toLocalDate().minusDays(1).atTime(time), weekdays).isGlowing(now)

    fun encode(): IntArray {
        // 12 点按小程序的换算：上午 12 = 12:xx，下午 12 = 00:xx
        val (pm, hour) = when (time.hour) {
            0 -> 1 to 12
            12 -> 0 to 12
            else -> if (time.hour > 12) 1 to time.hour - 12 else 0 to time.hour
        }
        return intArrayOf(ring, ringType, volume, pm, weekdays, hour, time.minute, duration, if (enabled) 1 else 0)
    }

    companion object {
        fun decode(b: List<Int>): SunriseAlarm {
            val hour = when {
                b[5] == 12 -> if (b[3] == 1) 0 else 12
                b[3] == 1 -> b[5] + 12
                else -> b[5]
            }
            // 出厂默认的星期最高位是 1，设备不看它
            return SunriseAlarm(b[0], b[1], b[2], LocalTime.of(hour, b[6]), b[4] and 0x7F, b[7], b[8] != 0)
        }
    }
}

/**
 * 早鸟派光闹钟（Ulight）的蓝牙帧编解码，不碰蓝牙。
 * 协议说明在 Workspace/lab/ha-dorm/early-bird-clock/PROTOCOL.md，HA 集成用的是同一套。
 */
object LightProtocol {
    const val DEVICE_NAME = "Ulight"
    /** 广播里的厂商数据：绑定 ID(6 字节) + 设备 MAC 倒序(6 字节)。 */
    const val MANUFACTURER_ID = 0xFFF0
    const val REPLY_HANDSHAKE = 0x02
    const val REPLY_READ_ALARM = 0x5E
    const val REPLY_WRITE_SUNRISE = 0x4A
    private const val SUNRISE_SCENE = 1
    private const val CHECK_XOR = 0xA8 xor 0x37

    data class Frame(val cmd: Int, val data: List<Int>)

    fun frame(cmd: Int, vararg data: Int): ByteArray {
        val head = intArrayOf(0xF5, cmd, data.size, *data)
        return (head + ((head.sum() and 0xFF) xor CHECK_XOR)).map { it.toByte() }.toByteArray()
    }

    /** 一次通知里可能不止一帧。只返回校验通过的。 */
    fun split(raw: ByteArray): List<Frame> {
        val frames = ArrayList<Frame>()
        var i = 0
        while (i + 4 <= raw.size && raw[i].toInt() and 0xFF == 0xF5) {
            val end = i + (raw[i + 2].toInt() and 0xFF) + 4
            if (end > raw.size) break
            val bytes = raw.copyOfRange(i, end)
            val values = bytes.map { it.toInt() and 0xFF }
            val data = values.subList(3, values.size - 1)
            if (frame(values[1], *data.toIntArray()).contentEquals(bytes)) frames += Frame(values[1], data)
            i = end
        }
        return frames
    }

    /** 握手必须用小程序账号的绑定 ID。 */
    fun handshake(bindId: String): ByteArray = frame(0x01, 0xA8, 0x37, *bindId.chunked(2).map { it.toInt(16) }.toIntArray())

    fun setTime(now: LocalDateTime): ByteArray =
        frame(0x10, now.year - 2000, now.monthValue, now.dayOfMonth, now.hour, now.minute, now.second, now.dayOfWeek.value)

    fun readSunrise(): ByteArray = frame(0xE5, SUNRISE_SCENE)

    fun writeSunrise(alarm: SunriseAlarm): ByteArray = frame(0xA4, *alarm.encode())

    fun sunriseFrom(frame: Frame): SunriseAlarm? {
        val data = frame.data
        if (frame.cmd != REPLY_READ_ALARM || data.size < 10 || data[0] != SUNRISE_SCENE) return null
        if (data[4] !in 0..1 || data[6] !in 1..12 || data[7] !in 0..59) return null
        return SunriseAlarm.decode(data.subList(1, 10))
    }

    /** 广播里的绑定 ID，写成 12 位十六进制。 */
    fun advertisedBindId(manufacturerData: ByteArray?): String? =
        manufacturerData?.takeIf { it.size >= 6 }?.take(6)?.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private val bindIdPattern = Regex("[0-9A-Fa-f]{1,12}")

    /** 空白表示清除绑定。全 0 和全 F 是灯还没绑定时的值。 */
    fun bindIdError(text: String): String? {
        val id = text.trim()
        return when {
            id.isEmpty() -> null
            !bindIdPattern.matches(id) -> "ID 最多 12 位，只含数字和字母 A 到 F"
            id.all { it == '0' } || id.equals("FFFFFFFFFFFF", ignoreCase = true) ->
                "这个值表示设备尚未绑定，请填写早鸟派小程序里的账号 ID"
            else -> null
        }
    }

    fun normalizeBindId(text: String): String? =
        text.trim().takeIf { it.isNotEmpty() && bindIdError(it) == null }?.uppercase()?.padStart(12, '0')
}
