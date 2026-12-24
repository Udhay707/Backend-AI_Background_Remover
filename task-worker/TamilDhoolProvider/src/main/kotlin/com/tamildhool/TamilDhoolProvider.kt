package com.tamildhool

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
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * TamilDhool (tamildhool.tech) — WordPress REST based provider.
 *
 * Port of the tdcore logic from plugin.video.tamildhool:
 * categories tree -> shows (leaf categories) -> dated episodes ->
 * direct HLS playlists derived from episode-card video IDs
 * (PBVideo vibrantpulselab primary, Bunny CDN backup).
 */
class TamilDhoolProvider : MainAPI() {
    override var mainUrl = "https://www.tamildhool.tech"
    override var name = "TamilDhool"
    override var lang = "ta"

    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    // Root category ids: Sun TV, Vijay TV, Zee Tamil, Sony Vizha.
    override val mainPage = mainPageOf(
        mainPage("29", "Sun TV"),
        mainPage("2", "Vijay TV"),
        mainPage("16", "Zee Tamil"),
        mainPage("633", "Sony Vizha")
    )

    // Site 403s non-browser UAs (verified: bare curl/urllib fail, Mozilla UA 200).
    private val uaHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36"
    )

    private data class Cat(val id: Int, val name: String, val slug: String, val parent: Int)

    @Volatile
    private var cachedCats: List<Cat>? = null

    private suspend fun categories(): List<Cat> {
        cachedCats?.let { return it }
        val text = app.get("$mainUrl/wp-json/wp/v2/categories?per_page=100&_fields=id,name,slug,parent,count", headers = uaHeaders).text
        val arr = JSONArray(text)
        val out = mutableListOf<Cat>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(Cat(o.optInt("id"), o.optString("name"), o.optString("slug"), o.optInt("parent")))
        }
        cachedCats = out
        return out
    }

    private fun showsOf(rootId: Int, cats: List<Cat>): List<Cat> {
        val children = cats.groupBy { it.parent }
        fun leaves(nodeId: Int): List<Cat> {
            val kids = children[nodeId].orEmpty()
            if (kids.isEmpty()) return emptyList()
            val out = mutableListOf<Cat>()
            for (c in kids) {
                val sub = leaves(c.id)
                if (sub.isEmpty()) out.add(c) else out.addAll(sub)
            }
            return out
        }
        val serialShows = mutableListOf<Cat>()
        val regularShows = mutableListOf<Cat>()
        for (child in children[rootId].orEmpty()) {
            val isSerial = "serial" in child.slug.lowercase() || "serial" in child.name.lowercase()
            (if (isSerial) serialShows else regularShows).addAll(leaves(child.id))
        }
        return (serialShows + regularShows).sortedBy { it.name.lowercase() }
    }

    // Categories carry no image; poster = thumb of the show's latest post.
    private val posterCache = mutableMapOf<Int, String?>()

    private suspend fun showPoster(catId: Int): String? {
        synchronized(posterCache) { posterCache[catId]?.let { return it } }
        val thumb = runCatching {
            val text = app.get(
                "$mainUrl/wp-json/wp/v2/posts?categories=$catId&per_page=1&_fields=content,featured_media",
                headers = uaHeaders
            ).text
            val arr = JSONArray(text)
            if (arr.length() == 0) null else {
                val post = arr.getJSONObject(0)
                val t = postThumb(postContent(post))
                // Bunny thumbs 403 without Referer in image loaders; fall back
                // to the post's featured image (site-hosted, loads freely).
                val host = t?.let { runCatching { URI(it).host }.getOrNull()?.lowercase() }
                if (host != null && host.endsWith("b-cdn.net") && post.optInt("featured_media") > 0) {
                    runCatching {
                        val m = JSONObject(app.get(
                            "$mainUrl/wp-json/wp/v2/media/${post.optInt("featured_media")}?_fields=source_url",
                            headers = uaHeaders
                        ).text)
                        m.optString("source_url").takeIf { it.isNotBlank() }
                    }.getOrNull() ?: t
                } else t
            }
        }.getOrNull()
        synchronized(posterCache) { posterCache[catId] = thumb }
        return thumb
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val rootId = request.data.toIntOrNull() ?: 29
        val shows = runCatching { showsOf(rootId, categories()) }.getOrDefault(emptyList())
        val posters = shows.associate { it.id to showPoster(it.id) }
        val items = shows.map { show ->
            newTvSeriesSearchResponse(show.name, "category:${show.id}") {
                this.posterUrl = posters[show.id]
            }
        }
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val text = runCatching {
            app.get("$mainUrl/wp-json/wp/v2/posts?search=$encoded&per_page=30&exclude=28&_fields=id,title,slug,date,content,link", headers = uaHeaders).text
        }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val post = arr.getJSONObject(i)
            val title = postTitle(post)
            val thumb = postThumb(postContent(post))
            out.add(newMovieSearchResponse(title, "post:${post.optInt("id")}", TvType.Movie) {
                this.posterUrl = thumb
                this.year = post.optString("date").take(4).toIntOrNull()
            })
        }
        return out
    }

    // Hosts prefix relative response URLs with mainUrl (observed on-device:
    // "category:641" arrives as "https://www.tamildhool.tech/category:641").
    private fun normalize(u: String): String {
        var x = u.trim()
        if (x.startsWith(mainUrl)) x = x.removePrefix(mainUrl).trimStart('/')
        return x
    }

    override suspend fun load(url: String): LoadResponse {
        val u = normalize(url)
        return when {
            u.startsWith("category:") -> loadShow(u)
            u.startsWith("post:") -> loadSingle(u.removePrefix("post:").toInt())
            else -> throw IllegalArgumentException("Unknown url: $url")
        }
    }

    private suspend fun loadShow(url: String): LoadResponse {
        val catId = url.removePrefix("category:").toInt()
        val cats = runCatching { categories() }.getOrDefault(emptyList())
        val showName = cats.firstOrNull { it.id == catId }?.name ?: "TamilDhool Show"
        val posts = fetchAllPosts(catId).sortedBy { it.optString("date") }
        val episodes = posts.mapIndexed { index, post ->
            val thumb = postThumb(postContent(post))
            newEpisode("post:${post.optInt("id")}") {
                this.name = postTitle(post)
                this.episode = index + 1
                this.season = 1
                this.posterUrl = thumb
                this.date = parseEpoch(post.optString("date"))
            }
        }
        val poster = posts.lastOrNull()?.let { postThumb(postContent(it)) }
        // Newest first in the list; episode numbers stay chronological.
        return newTvSeriesLoadResponse(showName, url, TvType.TvSeries, episodes.reversed()) {
            this.posterUrl = poster
            this.plot = showName
        }
    }

    private suspend fun loadSingle(postId: Int): LoadResponse {
        val post = fetchPost(postId)
        val title = postTitle(post)
        return newMovieLoadResponse(title, "post:$postId", TvType.Movie, "post:$postId") {
            this.posterUrl = postThumb(postContent(post))
            this.year = post.optString("date").take(4).toIntOrNull()
            this.plot = title
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val d = normalize(data)
        if (!d.startsWith("post:")) return false
        val postId = d.removePrefix("post:").toIntOrNull() ?: return false
        val post = runCatching { fetchPost(postId) }.getOrNull() ?: return false
        val cards = parseCards(postContent(post))
        var emitted = false
        for (card in orderCards(cards)) {
            val stream = playlistUrl(card) ?: continue
            callback(
                newExtractorLink(
                    source = name,
                    name = "${card.label} (${card.source})",
                    url = stream,
                    type = ExtractorLinkType.M3U8
                ) {
                    referer = "$mainUrl/"
                    headers = mapOf("Referer" to "$mainUrl/")
                    quality = if (card.source == "pbvideo") 720 else 480
                }
            )
            emitted = true
        }
        return emitted
    }

    // ---------------- WP REST helpers ----------------

    private suspend fun fetchAllPosts(categoryId: Int): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var page = 1
        while (page <= 50) {
            val text = app.get(
                "$mainUrl/wp-json/wp/v2/posts?categories=$categoryId&page=$page&per_page=100" +
                    "&_fields=id,title,slug,date,content,link",
                headers = uaHeaders
            ).text
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) out.add(arr.getJSONObject(i))
            if (arr.length() < 100) break
            page++
        }
        return out
    }

    private suspend fun fetchPost(postId: Int): JSONObject {
        val text = app.get(
            "$mainUrl/wp-json/wp/v2/posts/$postId?_fields=id,title,slug,date,content,link",
            headers = uaHeaders
        ).text
        return JSONObject(text)
    }

    private fun postTitle(post: JSONObject): String =
        post.optJSONObject("title")?.optString("rendered")?.replace(Regex("<[^>]+>"), "")?.trim().orEmpty()

    // Episode.date is epoch-millis (Long?); WP dates are ISO local strings.
    private fun parseEpoch(iso: String): Long? {
        if (iso.isBlank()) return null
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }
        return runCatching { fmt.parse(iso.take(19))?.time }.getOrNull()
    }

    private fun postContent(post: JSONObject): String =
        post.optJSONObject("content")?.optString("rendered").orEmpty()

    // ---------------- Cards (port of tdcore.parse_cards) ----------------

    private data class Card(val source: String, val videoId: String, val label: String, val thumb: String)

    private val figureRe = Regex("<figure[^>]*>(.*?)</figure>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val labelRe = Regex("td-source-label[^>]*>\\s*([^<]+)", RegexOption.IGNORE_CASE)
    private val videoRe = Regex("[?&]video=([^\"&#\\s]+)", RegexOption.IGNORE_CASE)
    private val imgRe = Regex("<img[^>]+src=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val pbIdRe = Regex("^[a-f0-9]{16}$", RegexOption.IGNORE_CASE)
    private val bunnyIdRe = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$", RegexOption.IGNORE_CASE)
    private val numericRe = Regex("^\\d+$")

    private fun classify(label: String, videoId: String): String {
        val l = label.lowercase()
        return when {
            "vimeo" in l || numericRe.matches(videoId) -> "vimeo"
            "plyr" in l || bunnyIdRe.matches(videoId) -> "bunny"
            "jw" in l || pbIdRe.matches(videoId) -> "pbvideo"
            else -> "unknown"
        }
    }

    private fun parseCards(content: String): List<Card> {
        val out = mutableListOf<Card>()
        for (m in figureRe.findAll(content)) {
            val block = m.groupValues[1]
            val videoId = videoRe.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val label = labelRe.find(block)?.groupValues?.get(1)?.trim().orEmpty()
            val thumb = imgRe.find(block)?.groupValues?.get(1).orEmpty()
            out.add(Card(classify(label, videoId), videoId, label, thumb))
        }
        return out
    }

    private fun postThumb(content: String): String? {
        val cards = parseCards(content)
        for (wanted in listOf("pbvideo", "bunny", "vimeo")) {
            cards.firstOrNull { it.source == wanted && it.thumb.isNotBlank() }?.let { return it.thumb }
        }
        return cards.firstOrNull { it.thumb.isNotBlank() }?.thumb
    }

    private fun playlistUrl(card: Card): String? {
        // Thumb host is the CDN host only for CDN-hosted thumbs; site-hosted
        // poster thumbs (wp-content) would yield a bogus host -> default.
        fun host(default: String): String {
            val h = runCatching { URI(card.thumb).host }.getOrNull()?.lowercase()
            return if (h != null && (h.endsWith("vibrantpulselab.com") || h.endsWith("b-cdn.net"))) h else default
        }
        // Only emit ids in the real CDNs' formats. Legacy "JW Player" cards
        // carry 15-char ids whose embed chain is dead (404 everywhere);
        // emitting them just makes the player fail before the Bunny backup.
        return when (card.source) {
            "pbvideo" -> if (pbIdRe.matches(card.videoId))
                "https://${host("media.vibrantpulselab.com")}/${card.videoId}/playlist.m3u8" else null
            "bunny" -> if (bunnyIdRe.matches(card.videoId))
                "https://${host("vz-8cf4325c-bc5.b-cdn.net")}/${card.videoId}/playlist.m3u8" else null
            else -> null
        }
    }

    private fun orderCards(cards: List<Card>): List<Card> {
        val playable = cards.filter { playlistUrl(it) != null }
        val first = playable.filter { it.source == "pbvideo" }
        val rest = playable.filter { it.source != "pbvideo" }
        return first + rest
    }
}
