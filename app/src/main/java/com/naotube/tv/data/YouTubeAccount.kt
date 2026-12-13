/*
 * NaoTube — client YouTube pour Android TV
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Sign-in works like YouTube's own TV app: the TV shows a code, the user enters it on
 * youtube.com/activate. The same approach is used by SmartTube and YouTube.js (LuanRT).
 */
package com.naotube.tv.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/** The signed-in Google account, as YouTube shows it. */
data class AccountProfile(val name: String, val handle: String?, val avatar: String?)

/** A code waiting to be entered on youtube.com/activate. */
data class SignInCode(
    val userCode: String,
    val verificationUrl: String,
    internal val deviceCode: String,
    internal val intervalSec: Int,
    val expiresAt: Long,
)

sealed interface SignInResult {
    data object Waiting : SignInResult
    data object Done : SignInResult
    data object Denied : SignInResult
    data object Expired : SignInResult
}

class YouTubeAccount(context: Context, private val client: OkHttpClient) {

    private val prefs = context.getSharedPreferences("naotube_account", Context.MODE_PRIVATE)
    private val refreshLock = Mutex()

    private val _profile = MutableStateFlow(loadProfile())
    /** Null when nobody is signed in. */
    val profile: StateFlow<AccountProfile?> = _profile

    private val _signedIn = MutableStateFlow(prefs.getString(KEY_REFRESH, null) != null)
    val signedIn: StateFlow<Boolean> = _signedIn

    // ------------------------------------------------------------------ sign-in

    /** Step 1: asks Google for a code to show on the TV. */
    suspend fun startSignIn(): SignInCode = withContext(Dispatchers.IO) {
        val (clientId, _) = clientIdentity()
        val body = JSONObject()
            .put("client_id", clientId)
            .put("scope", SCOPE)
            .put("device_id", deviceId())
            .put("device_model", "ytlr::")
        val json = postJson("$BASE/o/oauth2/device/code", body)
        if (json.has("error_code") || !json.has("user_code")) {
            // The TV app may have changed its identity: look it up again next time.
            prefs.edit().remove(KEY_CLIENT_ID).remove(KEY_CLIENT_SECRET).apply()
            throw IOException("Google n'a pas donné de code de connexion.")
        }
        SignInCode(
            userCode = json.getString("user_code"),
            verificationUrl = json.optString("verification_url", "https://www.youtube.com/activate"),
            deviceCode = json.getString("device_code"),
            intervalSec = json.optInt("interval", 5).coerceAtLeast(2),
            expiresAt = System.currentTimeMillis() + json.optLong("expires_in", 1800) * 1000,
        )
    }

    /** Step 2: called every [SignInCode.intervalSec] seconds until the user has entered the code. */
    suspend fun checkSignIn(code: SignInCode): SignInResult = withContext(Dispatchers.IO) {
        if (System.currentTimeMillis() > code.expiresAt) return@withContext SignInResult.Expired
        val (clientId, secret) = clientIdentity()
        val json = postJson(
            "$BASE/o/oauth2/token",
            JSONObject()
                .put("client_id", clientId)
                .put("client_secret", secret)
                .put("code", code.deviceCode)
                .put("grant_type", "http://oauth.net/grant_type/device/1.0"),
        )
        when (json.optString("error")) {
            "" -> {
                val refresh = json.optString("refresh_token")
                if (refresh.isEmpty()) throw IOException("Réponse de Google incomplète.")
                prefs.edit()
                    .putString(KEY_REFRESH, refresh)
                    .putString(KEY_ACCESS, json.getString("access_token"))
                    .putLong(KEY_EXPIRY, System.currentTimeMillis() + json.optLong("expires_in", 3600) * 1000)
                    .apply()
                _signedIn.value = true
                runCatching { refreshProfile() }
                SignInResult.Done
            }
            "authorization_pending", "slow_down" -> SignInResult.Waiting
            "access_denied" -> SignInResult.Denied
            "expired_token" -> SignInResult.Expired
            else -> throw IOException("Connexion refusée par Google (${json.optString("error")}).")
        }
    }

