package com.birdalarm.bird_alarm

import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/** 一张鸟的照片：图片地址 + 署名（作者与许可证）。都是 CC 授权，**署名是许可证要求的**，别为了好看省掉。 */
data class BirdPhoto(val url: String, val attribution: String)

/** **「查失败」和「确实没有这只鸟的照片」必须分开**：早期版本把两者都记成「没有」，第一次没网之后图就再也出不来。 */
enum class PhotoStatus { Found, None, Failed }

data class PhotoResult(val status: PhotoStatus, val photo: BirdPhoto? = null)

/**
 * 按学名找一张鸟的照片，做法参考原作者的 Birdaholic：先问 iNaturalist（research 级观察、按点赞排序），
 * 没有再退到 Wikimedia Commons 的物种分类。两个都是公开接口，不需要 key。与 Birdaholic 不同的两点：
 * 只取 CC 授权的照片（iNaturalist 票数最高的往往是 All rights reserved）；图片自己下到本地再显示（能设超时、能缓存）。
 */
object BirdPhotos {
    /** 优先保留裁切后所需的像素，超大原图解码控制在约四百万像素内。 */
    fun sampleSize(width: Int, height: Int, targetWidth: Int, targetHeight: Int): Int {
        if (width <= 0 || height <= 0) return 1
        require(targetWidth > 0 && targetHeight > 0)
        var sample = 1
        while (width / sample / 2 >= targetWidth && height / sample / 2 >= targetHeight ||
            (width.toLong() / sample).coerceAtLeast(1) * (height / sample).coerceAtLeast(1) > 4_194_304L
        ) sample *= 2
        return sample
    }

    private const val PREFIX = "bird_photo_v2_"
    private const val CC_LICENSES = "cc0,cc-by,cc-by-nc,cc-by-sa,cc-by-nc-sa,cc-by-nd,cc-by-nc-nd"
    // 「确实没有」也别记一辈子：物种照片会陆续被人补上
    private const val NEGATIVE_TTL_MILLIS = 7 * 24 * 60 * 60 * 1000L

    /** 查这只鸟的照片。命中缓存直接返回；查询失败**不写缓存**，下次重试。 */
    fun lookup(
        sci: String,
        cache: KeyValueStore,
        fetch: (String) -> String,
        forceRefresh: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): PhotoResult {
        if (sci.isEmpty()) return PhotoResult(PhotoStatus.None)
        val key = PREFIX + sci
        if (!forceRefresh) readCache(cache.getString(key), now)?.let { return it }

        val inat = tryParse { parseINaturalist(fetch(iNaturalistUrl(sci))) }
        var photo = inat.photo
        var failed = inat.status == PhotoStatus.Failed
        if (photo == null) {
            val commons = tryParse { parseCommons(fetch(commonsUrl(sci))) }
            photo = commons.photo
            failed = failed || commons.status == PhotoStatus.Failed
        }
        return when {
            photo != null -> {
                cache.putString(key, JSONObject().put("url", photo.url).put("attribution", photo.attribution).put("ts", now).toString())
                PhotoResult(PhotoStatus.Found, photo)
            }
            // 两个来源都正常应答、就是没有可用的图：记一条会过期的「没有」
            !failed -> {
                cache.putString(key, JSONObject().put("none", true).put("ts", now).toString())
                PhotoResult(PhotoStatus.None)
            }
            // 网络失败：什么都不写，下次重试
            else -> PhotoResult(PhotoStatus.Failed)
        }
    }

    internal fun readCache(raw: String?, now: Long): PhotoResult? {
        if (raw.isNullOrEmpty()) return null
        return try {
            val data = JSONObject(raw)
            val url = data.optStringOrNull("url")
            val credit = data.optStringOrNull("attribution")?.trim().orEmpty()
            when {
                !url.isNullOrBlank() && validCredit(credit) -> PhotoResult(PhotoStatus.Found, BirdPhoto(url, credit))
                data.optBoolean("none") && now - data.optLong("ts") in 0 until NEGATIVE_TTL_MILLIS -> PhotoResult(PhotoStatus.None)
                else -> null
            }
        } catch (_: Exception) {
            null // 缓存坏了当没有，重新查一次
        }
    }

    private inline fun tryParse(block: () -> PhotoResult): PhotoResult =
        try { block() } catch (_: Exception) { PhotoResult(PhotoStatus.Failed) }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun iNaturalistUrl(sci: String) = "https://api.inaturalist.org/v1/observations?taxon_name=${enc(sci)}" +
        "&photos=true&quality_grade=research&photo_license=${enc(CC_LICENSES)}&order_by=votes&per_page=5"

    // Commons 上每个物种一个分类（Category:Genus_species），里面全是这种鸟的图
    fun commonsUrl(sci: String) = "https://commons.wikimedia.org/w/api.php?action=query&generator=categorymembers" +
        "&gcmtitle=${enc("Category:" + sci.replace(' ', '_'))}&gcmtype=file&gcmlimit=5&prop=imageinfo" +
        "&iiprop=${enc("url|mime|extmetadata")}&iiurlwidth=640&format=json"

