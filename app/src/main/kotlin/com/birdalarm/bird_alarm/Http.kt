package com.birdalarm.bird_alarm

import android.security.NetworkSecurityPolicy
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** 非 200 的应答。 */
class HttpStatusException(val code: Int) : IOException("HTTP $code")

internal suspend fun queryData(status: (String) -> Unit, xeno: Boolean = false, request: suspend () -> Unit) {
    try {
        request()
    } catch (e: IOException) {
        status(if (xeno && e.keyRejected()) e.xenoQueryMessage() else "查询失败，${e.userMessage()}，请重试")
    } catch (e: org.json.JSONException) {
        status("无法读取查询结果，请稍后重试")
    }
}

private fun Throwable.keyRejected() = this is HttpStatusException && (code == 401 || code == 403)

internal fun Throwable.xenoQueryMessage(): String = when {
    keyRejected() -> "xeno-canto 拒绝了请求，请在“设置”里检查 API Key"
    this is org.json.JSONException -> "无法读取 xeno-canto 返回的录音列表，请稍后重试"
    else -> userMessage()
}

internal fun Throwable.recordingDownloadMessage(): String = when {
    this is HttpStatusException && (code == 401 || code == 403) -> "服务器拒绝下载这条录音，请选择其他录音"
    this is HttpStatusException && (code == 404 || code == 410) -> "找不到这条录音，请重新搜索"
    else -> userMessage()
}

/** 几个联网请求用的最小封装（HttpURLConnection）。都是阻塞调用，放 Dispatchers.IO 里跑。 */
object Http {
    fun transportError(uri: URI): String? =
        if (uri.scheme.equals("http", ignoreCase = true) &&
            !NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(uri.host)
        ) "系统禁止向该地址发送明文请求，请使用 HTTPS" else null

    // Wikimedia 要求带可识别的 UA，默认的 Dalvik UA 会被限流
    private const val USER_AGENT = "BirdAlarm/${BuildConfig.VERSION_NAME} (Android; github.com/ErikaAlk/bird_alarm)"

    private fun open(url: String, timeoutMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", USER_AGENT)
        }

    fun get(url: String, timeoutMs: Int = 12_000, followRedirects: Boolean = true): String {
        val conn = open(url, timeoutMs)
        conn.instanceFollowRedirects = followRedirects
        try {
            if (conn.responseCode != 200) throw HttpStatusException(conn.responseCode)
            return conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    /** POST 一段 JSON，返回状态码。 */
    fun postJson(url: String, body: String, timeoutMs: Int = 10_000): Int {
        val conn = open(url, timeoutMs).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            return conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    // 只读取开头，避免把几十兆的录音提前下载到本机。网络错误不能记作没有录音。
    fun hasAudio(url: String): Boolean {
        val conn = open(url, 25_000)
        conn.setRequestProperty("Range", "bytes=0-127")
        try {
            when (conn.responseCode) {
                200, 206 -> Unit
                403, 404, 410, 416 -> return false
                else -> throw HttpStatusException(conn.responseCode)
            }
            val type = conn.contentType.orEmpty().substringBefore(';').trim().lowercase()
            if (!type.startsWith("audio/") && type != "application/ogg") return false
            return conn.inputStream.use { it.read() >= 0 }
        } finally {
            conn.disconnect()
        }
    }

    /** 边下边写进 [target]，[onProgress] 收到已下字节和总字节（总长未知时为 -1）。 */
    fun download(url: String, target: File, timeoutMs: Int = 25_000, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val conn = open(url, timeoutMs)
        try {
            if (conn.responseCode != 200) throw HttpStatusException(conn.responseCode)
            val total = conn.contentLengthLong
            target.parentFile?.mkdirs()
            var done = 0L
            val pending = File.createTempFile("download-", ".part", target.parentFile)
            try {
                conn.inputStream.use { input -> pending.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                } }
                check(done > 0) { "下载内容为空" }
                check(total < 0 || done == total) { "下载内容不完整，请重试" }
                java.nio.file.Files.move(pending.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally {
                pending.delete()
            }
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * 给人看的失败原因（DESIGN §14：说发生了什么、怎么补救）。网络层异常的 message 是系统的英文原话，换成一句中文。
 */
fun Throwable.userMessage(): String = when (this) {
    is HttpStatusException -> "服务器返回 $code"
    is java.net.SocketTimeoutException -> "连接超时，请稍后重试"
    is java.net.UnknownHostException -> "无网络连接，请检查网络设置"
    is javax.net.ssl.SSLException -> "安全连接失败，请稍后重试"
    is java.io.IOException -> "无法连接服务器，请检查网络"
    else -> message ?: "出错了，请稍后重试"
}