    fun signOut() {
        val token = prefs.getString(KEY_ACCESS, null)
        prefs.edit().remove(KEY_REFRESH).remove(KEY_ACCESS).remove(KEY_EXPIRY)
            .remove(KEY_PROFILE).apply()
        _signedIn.value = false
        _profile.value = null
        if (token != null) {
            // Tell Google to forget this TV (best effort).
            Thread {
                runCatching {
                    client.newCall(
                        Request.Builder().url("$BASE/o/oauth2/revoke?token=$token")
                            .post(ByteArray(0).toRequestBody()).build()
                    ).execute().close()
                }
            }.start()
        }
    }

    /** A valid access token, refreshed when needed; null when signed out. */
    suspend fun accessToken(): String? = refreshLock.withLock {
        val refresh = prefs.getString(KEY_REFRESH, null) ?: return@withLock null
        val access = prefs.getString(KEY_ACCESS, null)
        if (access != null && System.currentTimeMillis() < prefs.getLong(KEY_EXPIRY, 0) - 60_000) {
            return@withLock access
        }
        withContext(Dispatchers.IO) {
            val (clientId, secret) = clientIdentity()
            val json = postJson(
                "$BASE/o/oauth2/token",
                JSONObject()
                    .put("client_id", clientId)
                    .put("client_secret", secret)
                    .put("refresh_token", refresh)
                    .put("grant_type", "refresh_token"),
            )
            val token = json.optString("access_token")
            if (token.isEmpty()) {
                if (json.optString("error") == "invalid_grant") {
                    // Access removed from the Google account: back to signed out.
                    withContext(Dispatchers.Main) { signOut() }
                    return@withContext null
                }
                throw IOException("Impossible de renouveler la connexion à YouTube.")
            }
            prefs.edit()
                .putString(KEY_ACCESS, token)
                .putLong(KEY_EXPIRY, System.currentTimeMillis() + json.optLong("expires_in", 3600) * 1000)
                .apply()
            token
        }
    }

    /** Name and picture of the account, for the settings screen. */
    suspend fun refreshProfile() {
        val json = TvApi.call(client, this, "account/accounts_list", JSONObject()
            .put("accountReadMask", JSONObject().put("returnOwner", true).put("returnBrandAccounts", true)))
        val items = ArrayList<JSONObject>()
        TvParser.findAll(json, "accountItem", items)
        val item = items.firstOrNull { it.optBoolean("isSelected") } ?: items.firstOrNull() ?: return
        val profile = AccountProfile(
            name = TvParser.text(item.opt("accountName")).ifBlank { "Compte YouTube" },
            handle = TvParser.text(item.opt("channelHandle")).ifBlank { null }
                ?: TvParser.text(item.opt("accountByline")).ifBlank { null },
            avatar = TvParser.bestThumb(item.optJSONObject("accountPhoto")),
        )
        prefs.edit().putString(KEY_PROFILE, JSONObject()
            .put("name", profile.name).put("handle", profile.handle).put("avatar", profile.avatar)
            .toString()).apply()
        _profile.value = profile
    }

    private fun loadProfile(): AccountProfile? {
        val raw = prefs.getString(KEY_PROFILE, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            AccountProfile(o.getString("name"), o.optString("handle").ifBlank { null }, o.optString("avatar").ifBlank { null })
        }.getOrNull()
    }

    // ------------------------------------------------------------------ helpers

