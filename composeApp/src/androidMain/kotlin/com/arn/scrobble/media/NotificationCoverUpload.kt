package com.arn.scrobble.media

import android.Manifest
import android.app.Notification
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import co.touchlab.kermit.Logger
import com.arn.scrobble.utils.AndroidStuff
import com.arn.scrobble.utils.PlatformStuff
import com.arn.scrobble.utils.Stuff
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Uploads cover art extracted from media notifications to litterbox
 * (litterbox.catbox.moe, files expire after 72h), so it can be used as the
 * Discord Rich Presence large image. Discord only accepts URLs or app asset
 * keys, not raw bitmaps, and a public https url works on every device that
 * views the profile - no local http server needed.
 *
 * Uploads are cached per track hash and throttled; on failure (e.g. rate
 * limit) we back off and let the Last.fm art fallback take over instead.
 */
object NotificationCoverUpload {
    private const val TAG = "NotificationCoverUpload"
    private const val METADATA_KEY_ALBUM_ID = "android.media.metadata.ALBUM_ID"
    private const val MAX_DIMENSION = 1024
    private const val MIN_UPLOAD_INTERVAL_MS = 10_000L
    private const val FAILURE_BACKOFF_MS = 60_000L

    private enum class ApiStyle { CATBOX, ZERO_X0, JSON_FILES, RAW_PUT, CUSTOM, IMGUR, GITHUB }

    private data class Host(val url: String, val style: ApiStyle, val timeParam: String?, val authToken: String = "")

    // tried in order; hosts serving proper image/* content types first.
    // tmpfiles.org serves application/octet-stream and files expire after 60min,
    // so it is only a last resort (Discord's media proxy and Coil reject octet-stream)
    private val UPLOAD_HOSTS = listOf(
        // catbox first: permanent, reliable, serves image/jpeg.
        // note: catbox's anonymous upload endpoint is /user/api.php
        // (resources/internals/api.php 404s), files land on files.catbox.moe
        Host("https://catbox.moe/user/api.php", ApiStyle.CATBOX, null),
        // litterbox (72h temp) as privacy-friendlier alternative when up
        Host("https://litterbox.catbox.moe/resources/internals/api.php", ApiStyle.CATBOX, "72h"),
        Host("https://0x0.at/", ApiStyle.ZERO_X0, null),
        Host("https://uguu.se/api.php", ApiStyle.JSON_FILES, null),
        Host("https://bashupload.com/", ApiStyle.RAW_PUT, null),
        Host("https://tmpfiles.org/api/v1/upload", ApiStyle.JSON_FILES, null),
    )

    // some hosts reject the default okhttp user agent or mobile UAs
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // hash -> (url, maxDimension of the uploaded bitmap), so a bigger cover
    // found later (e.g. full-size ALBUM_ART instead of the small notification
    // icon) replaces the previous upload
    private val urlCache = ConcurrentHashMap<String, Pair<String, Int>>()

    private val uploadMutex = Mutex()

    @Volatile
    private var lastUploadMs = 0L

    @Volatile
    private var lastFailureMs = 0L

    /** Extracts the cover bitmap from a (media) notification, if present. */
    fun extractBitmap(notification: Notification): Bitmap? {
        // modern API first: large icon (may be Icon or Bitmap)
        notification.getLargeIcon()?.let { icon ->
            when (val d = icon.loadDrawable(AndroidStuff.applicationContext)) {
                is BitmapDrawable -> d.bitmap?.takeIf { it.width > 0 && it.height > 0 }?.let { return it }
                else -> iconToBitmap(icon)?.let { return it }
            }
        }
        val extras = notification.extras ?: return null
        return extractBitmapFromExtras(extras)
    }

    private fun extractBitmapFromExtras(extras: Bundle): Bitmap? {
        @Suppress("DEPRECATION")
        for (key in listOf(Notification.EXTRA_LARGE_ICON, Notification.EXTRA_PICTURE)) {
            // on Android 13+ the large icon may be an Icon instead of a Bitmap
            val value = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                extras.getParcelable(key, Any::class.java)
            else
                @Suppress("DEPRECATION") extras.getParcelable(key)
            when (value) {
                is Bitmap -> if (value.width > 0 && value.height > 0) return value
                is Icon -> iconToBitmap(value)?.let { return it }
            }
        }
        return null
    }

