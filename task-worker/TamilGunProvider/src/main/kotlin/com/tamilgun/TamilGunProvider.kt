package com.tamilgun

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * TamilGun (tamilgun.now) — VidMov WordPress theme, HTML-scraped listings.
 *
 * Port of the Deccan Delight tgun scraper + playallu() resolver:
 * categories -> detail page -> player iframes; Player 2 (playallu.xyz)
 * resolved via the OpenSSL/CryptoJS protocol (view-register, decrypt page
 * config, encrypt fingerprint + md5 suffix, POST playiframe, decrypt token
 * URL). Player 1 (spirituallifewell) attempted best-effort.
 */
class TamilGunProvider : MainAPI() {
    override var mainUrl = "https://tamilgun.now"
    override var name = "TamilGun"
    override var lang = "ta"

    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        mainPage("hd-movies", "HD Movies"),
        mainPage("dubbed-movies", "Dubbed Movies"),
        mainPage("web-series", "Web Series"),
        mainPage("malayalam", "Malayalam"),
        mainPage("special-tv-shows", "Special TV Shows")
    )

    private val uaHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36"
    )

    private val seriesRe = Regex("(?i)(s\\d+\\s*ep|\\bep\\s*\\d|season\\s*\\d|episode|all episodes)")
    private val epNumRe = Regex("(?i)(?:s\\d+\\s*)?ep\\s*(\\d+)")

    private fun isSeries(title: String, category: String = ""): Boolean =
        seriesRe.containsMatchIn(title) || category == "web-series" || category == "special-tv-shows"

    private fun absUrl(href: String): String = when {
        href.startsWith("//") -> "https:$href"
        href.startsWith("http") -> href
        href.startsWith("/") -> "$mainUrl$href"
        else -> "$mainUrl/$href"
    }

    private fun originOf(u: String): String {
        val uri = URI(u)
        return "${uri.scheme}://${uri.host}"
    }

    // Hosts may prefix relative response URLs with mainUrl.
    private fun normalize(u: String): String {
        var x = u.trim()
        if (x.startsWith(mainUrl)) x = x.removePrefix(mainUrl).trimStart('/')
        return if (x.startsWith("http")) x else absUrl(x)
    }

    // Some posters are AVIF, which older Android image loaders fail to decode
    // (blank cards on the tablet). WordPress Photon transcodes them to JPEG.
    private fun fixPoster(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val noQuery = raw.substringBefore('?')
        if (!noQuery.lowercase().endsWith(".avif")) return raw
        val path = noQuery.removePrefix("https://").removePrefix("http://")
        return "https://i0.wp.com/$path?w=768"
    }

    private data class Item(
        val title: String,
        val url: String,
        val poster: String?,
        val year: Int?,
        val quality: String?
    )

    private fun parseItems(doc: Document, category: String = ""): List<Item> {
        val seen = mutableSetOf<String>()
        return doc.select("div.image-item").mapNotNull { el ->
            val a = el.selectFirst("a") ?: return@mapNotNull null
            val url = absUrl(a.attr("href").trim())
            if (!seen.add(url)) return@mapNotNull null
            val img = el.selectFirst("img")
            val title = (img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: el.selectFirst("h3")?.text()?.trim().orEmpty())
                .replace(Regex("\\s+"), " ").trim()
            if (title.isBlank()) return@mapNotNull null
            val year = el.selectFirst(".year")?.text()?.filter { it.isDigit() }?.take(4)?.toIntOrNull()
            val qual = el.selectFirst(".rating")?.text()?.trim()?.ifBlank { null }
            Item(title, url, fixPoster(img?.attr("src")?.ifBlank { null }), year, qual)
        }
    }

    private fun toSearchResponse(item: Item, category: String = "") =
        if (isSeries(item.title, category)) {
            newTvSeriesSearchResponse(item.title, item.url) {
                this.posterUrl = item.poster
                this.year = item.year
            }
        } else {
            newMovieSearchResponse(item.title, item.url, TvType.Movie) {
                this.posterUrl = item.poster
                this.year = item.year
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val slug = request.data.trim().trimStart('/').removePrefix("video-category/")
        val url = if (page <= 1) "$mainUrl/video-category/$slug/"
        else "$mainUrl/video-category/$slug/page/$page/"
        val doc = app.get(url, headers = uaHeaders).document
        val items = parseItems(doc, slug).map { toSearchResponse(it, slug) }
        val hasNext = doc.selectFirst("a.next.page-numbers") != null
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = runCatching {
            app.get("$mainUrl/?s=$encoded", headers = uaHeaders).document
        }.getOrNull() ?: return emptyList()
        return parseItems(doc).map { toSearchResponse(it) }.take(40)
    }

    private fun looksSeriesFromUrl(url: String): Boolean {
        val s = url.lowercase()
        return s.contains("ep-") || s.contains("-episode") || s.contains("episode-")
    }

    override suspend fun load(url: String): LoadResponse {
        val u = normalize(url)
        val doc = app.get(u, headers = uaHeaders).document
        val title = doc.title().removeSuffix(" - TamilGun").trim()
            .ifBlank { doc.selectFirst("h1")?.text()?.trim().orEmpty() }
            .ifBlank { "TamilGun" }
        val poster = fixPoster(doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
            ?: doc.selectFirst("meta[name=twitter:image]")?.attr("content")?.ifBlank { null })
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null }
        val series = isSeries(title) || looksSeriesFromUrl(u)
        return if (series) {
            val epNum = epNumRe.find(title)?.groupValues?.get(1)?.toIntOrNull()
            val episodes = listOf(newEpisode(u) {
                this.name = title
                this.episode = epNum
                this.season = 1
                this.posterUrl = poster
            })
            newTvSeriesLoadResponse(title, u, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
            }
        } else {
            newMovieLoadResponse(title, u, TvType.Movie, u) {
                this.posterUrl = poster
                this.plot = plot
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val detailUrl = normalize(data)
        val doc = runCatching { app.get(detailUrl, headers = uaHeaders).document }.getOrNull()
            ?: return false
        val emitted = mutableSetOf<String>()
        var any = false
        suspend fun emit(srcName: String, stream: String, type: ExtractorLinkType, headers: Map<String, String>) {
            if (!emitted.add(stream)) return
            callback(
                newExtractorLink(
                    source = name,
                    name = srcName,
                    url = stream,
                    type = type
                ) {
                    this.headers = headers
                    this.referer = headers["Referer"] ?: ""
                    quality = 720
                }
            )
            any = true
        }
        val iframes = doc.select("iframe").mapNotNull {
            it.attr("src").trim().ifBlank { null }?.let { s -> absUrl(s.replace("&amp;", "&")) }
        }
        for (src in iframes) {
            when {
                "playallu." in src -> {
                    val m3u8 = runCatching { resolvePlayAllu(src, detailUrl) }.getOrNull()
                    val origin = originOf(src)
                    if (!m3u8.isNullOrBlank()) emit(
                        "PlayAllu", m3u8, ExtractorLinkType.M3U8,
                        uaHeaders + mapOf("Referer" to "$origin/", "Origin" to origin)
                    )
                }
                "spirituallifewell" in src -> {
                    val stream = runCatching { resolveSimple(src) }.getOrNull()
                    if (!stream.isNullOrBlank()) {
                        val origin = originOf(src)
                        emit(
                            "Player 1", stream,
                            if (".m3u8" in stream) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                            uaHeaders + mapOf("Referer" to "$origin/")
                        )
                    }
                }
                else -> {
                    val stream = runCatching { resolveSimple(src) }.getOrNull()
                    if (!stream.isNullOrBlank()) {
                        val origin = originOf(src)
                        emit(
                            "Server", stream,
                            if (".m3u8" in stream) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                            uaHeaders + mapOf("Referer" to "$origin/")
                        )
                    }
                }
            }
        }
        return any
    }

    /** Best-effort: derive a direct stream URL from an embed page/response. */
    private suspend fun resolveSimple(embedUrl: String): String? {
        // Player 1 (spirituallifewell) resolve API shape.
        if ("spirituallifewell" in embedUrl) {
            val id = embedUrl.trimEnd('/').substringAfterLast('/')
            val origin = originOf(embedUrl)
            val text = app.get(
                "$origin/api/playback/resolve?contentType=video&videoId=$id",
                headers = uaHeaders + mapOf("Referer" to "$origin/")
            ).text
            val m = Regex("(?i)\"(?:url|streamUrl|playbackUrl|hlsUrl|m3u8|source)\"\\s*:\\s*\"((?:https?:)?//[^\"]+)\"")
                .find(text)?.groupValues?.get(1)
            if (!m.isNullOrBlank()) return m.replace("\\/", "/").let { if (it.startsWith("//")) "https:$it" else it }
        }
        val text = runCatching {
            app.get(embedUrl, headers = uaHeaders + mapOf("Referer" to "$mainUrl/")).text
        }.getOrNull() ?: return null
        val direct = listOf(
            Regex("(?i)\"urlStream\"\\s*:\\s*\"([^\"]+)\""),
            Regex("(?i)\"(?:file|source|url)\"\\s*:\\s*\"(https?://[^\"]+\\.m3u8[^\"]*)\""),
            Regex("(https?://[^\"'\\s]+\\.m3u8[^\"'\\s]*)"),
            Regex("(https?://[^\"'\\s]+\\.mp4[^\"'\\s]*)")
        )
        for (re in direct) {
            re.find(text)?.groupValues?.get(1)?.let { u ->
                return u.replace("\\/", "/").replace("&amp;", "&")
            }
        }
        return null
    }

    // ---------------- PlayAllu protocol (port of Deccan base.playallu) ----------------

    private suspend fun resolvePlayAllu(embedUrl: String, detailUrl: String): String? {
        val refOrigin = originOf(detailUrl)
        val page = app.get(embedUrl, headers = uaHeaders + mapOf("Referer" to "$refOrigin/")).text
        fun grab(key: String): String =
            Regex("""$key\s*=\s*["']([^"']*)""").find(page)?.groupValues?.get(1)
                ?: throw IllegalStateException("missing $key")
        val idfileEnc = grab("idfile_enc")
        val iduserEnc = grab("idUser_enc")
        val devPlay = runCatching { grab("DEV_PLAY") }.getOrDefault("")
        val domainApi = grab("DOMAIN_API").trimEnd('/')

        val idfile = opensslDecrypt(hexToBytes(idfileEnc), PW_DEC_IDFILE)
        val iduser = opensslDecrypt(hexToBytes(iduserEnc), PW_DEC_IDUSER)
        val domainPlay = if (devPlay == "thang") "https://my.9stream.net" else refOrigin
        val fingerprint = "{" +
            "\"idfile\": ${JSONObject.quote(idfile)}, " +
            "\"iduser\": ${JSONObject.quote(iduser)}, " +
            "\"domain_play\": ${JSONObject.quote(domainPlay)}, " +
            "\"platform\": \"Win32\", \"hlsSupport\": true}"
        val hexCt = bytesToHex(opensslEncrypt(fingerprint.toByteArray(Charsets.UTF_8), PW_ENC))
        val suffix = md5Hex((hexCt + SIGN_KEY).toByteArray(Charsets.UTF_8))
        val origin = originOf(embedUrl)
        val resp = app.post(
            "$domainApi/playiframe",
            data = mapOf("data" to "$hexCt|$suffix"),
            headers = uaHeaders + mapOf("Referer" to "$origin/", "Origin" to origin)
        ).text
        val jd = JSONObject(resp)
        if (jd.optInt("status") != 1) return null
        val m3u8 = opensslDecrypt(hexToBytes(jd.optString("data")), PW_RESP).trim()
        return m3u8.takeIf { it.startsWith("http") }
    }

    // OpenSSL "Salted__" + EvpKDF-MD5 (1 iter) + AES-CBC/PKCS5, CryptoJS-compatible.
    private fun evpKdf(password: ByteArray, salt: ByteArray, keyLen: Int, ivLen: Int): Pair<ByteArray, ByteArray> {
        val out = mutableListOf<ByteArray>()
        var prev: ByteArray? = null
        var total = 0
        val md = MessageDigest.getInstance("MD5")
        while (total < keyLen + ivLen) {
            md.reset()
            prev?.let { md.update(it) }
            md.update(password)
            md.update(salt)
            val block = md.digest()
            out.add(block)
            total += block.size
            prev = block
        }
        val all = out.fold(ByteArray(0)) { acc, b -> acc + b }
        return all.copyOfRange(0, keyLen) to all.copyOfRange(keyLen, keyLen + ivLen)
    }

    private fun opensslDecrypt(blob: ByteArray, passphrase: String): String {
        val salt = blob.copyOfRange(8, 16)
        val ct = blob.copyOfRange(16, blob.size)
        val (key, iv) = evpKdf(passphrase.toByteArray(Charsets.UTF_8), salt, 32, 16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(ct).toString(Charsets.UTF_8)
    }

    private fun opensslEncrypt(plain: ByteArray, passphrase: String): ByteArray {
        val salt = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val (key, iv) = evpKdf(passphrase.toByteArray(Charsets.UTF_8), salt, 32, 16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val ct = cipher.doFinal(plain)
        return "Salted__".toByteArray(Charsets.US_ASCII) + salt + ct
    }

    private fun hexToBytes(hex: String): ByteArray {
        val h = hex.trim()
        return ByteArray(h.length / 2) { i ->
            ((Character.digit(h[i * 2], 16) shl 4) + Character.digit(h[i * 2 + 1], 16)).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun md5Hex(data: ByteArray): String =
        bytesToHex(MessageDigest.getInstance("MD5").digest(data))

    private companion object {
        const val PW_DEC_IDFILE = "jcLycoRJT6OWjoWspgLMOZwS3aSS0lEn"
        const val PW_DEC_IDUSER = "PZZ3J3LDbLT0GY7qSA5wW5vchqgpO36O"
        const val PW_ENC = "vlVbUQhkOhoSfyteyzGeeDzU0BHoeTyZ"
        const val PW_RESP = "oJwmvmVBajMaRCTklxbfjavpQO7SZpsL"
        const val SIGN_KEY = "KRWN3AdgmxEMcd2vLN1ju9qKe8Feco5h"
    }
}