    private fun deviceId(): String = prefs.getString(KEY_DEVICE, null)
        ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_DEVICE, it).apply() }

    /** Client id and secret of YouTube's TV app, read from its web page (cached). */
    private fun clientIdentity(): Pair<String, String> {
        val id = prefs.getString(KEY_CLIENT_ID, null)
        val secret = prefs.getString(KEY_CLIENT_SECRET, null)
        if (id != null && secret != null) return id to secret

        val page = get("$BASE/tv", TV_PAGE_UA)
        val script = Regex("<script\\s+id=\"base-js\"\\s+src=\"([^\"]+)\"").find(page)?.groupValues?.get(1)
            ?: throw IOException("Impossible de préparer la connexion (page TV introuvable).")
        val js = get(if (script.startsWith("http")) script else "$BASE$script", TV_PAGE_UA)
        val match = Regex("clientId:\"([^\"]+)\",[^\"]*?:\"([^\"]+)\"").find(js)
            ?: throw IOException("Impossible de préparer la connexion (identifiant introuvable).")
        val (foundId, foundSecret) = match.destructured
        prefs.edit().putString(KEY_CLIENT_ID, foundId).putString(KEY_CLIENT_SECRET, foundSecret).apply()
        return foundId to foundSecret
    }

    private fun get(url: String, ua: String): String =
        client.newCall(
            Request.Builder().url(url)
                .header("User-Agent", ua)
                .header("Referer", "$BASE/tv")
                .header("Accept-Language", "en-US")
                .build()
        ).execute().use { r ->
            if (!r.isSuccessful) throw IOException("YouTube a répondu ${r.code}")
            r.body.string()
        }

    private fun postJson(url: String, body: JSONObject): JSONObject =
        client.newCall(
            Request.Builder().url(url)
                .post(body.toString().toRequestBody(JSON))
                .header("User-Agent", TvApi.USER_AGENT)
                .build()
        ).execute().use { r ->
            val text = r.body.string()
            runCatching { JSONObject(text) }.getOrElse { throw IOException("Réponse inattendue de Google (${r.code}).") }
        }

    companion object {
        private const val BASE = "https://www.youtube.com"
        private const val SCOPE = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content"
        private const val TV_PAGE_UA = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"
        private val JSON = "application/json".toMediaType()

        private const val KEY_REFRESH = "refresh_token"
        private const val KEY_ACCESS = "access_token"
        private const val KEY_EXPIRY = "access_expiry"
        private const val KEY_PROFILE = "profile"
        private const val KEY_DEVICE = "device_id"
        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_CLIENT_SECRET = "client_secret"
    }
}

// ====================================================================== TV interface

/** A playlist shown on YouTube's TV pages ("VL…" id). */
data class PlaylistItem(
    val browseId: String,
    val title: String,
    val thumbnail: String?,
    val countText: String?,
    val channelName: String?,
)

/** One row of a TV page. */
data class TvShelf(
    val title: String,
    val videos: List<VideoItem>,
    val channels: List<ChannelItem>,
    val playlists: List<PlaylistItem>,
    val continuation: String?,
) {
    val isEmpty: Boolean get() = videos.isEmpty() && channels.isEmpty() && playlists.isEmpty()
}

data class TvPage(
    val shelves: List<TvShelf>,
    /** Channels of the left column (subscriptions page). */
    val navChannels: List<ChannelItem>,
    val continuation: String?,
    /** YouTube's message when it asks to sign in. */
    val needsSignIn: Boolean,
)

/** Requests to YouTube's TV interface, signed in with [YouTubeAccount]. */
class TvApi(private val client: OkHttpClient, private val account: YouTubeAccount) {

    suspend fun browse(browseId: String, params: String? = null): TvPage {
        val body = JSONObject().put("browseId", browseId)
        if (params != null) body.put("params", params)
        return TvParser.page(call(client, account, "browse", body))
    }

    suspend fun more(continuation: String): TvPage =
        TvParser.page(call(client, account, "browse", JSONObject().put("continuation", continuation)))

    suspend fun subscribe(channelId: String, on: Boolean) {
        call(client, account, if (on) "subscription/subscribe" else "subscription/unsubscribe",
            JSONObject().put("channelIds", JSONArray().put(channelId)))
    }

    suspend fun like(videoId: String, on: Boolean) {
        call(client, account, if (on) "like/like" else "like/removelike",
            JSONObject().put("target", JSONObject().put("videoId", videoId)))
    }

    suspend fun watchLater(videoId: String, add: Boolean) {
        val action = if (add) {
            JSONObject().put("addedVideoId", videoId).put("action", "ACTION_ADD_VIDEO")
        } else {
            JSONObject().put("removedVideoId", videoId).put("action", "ACTION_REMOVE_VIDEO_BY_VIDEO_ID")
        }
        call(client, account, "browse/edit_playlist",
            JSONObject().put("playlistId", "WL").put("actions", JSONArray().put(action)))
    }

    /** Is this video liked / channel subscribed on the account? Read from the "next" page. */
    suspend fun videoState(videoId: String): Pair<Boolean?, Boolean?> {
        val json = call(client, account, "next", JSONObject().put("videoId", videoId))
        val likes = ArrayList<JSONObject>()
        TvParser.findAll(json, "likeButtonRenderer", likes)
        val liked = likes.firstOrNull()?.let { it.optString("likeStatus") == "LIKE" }
        val subs = ArrayList<JSONObject>()
        TvParser.findAll(json, "subscribeButtonRenderer", subs)
        val subscribed = subs.firstOrNull()?.takeIf { it.has("subscribed") }?.optBoolean("subscribed")
        return liked to subscribed
    }

