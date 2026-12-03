package com.arn.scrobble.media

import android.app.Notification
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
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
    private const val UPLOAD_URL = "https://litterbox.catbox.moe/resources/internals/api.php"
    private const val MAX_DIMENSION = 1024
    private const val MIN_UPLOAD_INTERVAL_MS = 10_000L
    private const val FAILURE_BACKOFF_MS = 60_000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val urlCache = ConcurrentHashMap<Int, String>()

    @Volatile
    private var lastUploadMs = 0L

    @Volatile
    private var lastFailureMs = 0L

    /** Extracts the cover bitmap from a (media) notification, if present. */
    fun extractBitmap(notification: Notification): Bitmap? {
        val extras = notification.extras ?: return null
        return extractBitmapFromExtras(extras)
    }

    private fun extractBitmapFromExtras(extras: Bundle): Bitmap? {
        for (key in listOf(Notification.EXTRA_LARGE_ICON, Notification.EXTRA_PICTURE)) {
            val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                extras.getParcelable(key, Bitmap::class.java)
            else
                @Suppress("DEPRECATION") extras.getParcelable(key)
            if (bmp is Bitmap && bmp.width > 0 && bmp.height > 0) return bmp
        }
        return null
    }

    /**
     * Uploads [bitmap] to litterbox and returns the resulting https url,
     * or null if the upload failed / was throttled / is cached away.
     */
    suspend fun uploadCover(bitmap: Bitmap, key: Int): String? {
        urlCache[key]?.let { return it }

        val now = System.currentTimeMillis()
        if (now - lastFailureMs < FAILURE_BACKOFF_MS) return null
        if (now - lastUploadMs < MIN_UPLOAD_INTERVAL_MS) return null
        lastUploadMs = now

        return withContext(Dispatchers.IO) {
            try {
                val scaled = scaleDown(bitmap)
                val bytes = ByteArrayOutputStream().also {
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, 85, it)) return@withContext null
                }.toByteArray()

                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("reqtype", "fileupload")
                    .addFormDataPart("time", "72h")
                    .addFormDataPart(
                        "fileToUpload",
                        "cover_$key.jpg",
                        bytes.toRequestBody("image/jpeg".toMediaType())
                    )
                    .build()

                val response = client.newCall(
                    Request.Builder().url(UPLOAD_URL).post(body).build()
                ).execute()

                val text = response.body?.string().orEmpty().trim()
                if (response.isSuccessful && text.startsWith("https://litter.catbox.moe/")) {
                    urlCache[key] = text
                    Logger.d(TAG) { "uploaded cover for $key: $text" }
                    text
                } else {
                    lastFailureMs = System.currentTimeMillis()
                    Logger.w(TAG) { "litterbox upload failed: ${response.code} $text" }
                    null
                }
            } catch (e: Exception) {
                lastFailureMs = System.currentTimeMillis()
                Logger.w(TAG, e) { "litterbox upload error" }
                null
            }
        }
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
