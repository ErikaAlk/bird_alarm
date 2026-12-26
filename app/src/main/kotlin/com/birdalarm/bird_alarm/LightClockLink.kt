package com.birdalarm.bird_alarm

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.exception.ConnectionException
import no.nordicsemi.android.ble.exception.InvalidRequestException
import no.nordicsemi.android.ble.exception.RequestFailedException
import no.nordicsemi.android.ble.ktx.suspend
import java.io.IOException
import java.time.LocalDateTime
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 蓝牙写不进光闹钟的原因，[message] 直接给人看。 */
class LightClockException(message: String) : IOException(message)

private const val SCAN_TIMEOUT_MS = 20_000L
private const val CONNECT_TIMEOUT_MS = 15_000L
private const val REPLY_TIMEOUT_MS = 5_000L
private const val WRITE_GAP_MS = 100L
private const val SESSION_TIMEOUT_MS = 90_000L

/**
 * 用手机蓝牙找到绑定 ID 相符的灯，把 [plan] 写进“日出唤醒”，断开。
 * [stillWanted] 在写入前再问一次：扫描期间用户可能换了绑定 ID 或关了联动。
 * HA 在线时一直占着这盏灯的连接，灯不广播，这里就扫不到它；HA 掉线后灯才重新广播。
 */
@SuppressLint("MissingPermission")
suspend fun writeLightPlan(
    context: Context,
    bindId: String,
    plan: LightPlan,
    expected: LightPlan.On? = null,
    stillWanted: () -> Boolean,
): Boolean = coroutineScope {
    require(plan != LightPlan.Off || expected != null)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) throw LightClockException("需要 Android 12 或更高版本")
    if (Permissions.missingBluetooth(context).isNotEmpty()) throw LightClockException("未开启“附近的设备”权限")
    val adapter = context.getSystemService(BluetoothManager::class.java).adapter ?: throw LightClockException("手机不支持蓝牙")
    val scanner = adapter.bluetoothLeScanner ?: throw LightClockException("手机蓝牙已关闭")
    val device = findLight(adapter, scanner, bindId)
    if (!stillWanted()) throw LightClockException("设置已更改")
    val link = LightClockLink(context, bindId)
    // 库里的普通写入不能取消也没有超时，到点直接关掉连接，让等着的请求全部失败返回
    val guard = launch {
        delay(SESSION_TIMEOUT_MS)
        link.close()
    }
    try {
        link.apply(device, plan, expected, stillWanted)
    } catch (_: ConnectionException) {
        throw LightClockException("与光闹钟的连接中断")
    } catch (_: RequestFailedException) {
        throw LightClockException("光闹钟没有应答")
    } catch (_: InvalidRequestException) {
        // 两次请求之间断开了，后一个请求找不到设备
        throw LightClockException("与光闹钟的连接中断")
    } finally {
        guard.cancel()
        link.close()
    }
}

// 每次都重新扫描，不记地址直连：系统蓝牙重启后会忘记地址类型，直连可能一直连不上。
// 必须带过滤条件，熄屏时系统会停掉不带条件的扫描
@SuppressLint("MissingPermission")
private suspend fun findLight(adapter: BluetoothAdapter, scanner: BluetoothLeScanner, bindId: String): BluetoothDevice = withTimeoutOrNull(SCAN_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                // 宿舍里可能有别人的同款灯，只认自己的绑定 ID
                val advertised = LightProtocol.advertisedBindId(result.scanRecord?.getManufacturerSpecificData(LightProtocol.MANUFACTURER_ID))
                if (advertised != bindId || !continuation.isActive) return
                scanner.stopScan(this)
                continuation.resume(result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                if (continuation.isActive) continuation.resumeWithException(LightClockException("蓝牙扫描失败（$errorCode）"))
            }
        }
        // 扫描途中关了蓝牙，扫描已经停了，再调 stopScan 可能抛异常
        continuation.invokeOnCancellation { if (adapter.isEnabled) scanner.stopScan(callback) }
        scanner.startScan(
            listOf(ScanFilter.Builder().setDeviceName(LightProtocol.DEVICE_NAME).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            callback,
        )
    }
} ?: throw LightClockException("附近没有找到光闹钟")

private class LightClockLink(context: Context, private val bindId: String) : BleManager(context) {
    private var write: BluetoothGattCharacteristic? = null
    private var notify: BluetoothGattCharacteristic? = null

    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        val service = gatt.getService(uuid("fff0")) ?: return false
        write = service.getCharacteristic(uuid("fff1"))
        notify = service.getCharacteristic(uuid("fff2"))
        return write != null && notify != null
    }

    override fun initialize() {
        enableNotifications(notify).enqueue()
    }

    override fun onServicesInvalidated() {
        write = null
        notify = null
    }

    suspend fun apply(device: BluetoothDevice, plan: LightPlan, expected: LightPlan.On?, stillWanted: () -> Boolean): Boolean {
        connect(device).retry(3, 200).timeout(CONNECT_TIMEOUT_MS).suspend()
        request(LightProtocol.handshake(bindId), LightProtocol.REPLY_HANDSHAKE)
        val current = readSunrise()
        fun checkWritable() {
            if (!stillWanted()) throw LightClockException("设置已更改")
            if (current.isGlowing(LocalDateTime.now())) throw LightClockException("正在亮灯，稍后再设置")
        }
        checkWritable()
        if (expected == null) {
            send(LightProtocol.setTime(LocalDateTime.now())).suspend()
            delay(WRITE_GAP_MS)
        }
        val target = if (expected == null || current.matches(expected)) current.with(plan) else current
        if (target != current) {
            checkWritable()
            request(LightProtocol.writeSunrise(target), LightProtocol.REPLY_WRITE_SUNRISE)
            if (readSunrise() != target) throw LightClockException("光闹钟没有保存新的设置")
        }
        disconnect().suspend()
        return target != current
    }

    private suspend fun readSunrise(): SunriseAlarm =
        LightProtocol.sunriseFrom(request(LightProtocol.readSunrise(), LightProtocol.REPLY_READ_ALARM))
            ?: throw LightClockException("光闹钟返回的设置无法识别")

    /** 发一帧，等命令字是 [reply] 的回包。连接期间灯每隔几秒会主动推状态，按命令字区分。 */
    private suspend fun request(frame: ByteArray, reply: Int): LightProtocol.Frame {
        val data = waitForNotification(notify)
            .filter { packet -> packet != null && LightProtocol.split(packet).any { it.cmd == reply } }
            .trigger(send(frame))
            .timeout(REPLY_TIMEOUT_MS)
            .suspend()
        return LightProtocol.split(data.value!!).first { it.cmd == reply }
    }

    private fun send(frame: ByteArray) = writeCharacteristic(write, frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)

    private fun uuid(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
}