    /**
     * Adds the video to the account's YouTube history, the way the TV app does: it asks the TV
     * player for its statistics links and calls them.
     */
    suspend fun reportWatched(videoId: String, positionSec: Double, lengthSec: Double) {
        // Without the player's "signature timestamp" YouTube answers "the page must be reloaded".
        val sts = withContext(Dispatchers.IO) {
            runCatching {
                org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
                    .getSignatureTimestamp(videoId)
            }.getOrNull()
        }
        val body = JSONObject().put("videoId", videoId)
        if (sts != null) {
            body.put("playbackContext", JSONObject().put("contentPlaybackContext",
                JSONObject().put("signatureTimestamp", sts)))
        }
        val player = call(client, account, "player", body)
        val tracking = player.optJSONObject("playbackTracking") ?: return
        val cpn = randomCpn()
        val playback = tracking.optJSONObject("videostatsPlaybackUrl")?.optString("baseUrl")
        val watchtime = tracking.optJSONObject("videostatsWatchtimeUrl")?.optString("baseUrl")
        val common = "&cpn=$cpn&ver=2&cmt=${"%.3f".format(java.util.Locale.US, positionSec)}" +
            "&el=detailpage&len=${"%.3f".format(java.util.Locale.US, lengthSec)}"
        val token = account.accessToken() ?: return
        withContext(Dispatchers.IO) {
            listOfNotNull(
                playback?.let { "$it$common" },
                watchtime?.let { "$it$common&st=0&et=${"%.3f".format(java.util.Locale.US, positionSec)}&state=playing" },
            ).forEach { url ->
                runCatching {
                    client.newCall(
                        Request.Builder().url(url)
                            .header("Authorization", "Bearer $token")
                            .header("User-Agent", USER_AGENT)
                            .build()
                    ).execute().close()
                }
            }
        }
    }

    private fun randomCpn(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        return (1..16).map { chars.random() }.joinToString("")
    }

    companion object {
        const val CLIENT_NAME = "TVHTML5"
        const val CLIENT_VERSION = "7.20260901.15.00"
        const val USER_AGENT = "Mozilla/5.0 (Linux armeabi-v7a; Android 7.1.2; Fire OS 6.0) " +
            "Cobalt/22.lts.3.306369-gold (unlike Gecko) v8/8.8.278.8-jit gles Starboard/13, " +
            "Amazon_ATV_mediatek8695_2019/NS6294 (Amazon, AFTMM, Wireless) com.amazon.firetv.youtube/22.3.r2.v66.0"
        private val JSON = "application/json".toMediaType()

        @Volatile
        var country: String = "FR"

        /** POST to youtubei/v1/[endpoint] as YouTube's TV app, with the account's token. */
        suspend fun call(client: OkHttpClient, account: YouTubeAccount, endpoint: String, body: JSONObject): JSONObject {
            val token = account.accessToken() ?: throw NotSignedInException()
            return withContext(Dispatchers.IO) {
                body.put("context", context())
                val request = Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/$endpoint?prettyPrint=false")
                    .post(body.toString().toRequestBody(JSON))
                    .header("Authorization", "Bearer $token")
                    .header("User-Agent", USER_AGENT)
                    .header("X-Youtube-Client-Name", "7")
                    .header("X-Youtube-Client-Version", CLIENT_VERSION)
                    .header("Origin", "https://www.youtube.com")
                    .header("Referer", "https://www.youtube.com/tv")
                    .build()
                client.newCall(request).execute().use { r ->
                    val text = r.body.string()
                    if (r.code == 401) throw IOException("Connexion YouTube expirée. Reconnecte-toi dans les réglages.")
                    if (!r.isSuccessful) throw IOException("YouTube a répondu ${r.code}")
                    JSONObject(text)
                }
            }
        }

        private fun context(): JSONObject = JSONObject()
            .put("client", JSONObject()
                .put("clientName", CLIENT_NAME)
                .put("clientVersion", CLIENT_VERSION)
                .put("clientScreen", "WATCH")
                .put("userAgent", USER_AGENT)
                .put("browserName", "Cobalt")
                .put("browserVersion", "22.lts.3.306369-gold")
                .put("tvAppInfo", JSONObject().put("appQuality", "TV_APP_QUALITY_FULL_ANIMATION").put("zylonLeftNav", true))
                .put("webpSupport", false)
                .put("animatedWebpSupport", true)
                .put("hl", "fr")
                .put("gl", country)
                .put("acceptLanguage", "fr")
                .put("acceptRegion", country)
                .put("utcOffsetMinutes", java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000))
            .put("user", JSONObject().put("enableSafetyMode", false))
    }
}