    /**
     * Fallback: cover bitmap from the media session metadata itself.
     * Returns the largest available candidate - the embedded ALBUM_ART bitmap
     * is usually full-size for local files, while the notification large icon
     * is often downsampled; MediaStore album art (via ALBUM_ID) can be even
     * bigger.
     */
    fun extractBitmapFromMetadata(metadata: MediaMetadata): Bitmap? {
        val candidates = mutableListOf<Bitmap>()
        metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)?.let(candidates::add)
        metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)?.let(candidates::add)
        metadata.description?.iconBitmap?.let(candidates::add)

        // METADATA_KEY_ALBUM_ID is a hidden constant; the key string is stable
        val albumId = metadata.getLong(METADATA_KEY_ALBUM_ID)
        if (albumId > 0)
            albumArtFromMediaStore(albumId)?.let(candidates::add)

        return candidates
            .filter { it.width > 0 && it.height > 0 }
            .maxByOrNull { maxOf(it.width, it.height) }
    }

    /**
     * Reads the cover EMBEDDED IN THE AUDIO FILE itself (per-file art, e.g. each
     * ripped track having its own picture), via MediaStore + MediaMetadataRetriever.
     * Needs READ_MEDIA_AUDIO (API 33+) / READ_EXTERNAL_STORAGE (<=32).
     * Returns null without the permission or when the file has no embedded art.
     */
    fun extractBitmapFromMediaFile(title: String, artist: String, album: String?): Bitmap? = runCatching {
        val context = AndroidStuff.applicationContext
        val perm = if (Build.VERSION.SDK_INT >= 33)
            Manifest.permission.READ_MEDIA_AUDIO
        else
            Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED)
            return null

        val args = mutableListOf(title.trim(), artist.trim())
        var selection =
            "${MediaStore.Audio.Media.TITLE} = ? AND ${MediaStore.Audio.Media.ARTIST} = ?"
        album?.trim()?.takeIf { it.isNotEmpty() }?.let {
            selection += " AND ${MediaStore.Audio.Media.ALBUM} = ?"
            args.add(it)
        }

        val cursor = context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media.DATA),
            selection,
            args.toTypedArray(),
            null
        ) ?: return null

        cursor.use {
            if (!it.moveToFirst()) return null
            val path = it.getString(0) ?: return null
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(path)
                val pic = retriever.getEmbeddedPicture() ?: return null
                BitmapFactory.decodeByteArray(pic, 0, pic.size)
            } finally {
                retriever.close()
            }
        }
    }.getOrNull()

    private fun albumArtFromMediaStore(albumId: Long): Bitmap? = runCatching {
        val uri = Uri.withAppendedPath(
            MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI,
            albumId.toString()
        )
        AndroidStuff.applicationContext.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input)
        }
    }.getOrNull()

    private fun iconToBitmap(icon: Icon): Bitmap? = runCatching {
        val drawable = icon.loadDrawable(AndroidStuff.applicationContext) ?: return null
        if (drawable.intrinsicWidth <= 0 || drawable.intrinsicHeight <= 0) return null
        val bmp = Bitmap.createBitmap(
            drawable.intrinsicWidth,
            drawable.intrinsicHeight,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        bmp
    }.getOrNull()

    // persisted across restarts: content-hash -> public url (catbox etc. are permanent).
    // local fallback urls are intentionally NOT persisted (server restarts with the app)
    private val persistentCacheFile: File
        get() = PlatformStuff.cacheDir.resolve("cover-upload-cache.json")

    private val persistentCache: MutableMap<String, String> by lazy {
        runCatching {
            val f = persistentCacheFile
            if (!f.exists()) mutableMapOf()
            else Stuff.myJson.parseToJsonElement(f.readText()).jsonObject
                .mapValues { it.value.jsonPrimitive.content }
                .toMutableMap()
        }.getOrDefault(mutableMapOf())
    }

    /** remembers artist+track -> cover url in the persistent cache (key prefix "track:") */
    private fun rememberTrackUrl(trackKey: String?, url: String) {
        if (trackKey.isNullOrEmpty() || !url.startsWith("https://")) return
        if (persistentCache["track:$trackKey"] == url) return
        persistentCache["track:$trackKey"] = url
        savePersistentCache()
    }

    private fun savePersistentCache() = runCatching {
        if (persistentCache.size > 1000) {
            // drop oldest half
            persistentCache.entries.take(persistentCache.size / 2).forEach { persistentCache.remove(it.key) }
        }
        val obj = buildJsonObject {
            persistentCache.forEach { (k, v) -> put(k, v) }
        }
        persistentCacheFile.writeText(Stuff.myJson.encodeToString(JsonObject.serializer(), obj))
    }

    /**
     * Uploads [bitmap] and returns the resulting url, or a cached one.
     * Dedupe happens by CONTENT hash (identical image = one upload, ever),
     * while [key] (per track) only tracks the best resolution seen for it.
     * Returns null if the upload failed / was throttled.
     */
    suspend fun uploadCover(
        bitmap: Bitmap,
        key: String,
        isRetry: Boolean = false,
        trackKey: String? = null,
    ): String? {
        val maxDim = maxOf(bitmap.width, bitmap.height)

        // same-or-bigger cover already known for this track (memory)
        urlCache[key]?.let { (url, dim) ->
            if (maxDim <= dim) return url
        }

        // serialize uploads: throttle check+set and the cache fill must be atomic,
        // otherwise two tracks starting together both upload
        var throttledForMs = 0L
        val result = uploadMutex.withLock {
            // re-check under the lock (another coroutine may have filled it)
            urlCache[key]?.let { (url, dim) ->
                if (maxDim <= dim) return@withLock url
            }

            // compute content hash first: cache hits must NEVER be blocked by the
            // upload throttle/backoff below
            val scaled = scaleDown(bitmap)
            // keep alpha as PNG (Discord renders PNG transparency fine on the card);
            // only flatten to JPEG when there is no alpha channel.
            // (blank/transparent placeholders were already filtered by the callers)
            val usePng = scaled.hasAlpha()
            val format = if (usePng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val bytes = ByteArrayOutputStream().also {
                if (!scaled.compress(format, 90, it)) return@withLock null
            }.toByteArray()
            val fileExt = if (usePng) "png" else "jpg"

            // content-hash of the (scaled) image: identical images share one upload,
            // no matter which track/album they came from (memory + persisted)
            val fileKey = MessageDigest.getInstance("MD5").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            val contentKey = "content:$fileKey"

            urlCache[contentKey]?.let { (url, _) ->
                Logger.d(tag = TAG) { "cover content $fileKey already uploaded, reusing: $url" }
                urlCache[key] = url to maxDim
                rememberTrackUrl(trackKey, url)
                return@withLock url
            }
            persistentCache[contentKey]?.let { url ->
                if (url.startsWith("https://")) {
                    urlCache[contentKey] = url to maxDim
                    urlCache[key] = url to maxDim
                    rememberTrackUrl(trackKey, url)
                    Logger.d(tag = TAG) { "cover content $fileKey reused from persistent cache: $url" }
                    return@withLock url
                }
            }

            // throttle only real uploads
            val now = System.currentTimeMillis()
            throttledForMs = maxOf(
                FAILURE_BACKOFF_MS - (now - lastFailureMs),
                MIN_UPLOAD_INTERVAL_MS - (now - lastUploadMs),
                0L
            )
            if (throttledForMs > 0) return@withLock null
            lastUploadMs = now

            withContext(Dispatchers.IO) {
            // user-configured custom host (zipline-compatible) goes first
            val prefs = PlatformStuff.mainPrefs.data.first()
            val customUrl = prefs.customCoverUploadUrl.trim().trimEnd('/')
            if (customUrl.isNotEmpty()) {
                // imgur has its own api shape: POST /3/image, Client-ID header, data.link response
                val isImgur = customUrl.contains("imgur")
                // github: custom url is the repo page (https://github.com/<owner>/<repo>),
                // upload via the Contents API (PUT .../contents/<file>, Bearer PAT)
                val isGithub = customUrl.contains("github.com")
                val githubApiBase = if (isGithub) {
                    val path = customUrl.substringAfter("github.com/").trimEnd('/').removeSuffix(".git")
                    "https://api.github.com/repos/$path/contents/"
                } else null
                val customHost = Host(
                    when {
                        isImgur -> "https://api.imgur.com/3/image"
                        isGithub -> githubApiBase!!
                        else -> "$customUrl/api/upload"
                    },
                    when {
                        isImgur -> ApiStyle.IMGUR
                        isGithub -> ApiStyle.GITHUB
                        else -> ApiStyle.CUSTOM
                    },
                    null,
                    prefs.customCoverUploadToken.trim()
                )
                val uploaded = tryUpload(customHost, bytes, "cover_$fileKey.$fileExt", "image/$fileExt")
                if (uploaded != null && (isKnownImageHost(uploaded) || isImageUrl(uploaded))) {
                    warmUrl(uploaded) // CDN propagation: only hand out urls that already answer 200 image/*
                    urlCache[key] = uploaded to maxDim
                    urlCache[contentKey] = uploaded to maxDim
                    if (uploaded.startsWith("https://")) {
                        persistentCache[contentKey] = uploaded
                        rememberTrackUrl(trackKey, uploaded)
                        savePersistentCache()
                    }
                    Logger.d(tag = TAG) { "uploaded cover for $key (${maxDim}px) via custom host $customUrl: $uploaded" }
                    return@withContext uploaded
                }
                Logger.w(tag = TAG) { "custom cover host $customUrl failed, falling back to public hosts" }
            }

            for (host in UPLOAD_HOSTS) {
                val uploaded = tryUpload(host, bytes, "cover_$fileKey.$fileExt", "image/$fileExt") ?: continue
                // Discord's media proxy and Coil only accept real image content
                // types. Known image hosts are trusted without a probe (CDNs like
                // Cloudflare answer okhttp probes with challenge pages, not images);
                // unknown hosts must verify image/*.
                if (!isKnownImageHost(uploaded) && !isImageUrl(uploaded)) {
                    Logger.w(tag = TAG) { "${host.url} returned non-image content for $uploaded, skipping" }
                    continue
                }
                warmUrl(uploaded)
                urlCache[key] = uploaded to maxDim
                urlCache[contentKey] = uploaded to maxDim
                if (uploaded.startsWith("https://")) {
                    persistentCache[contentKey] = uploaded
                    rememberTrackUrl(trackKey, uploaded)
                    savePersistentCache()
                }
                Logger.d(tag = TAG) { "uploaded cover for $key (${maxDim}px) via ${host.url}: $uploaded" }
                return@withContext uploaded
            }

            // last resort: serve the cover from this device over http.
            // works for the phone itself and devices on the same wifi;
            // (public hosts above are preferred so friends see it too)
            val local = saveLocalCover(scaled, fileKey)
            if (local != null) {
                urlCache[key] = local to maxDim
                urlCache[contentKey] = local to maxDim
                Logger.d(tag = TAG) { "serving cover for $key (${maxDim}px) locally: $local" }
                return@withContext local
            }

            lastFailureMs = System.currentTimeMillis()
            Logger.w(tag = TAG) { "all upload hosts failed for cover $key (${maxDim}px)" }
            null
            }
        }

        // was throttled: wait out the remaining time once, then retry, so a
        // track never ends up without its cover just because another upload
        // happened moments ago
        if (result == null && throttledForMs > 0 && !isRetry) {
            delay(throttledForMs)
            return uploadCover(bitmap, key, isRetry = true)
        }
        return result
    }

    // ---------------------------------------------------------------- local fallback server

    private const val LOCAL_PORT = 29417

    private val coversDir: File
        get() = PlatformStuff.cacheDir.resolve("notification-covers").apply { mkdirs() }

    @Volatile
    private var localServer: CoverServer? = null

    private fun lanIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.asSequence()
            ?.flatMap { it.inetAddresses.asSequence() }
            ?.firstOrNull { addr ->
                !addr.isLoopbackAddress &&
                        !addr.isLinkLocalAddress &&
                        addr.hostAddress?.contains(':') == false &&
                        (addr.isSiteLocalAddress || addr.hostAddress?.startsWith("10.") == true)
            }
            ?.hostAddress
    }.getOrNull()

    private fun startLocalServer(): CoverServer? {
        localServer?.takeIf { it.wasStarted() }?.let { return it }
        return synchronized(this) {
            localServer?.takeIf { it.wasStarted() }?.let { return it }
            val host = lanIp() ?: "127.0.0.1"
            try {
                CoverServer(host, LOCAL_PORT, coversDir).also {
                    it.start()
                    localServer = it
                }
            } catch (e: Exception) {
                try {
                    CoverServer(host, 0, coversDir).also {
                        it.start()
                        localServer = it
                    }
                } catch (e2: Exception) {
                    Logger.w(throwable = e2, tag = TAG) { "local cover server failed to start" }
                    null
                }
            }
        }
    }

    private fun saveLocalCover(bitmap: Bitmap, key: String): String? {
        val server = startLocalServer() ?: return null
        val safeKey = key.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val file = File(coversDir, "$safeKey.jpg")
        return try {
            // tidy up: drop covers older than a day, cap the cache size
            val dayAgo = System.currentTimeMillis() - 24 * 3600_000L
            coversDir.listFiles()?.forEach { old ->
                if (old.lastModified() < dayAgo || coversDir.listFiles()?.size ?: 0 > 200)
                    old.delete()
            }
            if (urlCache.size > 500) urlCache.clear()
            file.outputStream().use { out ->
                if (!flattenAlpha(bitmap).compress(Bitmap.CompressFormat.JPEG, 90, out)) return null
            }
            "http://${server.hostname}:${server.listeningPort}/cover/$safeKey.jpg"
        } catch (e: Exception) {
            Logger.w(throwable = e, tag = TAG) { "failed to save local cover" }
            null
        }
    }

    private class CoverServer(hostname: String, port: Int, private val dir: File) :
        NanoHTTPD(hostname, port) {

        override fun serve(session: IHTTPSession): Response {
            fun notFound() = newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not found")

            val path = session.uri ?: return notFound()
            if (!path.startsWith("/cover/")) return notFound()

            val name = path.removePrefix("/cover/").substringBefore('?')
            if (name.contains("..") || name.contains('/')) return notFound()

            val file = File(dir, name)
            if (!file.canonicalPath.startsWith(dir.canonicalPath) || !file.isFile)
                return notFound()

            return newFixedLengthResponse(Response.Status.OK, "image/jpeg", file.inputStream(), file.length())
        }
    }

    private val KNOWN_IMAGE_HOSTS = listOf(
        "files.catbox.moe", "litter.catbox.moe", "uguu.se", "i.uguu.se",
        "0x0.at", "x0.at", "bashupload.com", "i.imgur.com", "raw.githubusercontent.com",
    )

    private fun isKnownImageHost(url: String): Boolean =
        KNOWN_IMAGE_HOSTS.any { url.contains(it) }

    /**
     * Waits until [url] answers with a real image (CDN edge propagation after
     * upload, e.g. raw.githubusercontent.com). Discord caches failed image
     * fetches, so handing out a not-yet-propagated url renders blank there.
     */
    private fun warmUrl(url: String) {
        repeat(12) {
            if (isImageUrl(url)) return
            Thread.sleep(250)
        }
        Logger.w(tag = TAG) { "url $url did not verify as image within 3s" }
    }

    private fun isImageUrl(url: String): Boolean = runCatching {
        // plain GET like a browser - a Range request can make CDNs (Cloudflare)
        // answer with a challenge page instead of the image
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return false
            response.body?.close()
            response.header("Content-Type")?.startsWith("image/") == true
        }
    }.getOrDefault(false)

    private fun tryUpload(
        host: Host,
        bytes: ByteArray,
        fileName: String,
        contentType: String,
    ): String? = runCatching {
        val fileBody = bytes.toRequestBody(contentType.toMediaType())

        val requestBuilder = Request.Builder()
            .url(host.url)
            .header("User-Agent", USER_AGENT)

        if (host.authToken.isNotEmpty()) {
            // imgur expects "Client-ID <id>", github a Bearer PAT, zipline a raw token
            requestBuilder.header(
                "Authorization",
                when (host.style) {
                    ApiStyle.IMGUR -> "Client-ID ${host.authToken}"
                    ApiStyle.GITHUB -> "Bearer ${host.authToken}"
                    else -> host.authToken
                }
            )
        }

        when (host.style) {
            ApiStyle.RAW_PUT -> {
                // bashupload style: raw body PUT, plain text url response
                requestBuilder.put(fileBody)
            }

            ApiStyle.GITHUB -> {
                // github contents api: PUT /repos/<owner>/<repo>/contents/<file>,
                // JSON body with base64 content, response {"content":{"download_url": ...}}
                val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                val json = buildJsonObject {
                    put("message", "cover $fileName")
                    put("content", base64)
                }.toString()
                requestBuilder
                    .url(host.url + fileName)
                    .header("Accept", "application/vnd.github+json")
                    .put(json.toRequestBody("application/json".toMediaType()))
            }

            else -> {
                val bodyBuilder = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)

                when (host.style) {
                    ApiStyle.CATBOX -> {
                        bodyBuilder.addFormDataPart("reqtype", "fileupload")
                        host.timeParam?.let { bodyBuilder.addFormDataPart("time", it) }
                        bodyBuilder.addFormDataPart("fileToUpload", fileName, fileBody)
                    }

                    ApiStyle.ZERO_X0 -> {
                        bodyBuilder.addFormDataPart("file", fileName, fileBody)
                    }

                    ApiStyle.JSON_FILES, ApiStyle.CUSTOM -> {
                        // uguu/tmpfiles/zipline style: files[]/file field, JSON response
                        bodyBuilder.addFormDataPart("files[]", fileName, fileBody)
                        bodyBuilder.addFormDataPart("file", fileName, fileBody)
                    }

                    ApiStyle.IMGUR -> {
                        // imgur: field "image", response {"data":{"link": ...}}
                        bodyBuilder.addFormDataPart("image", fileName, fileBody)
                    }

                    ApiStyle.RAW_PUT, ApiStyle.GITHUB -> {}
                }

                requestBuilder.post(bodyBuilder.build())
            }
        }

        val response = client.newCall(requestBuilder.build()).execute()
        val text = response.body.string().orEmpty().trim()
        if (!response.isSuccessful) {
            Logger.w(tag = TAG) { "upload to ${host.url} failed: ${response.code} ${text.take(120)}" }
            return null
        }

        when (host.style) {
            ApiStyle.CATBOX, ApiStyle.ZERO_X0, ApiStyle.RAW_PUT ->
                text.takeIf { it.startsWith("https://") }

            ApiStyle.JSON_FILES, ApiStyle.CUSTOM ->
                Regex("\"url\"\\s*:\\s*\"(https://[^\"]+)\"").find(text)?.groupValues?.get(1)

            ApiStyle.IMGUR ->
                Regex("\"link\"\\s*:\\s*\"(https://[^\"]+)\"").find(text)?.groupValues?.get(1)

            ApiStyle.GITHUB ->
                Regex("\"download_url\"\\s*:\\s*\"(https://[^\"]+)\"").find(text)?.groupValues?.get(1)
        }
    }.onFailure {
        Logger.w(throwable = it, tag = TAG) { "upload to ${host.url} errored" }
    }.getOrNull()

    private fun flattenAlpha(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return out
    }

    private fun scaleDown(bitmap: Bitmap): Bitmap {
        val max = maxOf(bitmap.width, bitmap.height)
        if (max <= MAX_DIMENSION) return bitmap
        val scale = MAX_DIMENSION.toFloat() / max
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }
}

/**
 * True for (nearly) fully transparent or tiny placeholder bitmaps - some
 * files carry a 1x1 transparent embedded picture. Uploading those makes
 * Discord render a blank/transparent image instead of its default asset.
 */
fun Bitmap.isMostlyTransparent(): Boolean {
    if (width < 32 || height < 32) return true
    if (!hasAlpha()) return false
    val total = width * height
    val step = maxOf(1, total / 10_000)
    var transparent = 0
    var sampled = 0
    var i = 0
    while (i < total) {
        if ((getPixel(i % width, i / width) ushr 24) < 16) transparent++
        sampled++
        i += step
    }
    return transparent * 100 / sampled > 90
}
