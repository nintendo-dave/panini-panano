package com.arn.scrobble.utils

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Reads the persisted cover-upload cache (written on Android by
 * NotificationCoverUpload) to find the uploaded cover url for a given
 * artist+track - used to show covers for past scrobbles in the app even when
 * the music service has no album art (e.g. dummy Last.fm key).
 */
object CoverUrlLookup {

    fun coverUrlFor(artist: String, track: String): String? = runCatching {
        val f = PlatformStuff.cacheDir.resolve("cover-upload-cache.json")
        if (!f.exists()) return null
        val key = "track:${artist.trim()}|${track.trim()}"
        Stuff.myJson.parseToJsonElement(f.readText()).jsonObject.get(key)
            ?.jsonPrimitive?.content
            ?.takeIf { it.startsWith("https://") }
    }.getOrNull()
}