class NotSignedInException : IOException("Connecte ton compte YouTube dans les réglages.")

// ====================================================================== parsing

/** Reads YouTube's TV pages (shelves of "tiles"). Defensive: unknown parts are skipped. */
object TvParser {

    fun page(root: JSONObject): TvPage {
        val shelves = ArrayList<TvShelf>()
        val loose = ArrayList<JSONObject>()
        collect(root.opt("contents"), shelves, loose)
        collect(root.opt("continuationContents"), shelves, loose)
        collect(root.opt("onResponseReceivedActions"), shelves, loose)
        if (loose.isNotEmpty()) {
            shelves.add(0, shelfOf("", loose, looseContinuation(root)))
        }
        val tabs = ArrayList<JSONObject>()
        findAll(root.opt("contents"), "tabRenderer", tabs)
        val navChannels = tabs.mapNotNull { tab ->
            val id = tab.optJSONObject("endpoint")?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
            if (!id.startsWith("UC")) return@mapNotNull null
            ChannelItem(
                url = "https://www.youtube.com/channel/$id",
                name = text(tab.opt("title")),
                avatar = bestThumb(tab.optJSONObject("thumbnail")),
            )
        }.distinctBy { it.url }
        val needsSignIn = root.toString().let { it.contains("\"signInEndpoint\"") && shelves.all { s -> s.isEmpty } }
        return TvPage(shelves.filterNot { it.isEmpty }, navChannels, pageContinuation(root), needsSignIn)
    }

    // ---------------------------------------------------------------- walk

