package com.birdalarm.bird_alarm

import org.json.JSONObject

/** 保留原始许可地址，展示时才提取协议名称和版本。 */
data class RecordingCredit(val recordist: String, val sourceUrl: String, val licenseUrl: String) {
    val licenseName: String
        get() {
            val match = ccLicense.matchEntire(licenseUrl) ?: return if (licenseUrl.isBlank()) "许可未注明" else "许可协议"
            val (code, version) = match.destructured
            return if (code == "zero") "CC0 $version" else "CC ${code.uppercase()} $version"
        }

    internal fun toJson(): JSONObject = JSONObject()
        .put("recordist", recordist).put("sourceUrl", sourceUrl).put("licenseUrl", licenseUrl)

    companion object {
        private val ccLicense = Regex(
            """https?://(?:www\.)?creativecommons\.org/(?:licenses|publicdomain)/([a-z-]+)/(\d+\.\d+)(?:/.*)?"""
        )

        internal fun fromJson(json: JSONObject) = RecordingCredit(
            json.getString("recordist"), json.getString("sourceUrl"), json.getString("licenseUrl"),
        )
    }
}

private fun JSONObject.link(key: String): String {
    val link = optStringOrNull(key).orEmpty().trim()
    return if (link.startsWith("//")) "https:$link" else link
}

internal fun recordingCredit(item: JSONObject): RecordingCredit? {
    val recordist = item.optStringOrNull("rec").orEmpty().trim()
    val source = item.link("url").ifEmpty { xenoSource(item.optStringOrNull("id").orEmpty()) }
    val license = item.link("lic")
    if (recordist.isEmpty() && source.isEmpty() && license.isEmpty()) return null
    return RecordingCredit(recordist, source, license)
}

private fun xenoSource(id: String) =
    if (id.toLongOrNull()?.let { it > 0 } == true) "https://xeno-canto.org/$id" else ""

internal fun BirdSound.displayCredit(): RecordingCredit {
    credit?.let { return it }
    val source = if (id.startsWith("xc-")) xenoSource(id.removePrefix("xc-").removeSuffix("-local")) else ""
    return RecordingCredit("", source, "")
}