    fun parseINaturalist(body: String): PhotoResult {
        val results = JSONObject(body).optJSONArray("results") ?: return PhotoResult(PhotoStatus.Failed)
        for (i in 0 until results.length()) {
            val observation = results.getJSONObject(i)
            val photos = observation.optJSONArray("photos") ?: continue
            val user = observation.optJSONObject("user")
            val author = user?.optStringOrNull("name")?.trim()?.takeIf(::hasAuthor)
                ?: user?.optStringOrNull("login")?.trim()?.takeIf(::hasAuthor).orEmpty()
            for (index in 0 until photos.length()) {
                val photo = photos.optJSONObject(index) ?: continue
                val url = photo.optStringOrNull("url")?.takeIf { it.isNotBlank() } ?: continue
                val license = photo.optStringOrNull("license_code")?.trim()?.lowercase() ?: continue
                if (license !in allowedLicenses) continue
                val credit = photo.optStringOrNull("attribution")?.trim()?.takeIf(::hasAuthor).orEmpty().ifBlank {
                    if (author.isBlank() && license != "cc0") continue
                    listOf(author, license.uppercase()).filter { it.isNotBlank() }.joinToString(" · ")
                }
                return PhotoResult(PhotoStatus.Found, BirdPhoto(url.replace("square.", "medium."), "iNaturalist · $credit"))
            }
        }
        return PhotoResult(PhotoStatus.None)
    }

    fun parseCommons(body: String): PhotoResult {
        val response = JSONObject(body)
        if (response.has("error")) return PhotoResult(PhotoStatus.Failed)
        val query = response.optJSONObject("query") ?: return PhotoResult(PhotoStatus.Failed)
        val pages = query.optJSONObject("pages") ?: return PhotoResult(PhotoStatus.None)
        for (key in pages.keys()) {
            val info = pages.getJSONObject(key).optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            if (!info.optString("mime").startsWith("image/")) continue
            val url = info.optStringOrNull("thumburl")?.takeIf { it.isNotBlank() }
                ?: info.optStringOrNull("url")?.takeIf { it.isNotBlank() } ?: continue
            val meta = info.optJSONObject("extmetadata")
            val author = plainText(meta?.optJSONObject("Artist")?.optStringOrNull("value").orEmpty())
            val license = plainText(meta?.optJSONObject("LicenseShortName")?.optStringOrNull("value").orEmpty())
            if (license !in commonsLicenses || !hasAuthor(author)) continue
            return PhotoResult(PhotoStatus.Found, BirdPhoto(url, "Wikimedia Commons · $author · $license"))
        }
        return PhotoResult(PhotoStatus.None)
    }

    private val allowedLicenses = CC_LICENSES.split(',').toSet()
    private val commonsLicenses = buildSet {
        add("CC0")
        add("CC0 1.0")
        for (code in allowedLicenses - "cc0") {
            val label = code.uppercase().replaceFirst('-', ' ')
            for (version in listOf("1.0", "2.0", "2.5", "3.0", "4.0")) add("$label $version")
        }
    }

    private fun licenseKey(text: String) = text.uppercase().filterNot { it.isWhitespace() || it in "-()" }
    private val licenseLabels = (allowedLicenses + commonsLicenses).map(::licenseKey).toSet()
    private val anonymousLabels = setOf("CC0", "CC0 1.0").map(::licenseKey).toSet()

    private fun hasAuthor(credit: String): Boolean {
        val author = credit.substringBefore(" · ").trim().removePrefix("©")
            .removePrefix("(c)").removePrefix("(C)").trim()
        return author.isNotBlank() && !author.equals("null", ignoreCase = true) && licenseKey(author) !in licenseLabels
    }

    private fun validCredit(credit: String): Boolean {
        if (credit.startsWith("iNaturalist · ")) {
            val detail = credit.removePrefix("iNaturalist · ")
            return hasAuthor(detail) || licenseKey(detail) in anonymousLabels
        }
        if (!credit.startsWith("Wikimedia Commons · ")) return false
        val detail = credit.removePrefix("Wikimedia Commons · ")
        return hasAuthor(detail.substringBeforeLast(" · ", "")) && detail.substringAfterLast(" · ") in commonsLicenses
    }

    // 保留完整署名。
    private fun plainText(html: String): String {
        val text = html.replace(Regex("<[^>]*>"), " ")
            .replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'")
            .replace(Regex("\\s+"), " ").trim()
        return text
    }

    /**
     * 图片按学名和来源地址缓存，换图后不会把新署名配到旧照片上。
     * 下过的图之后秒出、离线也有。失败返回 null。
     */
    fun imageFile(dir: File, sci: String, photo: BirdPhoto, forceRefresh: Boolean = false): File? = try {
        val file = File(dir, java.util.UUID.nameUUIDFromBytes("$sci\n${photo.url}".toByteArray()).toString() + ".img")
        if (forceRefresh || file.length() == 0L) Http.download(photo.url, file)
        file.takeIf { it.exists() && it.length() > 0 }
    } catch (_: Exception) {
        null
    }
}