    private fun collect(node: Any?, shelves: MutableList<TvShelf>, loose: MutableList<JSONObject>) {
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), shelves, loose)
            is JSONObject -> {
                node.optJSONObject("shelfRenderer")?.let { shelf ->
                    val tiles = ArrayList<JSONObject>()
                    findAll(shelf.opt("content"), "tileRenderer", tiles)
                    val title = text(shelf.optJSONObject("headerRenderer")?.optJSONObject("shelfHeaderRenderer")
                        ?.optJSONObject("avatarLockup")?.optJSONObject("avatarLockupRenderer")?.opt("title"))
                        .ifBlank { text(shelf.opt("title")) }
                        .ifBlank { text(firstText(shelf.optJSONObject("headerRenderer"))) }
                    shelves += shelfOf(title, tiles, continuationIn(shelf.opt("content")))
                    return
                }
                node.optJSONObject("gridRenderer")?.let { grid ->
                    val tiles = ArrayList<JSONObject>()
                    findAll(grid.opt("items"), "tileRenderer", tiles)
                    shelves += shelfOf(text(firstText(grid.optJSONObject("header"))), tiles, continuationOf(grid))
                    return
                }
                node.optJSONObject("tileRenderer")?.let { loose += it; return }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "topbar" || k == "onLongPressCommand" || k == "frameworkUpdates") continue
                    collect(node.opt(k), shelves, loose)
                }
            }
        }
    }

    private fun shelfOf(title: String, tiles: List<JSONObject>, continuation: String?): TvShelf {
        val videos = ArrayList<VideoItem>()
        val channels = ArrayList<ChannelItem>()
        val playlists = ArrayList<PlaylistItem>()
        tiles.forEach { t ->
            when (val item = tile(t)) {
                is VideoItem -> videos += item
                is ChannelItem -> channels += item
                is PlaylistItem -> playlists += item
            }
        }
        return TvShelf(title, videos.distinctBy { it.id }, channels, playlists, continuation)
    }

    private fun continuationIn(node: Any?): String? {
        val lists = ArrayList<JSONObject>()
        findAll(node, "horizontalListRenderer", lists)
        findAll(node, "verticalListRenderer", lists)
        return lists.firstNotNullOfOrNull { continuationOf(it) }
    }

    private fun continuationOf(container: JSONObject?): String? {
        val arr = container?.optJSONArray("continuations") ?: return null
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val token = c.optJSONObject("nextContinuationData")?.optString("continuation")
                ?: c.optJSONObject("reloadContinuationData")?.optString("continuation")
            if (!token.isNullOrEmpty()) return token
        }
        return null
    }

    /** The token to get more rows of the page. */
    private fun pageContinuation(root: JSONObject): String? {
        val lists = ArrayList<JSONObject>()
        findAll(root.opt("contents"), "sectionListRenderer", lists)
        root.optJSONObject("continuationContents")?.optJSONObject("sectionListContinuation")?.let { lists += it }
        return lists.firstNotNullOfOrNull { continuationOf(it) }
    }

    /** Continuation of a page whose tiles are not in a shelf (continuation of one list or grid). */
    private fun looseContinuation(root: JSONObject): String? {
        val cc = root.optJSONObject("continuationContents") ?: return null
        val keys = cc.keys()
        while (keys.hasNext()) {
            val token = continuationOf(cc.optJSONObject(keys.next()))
            if (token != null) return token
        }
        return null
    }

    // ---------------------------------------------------------------- tiles

    fun tile(t: JSONObject): Any? {
        val type = t.optString("contentType")
        val md = t.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")
        val title = text(md?.opt("title"))
        val header = t.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")
        val thumb = bestThumb(header?.optJSONObject("thumbnail"))
        val select = t.optJSONObject("onSelectCommand")
        val browseId = select?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
        val lines = lines(md)

        if (type == "TILE_CONTENT_TYPE_CHANNEL" || (browseId.startsWith("UC") && type != "TILE_CONTENT_TYPE_VIDEO")) {
            if (browseId.isEmpty()) return null
            return ChannelItem("https://www.youtube.com/channel/$browseId", title, thumb)
        }
        if (type == "TILE_CONTENT_TYPE_PLAYLIST" || browseId.startsWith("VL")) {
            if (browseId.isEmpty()) return null
            val count = overlays(header).firstNotNullOfOrNull { (k, o) ->
                if (k == "thumbnailOverlayTimeStatusRenderer") text(o.opt("text")) else null
            }
            return PlaylistItem(browseId, title, thumb, count, lines.firstOrNull()?.firstOrNull())
        }
        val videoId = select?.optJSONObject("watchEndpoint")?.optString("videoId")?.ifEmpty { null }
            ?: select?.optJSONObject("reelWatchEndpoint")?.optString("videoId")?.ifEmpty { null }
            ?: t.optString("contentId").ifEmpty { null }
            ?: return null
        if (title.isBlank()) return null

        // Channel: "Name • @handle" in the long-press menu, or a channel link in the tile.
        val menuSubtitle = text(t.optJSONObject("onLongPressCommand")?.optJSONObject("showMenuCommand")?.opt("subtitle"))
        val handle = menuSubtitle.substringAfter("@", "").substringBefore(" ").trim().ifEmpty { null }
        val channelName = menuSubtitle.substringBefore(" • ").trim().ifEmpty { null }
            ?: lines.firstOrNull()?.firstOrNull().orEmpty()
        val channelId = Regex("\"browseId\":\"(UC[A-Za-z0-9_-]{20,})\"").find(t.toString())?.groupValues?.get(1)
        val channelUrl = when {
            channelId != null -> "https://www.youtube.com/channel/$channelId"
            handle != null -> "https://www.youtube.com/@$handle"
            else -> ""
        }

        var duration = -1L
        var live = false
        overlays(header).forEach { (k, o) ->
            if (k == "thumbnailOverlayTimeStatusRenderer") {
                if (o.optString("style") == "LIVE") live = true
                else duration = parseDuration(text(o.opt("text")))
            }
        }
        // Views and date: everything on the lines except the channel name.
        val meta = lines.flatten().filter { it != channelName }
            .map { if (Regex("^[\\d.,]+\\s?(k|M|Md|B)?$").matches(it)) "$it vues" else it }
            .joinToString(" · ").ifBlank { null }
        if (meta?.contains("direct", ignoreCase = true) == true) live = true

        return VideoItem(
            url = "https://www.youtube.com/watch?v=$videoId",
            id = videoId,
            title = title,
            channelName = channelName,
            channelUrl = channelUrl,
            thumbnail = thumb ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            durationSec = duration,
            uploadedText = meta,
            isLive = live,
            isShort = type == "TILE_CONTENT_TYPE_SHORTS",
        )
    }

    private fun lines(md: JSONObject?): List<List<String>> {
        val arr = md?.optJSONArray("lines") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val items = arr.optJSONObject(i)?.optJSONObject("lineRenderer")?.optJSONArray("items") ?: return@mapNotNull null
            (0 until items.length()).mapNotNull { j ->
                text(items.optJSONObject(j)?.optJSONObject("lineItemRenderer")?.opt("text"))
                    .replace('\u00A0', ' ').trim().ifBlank { null }
            }.takeIf { it.isNotEmpty() }
        }
    }

    private fun overlays(header: JSONObject?): List<Pair<String, JSONObject>> {
        val arr = header?.optJSONArray("thumbnailOverlays") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val k = o.keys().asSequence().firstOrNull() ?: return@mapNotNull null
            o.optJSONObject(k)?.let { k to it }
        }
    }

    private fun parseDuration(s: String): Long {
        val parts = s.trim().split(':').mapNotNull { it.trim().toLongOrNull() }
        if (parts.isEmpty() || parts.size != s.trim().split(':').size) return -1
        return parts.fold(0L) { acc, p -> acc * 60 + p }
    }

    // ---------------------------------------------------------------- small helpers

    fun text(o: Any?): String = when (o) {
        is JSONObject -> o.optString("simpleText").ifEmpty {
            val runs = o.optJSONArray("runs") ?: return@ifEmpty o.optString("content")
            (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
        }
        is String -> o
        else -> ""
    }

    /** First "title"/"text" found in a header, whatever its renderer. */
    private fun firstText(o: JSONObject?): Any? {
        if (o == null) return null
        o.opt("title")?.let { return it }
        o.opt("text")?.let { return it }
        val keys = o.keys()
        while (keys.hasNext()) {
            val v = o.opt(keys.next())
            if (v is JSONObject) firstText(v)?.let { return it }
        }
        return null
    }

    fun bestThumb(o: JSONObject?): String? {
        val arr = o?.optJSONArray("thumbnails") ?: return null
        var best: JSONObject? = null
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            if (best == null || t.optInt("width") > best.optInt("width")) best = t
        }
        val url = best?.optString("url")?.ifEmpty { null } ?: return null
        return if (url.startsWith("//")) "https:$url" else url
    }

    fun findAll(node: Any?, key: String, out: MutableList<JSONObject>) {
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) findAll(node.opt(i), key, out)
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (k == key && v is JSONObject) out += v else findAll(v, key, out)
                }
            }
        }
    }
}

