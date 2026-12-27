package com.birdalarm.bird_alarm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 每日一鸟照片的查找与缓存。重点守住一条：**查询失败不能被当成「这只鸟没有照片」**记进缓存，
 * 否则第一次没网之后照片永远出不来。
 */
class BirdPhotosTest {
    @Test
    fun `每日照片按卡片尺寸和解码上限选取采样倍数`() {
        assertEquals(4, BirdPhotos.sampleSize(8000, 6000, 1080, 500))
        assertEquals(1, BirdPhotos.sampleSize(1280, 720, 1080, 500))
        assertEquals(2, BirdPhotos.sampleSize(12000, 500, 1080, 500))
    }

    @Test
    fun `同一观察逐张查找授权照片并使用照片署名`() {
        val result = BirdPhotos.parseINaturalist("""{"results":[{"photos":[{"url":"a"},{"url":"b","license_code":"cc-by","attribution":"Birdwatcher (CC BY)"}]}]}""")
        assertEquals(BirdPhoto("b", "iNaturalist · Birdwatcher (CC BY)"), result.photo)
    }

    @Test
    fun `iNaturalist 的许可证名称不能代替作者署名`() {
        for (label in listOf("CC-BY", "CC BY 4.0", "(cc by)", "CC-BY · CC-BY", "© (CC BY 4.0)", "(c) (CC BY)")) {
            val cache = JSONObject().put("url", "a").put("attribution", "iNaturalist · $label")
            assertNull(label, BirdPhotos.readCache(cache.toString(), 1L))
            val body = """{"results":[{"photos":[{"url":"a","license_code":"cc-by","attribution":"$label"}]}]}"""
            assertEquals(label, PhotoStatus.None, BirdPhotos.parseINaturalist(body).status)
        }
    }

    @Test
    fun `iNaturalist 可使用观察者署名并允许 CC0 无作者`() {
        val body = """{"results":[{"user":{"login":"Birdwatcher"},"photos":[{"url":"a","license_code":"cc-by","attribution":"CC-BY"}]}]}"""
        assertEquals("iNaturalist · Birdwatcher · CC-BY", BirdPhotos.parseINaturalist(body).photo?.attribution)
        val cc0 = """{"results":[{"photos":[{"url":"a","license_code":"cc0"}]}]}"""
        val credit = BirdPhotos.parseINaturalist(cc0).photo?.attribution
        assertEquals("iNaturalist · CC0", credit)
        val cache = JSONObject().put("url", "a").put("attribution", credit)
        assertEquals(credit, BirdPhotos.readCache(cache.toString(), 1L)?.photo?.attribution)
    }

    @Test
    fun `接口返回错误对象时允许重试`() {
        assertEquals(PhotoStatus.Failed, BirdPhotos.parseCommons("""{"error":{"code":"maxlag"}}""").status)
        assertEquals(PhotoStatus.Failed, BirdPhotos.parseINaturalist("""{"error":"busy"}""").status)
    }

    private class MemoryStore : KeyValueStore {
        val map = HashMap<String, Any>()
        override fun getString(key: String) = map[key] as? String
        override fun putString(key: String, value: String) { map[key] = value }
        override fun getLong(key: String) = map[key] as? Long
        override fun putLong(key: String, value: Long) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private fun inat(license: String?, user: String?) = JSONObject(
        mapOf("results" to listOf(mapOf(
            "user" to mapOf("name" to user, "login" to "login_name"),
            "photos" to listOf(mapOf("url" to "https://static.inaturalist.org/photos/1/square.jpg", "license_code" to license)),
        ))),
    ).toString()

    private val commons = """{"query":{"pages":{"1":{"imageinfo":[{"mime":"image/jpeg","thumburl":"https://upload.wikimedia.org/thumb/640px-bird.jpg",
        "extmetadata":{"Artist":{"value":"<a href=\"/wiki/User:Someone\">Rejoice Gassah</a>"},"LicenseShortName":{"value":"CC BY 4.0"}}}]}}}}"""

    @Test
    fun `署名字段写成 null 字符串时不能作为作者显示`() {
        val old = JSONObject().put("url", "a").put("attribution", "Wikimedia Commons · null · CC BY 4.0")
        assertEquals(null, BirdPhotos.readCache(old.toString(), 1L))
        assertEquals(PhotoStatus.None, BirdPhotos.parseCommons(commons.replace("Rejoice Gassah", "null")).status)
        assertEquals(PhotoStatus.None, BirdPhotos.parseCommons(commons.replace("Rejoice Gassah", "  ")).status)
    }

