package com.birdalarm.bird_alarm

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import androidx.core.util.writeText
import java.io.File
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal data class LightHistory(
    val endpoint: String?,
    val device: String,
    val pending: Set<String>,
    val retryUntil: Long,
    val direct: String?,
    val told: String?,
) {
    fun restored(active: String?, identity: String, now: Long): LightHistory {
        val unlinks = (pending + setOfNotNull(endpoint)) - setOfNotNull(active)
        val deadline = when {
            unlinks.isEmpty() -> 0L
            endpoint != null && endpoint != active -> now + Duration.ofDays(1).toMillis()
            else -> retryUntil
        }
        return copy(
            endpoint = active, device = identity, pending = unlinks, retryUntil = deadline,
            told = told.takeIf { device == identity },
        )
    }

    fun encode(): String = JSONObject().put("endpoint", endpoint).put("device", device)
        .put("pending", JSONArray(pending.sorted())).put("retryUntil", retryUntil)
        .put("direct", direct).put("told", told).toString()

    companion object {
        fun decode(raw: String): LightHistory {
            val json = JSONObject(raw)
            val pending = json.getJSONArray("pending")
            return LightHistory(
                json.optStringOrNull("endpoint"), json.getString("device"),
                (0 until pending.length()).mapTo(linkedSetOf()) { pending.getString(it) },
                json.getLong("retryUntil"), json.optStringOrNull("direct"), json.optStringOrNull("told"),
            )
        }
    }
}

// 云端恢复会替换 shared_prefs。本机曾经写过哪盏灯、还要通知哪些旧地址，只能由本机提供。
internal object LocalLightHistory : SharedPreferences.OnSharedPreferenceChangeListener {
    val localKeys = setOf(Store.KEY_UNLINK, Store.KEY_UNLINK_RETRY, Store.KEY_DIRECT, Store.KEY_LIGHT_TOLD)
    private val tracked = localKeys + setOf(Store.KEY_LIGHT, Store.KEY_WEBHOOK, Store.KEY_BIND_ID)
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private lateinit var target: AtomicFile
    private var last: LightHistory? = null

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "light-history.json"))

    private fun read(prefs: SharedPreferences): LightHistory {
        val url = prefs.getString(Store.KEY_WEBHOOK, null).orEmpty()
        val bindId = prefs.getString(Store.KEY_BIND_ID, null).orEmpty()
        return LightHistory(
            url.takeIf { prefs.getBoolean(Store.KEY_LIGHT, false) && lightEndpoint(it) != null },
            directDeviceKey(bindId, url), prefs.getStringSet(Store.KEY_UNLINK, null).orEmpty().toSet(),
            prefs.getLong(Store.KEY_UNLINK_RETRY, 0L), prefs.getString(Store.KEY_DIRECT, null),
            prefs.getString(Store.KEY_LIGHT_TOLD, null),
        )
    }

    fun observe(context: Context) {
        target = file(context)
        val prefs = context.getSharedPreferences("bird_alarm_app", Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(this)
        refresh(prefs)
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        if (Store.savingLight) return
        if (key != null && key !in tracked) return
        refresh(prefs)
    }

    fun refresh(prefs: SharedPreferences) {
        val state = read(prefs)
        if (state == last) return
        last = state
        Store.scope.launch(writer) {
            if (state.endpoint == null && state.pending.isEmpty() && state.direct == null && state.told.isNullOrEmpty()) {
                target.delete()
                return@launch
            }
            val raw = state.encode()
            if (!target.baseFile.exists() || target.readFully().decodeToString() != raw) target.writeText(raw)
        }
    }

    fun restore(context: Context) {
        val prefs = context.getSharedPreferences("bird_alarm_app", Context.MODE_PRIVATE)
        val editor = prefs.edit()
        localKeys.forEach { editor.remove(it) }
        val local = file(context)
        if (local.baseFile.exists()) {
            val current = read(prefs)
            val before = LightHistory.decode(local.readFully().decodeToString())
            val state = before.restored(current.endpoint, current.device, System.currentTimeMillis())
            editor.putStringSet(Store.KEY_UNLINK, state.pending)
                .putLong(Store.KEY_UNLINK_RETRY, state.retryUntil)
                .putString(Store.KEY_DIRECT, state.direct)
                .putString(Store.KEY_LIGHT_TOLD, state.told)
        }
        check(editor.commit()) { "无法恢复本机光闹钟记录" }
    }
}