// ====================================================================== library ↔ account

/** Sends what the user does in NaoTube to the YouTube account (when signed in). */
class AccountSync(private val account: YouTubeAccount, private val tv: TvApi) : LibraryStore.RemoteLibrary {

    override fun subscriptionChanged(channel: ChannelItem, subscribed: Boolean) {
        val id = channelId(channel.url) ?: return
        launch { tv.subscribe(id, subscribed) }
    }

    override fun watchLaterChanged(video: VideoItem, added: Boolean) {
        launch { tv.watchLater(video.id, added) }
    }

    private fun launch(block: suspend () -> Unit) {
        if (!account.signedIn.value) return
        scope.launch { runCatching { block() } }
    }

    companion object {
        private val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
        )

        fun channelId(url: String): String? =
            Regex("/channel/(UC[A-Za-z0-9_-]{20,})").find(url)?.groupValues?.get(1)

        /** Copies the account's subscriptions into NaoTube's list (adds, never removes). */
        fun importSubscriptions(app: com.naotube.tv.NaoTubeApp) {
            scope.launch {
                runCatching {
                    val page = app.tv.browse("FEsubscriptions")
                    val channels = page.navChannels + page.shelves.flatMap { it.channels }
                    app.library.mergeSubscriptions(channels.distinctBy { it.url })
                }
                runCatching { app.account.refreshProfile() }
            }
        }

        /** Adds a watched video to the account's YouTube history. */
        fun watched(app: com.naotube.tv.NaoTubeApp, video: VideoItem, positionMs: Long, durationMs: Long) {
            if (!app.account.signedIn.value || video.id.isEmpty() || positionMs < 5_000) return
            scope.launch {
                runCatching { app.tv.reportWatched(video.id, positionMs / 1000.0, durationMs.coerceAtLeast(positionMs) / 1000.0) }
            }
        }
    }
}