    @Test
    fun `缓存须保留署名且沿用当前认可的 Commons 许可`() {
        fun cache(credit: String) = JSONObject().put("url", "a").put("attribution", credit).toString()
        assertEquals(null, BirdPhotos.readCache(cache(""), 1L))
        assertEquals(null, BirdPhotos.readCache(cache("Wikimedia Commons · A · GFDL"), 1L))
        val valid = cache("Wikimedia Commons · A · B · CC BY-SA 4.0")
        assertEquals(PhotoStatus.Found, BirdPhotos.readCache(valid, 1L)?.status)
    }

    @Test
    fun `Commons 的作者不能只有许可名称`() {
        val cache = JSONObject().put("url", "a").put("attribution", "Wikimedia Commons · CC BY 4.0 · CC BY 4.0")
        assertNull(BirdPhotos.readCache(cache.toString(), 1L))
        assertEquals(PhotoStatus.None, BirdPhotos.parseCommons(commons.replace("Rejoice Gassah", "CC BY 4.0")).status)
    }

    @Test
    fun `Commons 只采用许可明确的照片`() {
        for (license in listOf("All rights reserved", "GFDL", "CC BY invalid", "CC BY-SA 4.0 other")) {
            assertEquals(license, PhotoStatus.None, BirdPhotos.parseCommons(commons.replace("CC BY 4.0", license)).status)
        }
        for (license in listOf("CC BY-SA 4.0", "CC BY 2.5", "CC0")) {
            assertEquals(license, PhotoStatus.Found, BirdPhotos.parseCommons(commons.replace("CC BY 4.0", license)).status)
        }
    }

    @Test
    fun `iNaturalist 有 CC 图时用它，并带上作者与许可证署名`() {
        val result = BirdPhotos.lookup("Cuculus micropterus", MemoryStore(), { inat("cc-by-nc", "Ujjal Kishor De") })
        assertEquals(PhotoStatus.Found, result.status)
        // square 缩略图要换成 medium，不然只有 75px
        assertTrue(result.photo!!.url.endsWith("/medium.jpg"))
        assertEquals("iNaturalist · Ujjal Kishor De · CC-BY-NC", result.photo.attribution)
    }

    @Test
    fun `没有许可证的照片（保留所有权利）不能用，退到 Commons`() {
        val result = BirdPhotos.lookup("Cuculus micropterus", MemoryStore(), { url -> if ("inaturalist" in url) inat(null, "someone") else commons })
        assertEquals(PhotoStatus.Found, result.status)
        assertTrue(result.photo!!.url.contains("upload.wikimedia.org"))
        // Artist 字段是 HTML，要扒成纯文本
        assertEquals("Wikimedia Commons · Rejoice Gassah · CC BY 4.0", result.photo.attribution)
    }

    @Test
    fun `两边都正常应答但确实没图就记「没有」，不再重复请求`() {
        var calls = 0
        val store = MemoryStore()
        val fetch = { url: String -> calls++; if ("inaturalist" in url) """{"results":[]}""" else """{"query":{}}""" }
        assertEquals(PhotoStatus.None, BirdPhotos.lookup("Genus nonexistent", store, fetch).status)
        assertEquals(2, calls)
        assertEquals(PhotoStatus.None, BirdPhotos.lookup("Genus nonexistent", store, fetch).status)
        assertEquals("「确实没有」应命中缓存，不该再发请求", 2, calls)
    }

    @Test
    fun `「没有」只记 7 天`() {
        var calls = 0
        val store = MemoryStore()
        val fetch = { url: String -> calls++; if ("inaturalist" in url) """{"results":[]}""" else """{"query":{}}""" }
        BirdPhotos.lookup("Genus nonexistent", store, fetch, now = 0L)
        BirdPhotos.lookup("Genus nonexistent", store, fetch, now = 8L * 24 * 3600 * 1000)
        assertEquals(4, calls)
    }

    @Test
    fun `查询失败不写缓存，网络恢复后能查到`() {
        val store = MemoryStore()
        val failed = BirdPhotos.lookup("Cuculus micropterus", store, { throw IOException("offline") })
        assertEquals(PhotoStatus.Failed, failed.status)
        assertNull(failed.photo)
        assertTrue(store.map.isEmpty())
        val retry = BirdPhotos.lookup("Cuculus micropterus", store, { inat("cc0", "someone") })
        assertEquals(PhotoStatus.Found, retry.status)
        assertEquals("iNaturalist · someone · CC0", retry.photo!!.attribution)
    }

    @Test
    fun `一边失败一边没图也算失败，下次重试`() {
        val store = MemoryStore()
        val result = BirdPhotos.lookup("Genus x", store, { url -> if ("inaturalist" in url) throw IOException() else """{"query":{}}""" })
        assertEquals(PhotoStatus.Failed, result.status)
        assertTrue(store.map.isEmpty())
    }
}
