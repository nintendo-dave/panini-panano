package com.arn.scrobble.api.teal

import com.arn.scrobble.api.lastfm.ScrobbleData
import com.arn.scrobble.api.listenbrainz.ListenBrainzMbidResolver
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.security.MessageDigest
import kotlin.time.Instant

internal const val TEAL_PLAY = "fm.teal.feed.play"
internal const val TEAL_STATUS = "fm.teal.actor.status"
internal fun mbidUri(value: String?): String? =
    value?.takeIf { ListenBrainzMbidResolver.isMbid(it) }?.let { "mbid:${it.lowercase()}" }

internal class TealInvalidListenException(message: String) : IllegalArgumentException(message)

internal fun JsonObject.hasValidTealOptionalTrackFields(): Boolean {
    val release = this["releaseName"]
    val duration = this["duration"]
    return (release == null || (release as? JsonPrimitive)?.isString == true) &&
            (duration == null || (duration as? JsonPrimitive)?.let {
                !it.isString && it.longOrNull?.let { seconds -> seconds in 0..Long.MAX_VALUE / 1000 } == true
            } == true)
}

private const val TEAL_MAX_FIELD_BYTES = 256

/** Truncates to at most [maxBytes] UTF-8 bytes, appending "…" (3 bytes) when cut. */
internal fun String.truncateTeal(maxBytes: Int = TEAL_MAX_FIELD_BYTES): String {
    if (toByteArray(Charsets.UTF_8).size <= maxBytes) return this
    var end = length
    while (end > 0 && take(end).toByteArray(Charsets.UTF_8).size + 3 > maxBytes) end--
    return take(end).trimEnd() + "…"
}

internal fun ScrobbleData.validateTealFields() {
    if (track.isBlank())
        throw TealInvalidListenException("The track name is empty for teal.fm.")
    // overlong fields are truncated with "…" in toTealRecord instead of failing
}

internal fun ScrobbleData.toTealRecord(agent: String): JsonObject = buildJsonObject {
    validateTealFields()
    val trackT = track.truncateTeal()
    val artistT = artist.truncateTeal()
    val albumT = album?.takeIf { it.isNotBlank() }?.truncateTeal()
    put("\$type", TEAL_PLAY)
    put("trackName", trackT)
    putJsonArray("artists") {
        if (artistT.isNotBlank()) add(buildJsonObject {
            put("artistName", artistT)
            mbidUri(extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_ARTISTID])?.let {
                put(
                    "artistMbId",
                    it
                )
            }
        })
    }
    albumT?.let { put("releaseName", it) }
    mbidUri(extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_TRACKID])?.let {
        put(
            "recordingMbId",
            it
        )
    }
    mbidUri(extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_RELEASETRACKID])?.let {
        put(
            "trackMbId",
            it
        )
    }
    mbidUri(extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_ALBUMID])?.let { put("releaseMbId", it) }
    duration?.takeIf { it > 0 }?.let { put("duration", it / 1000) }
    put("playedTime", Instant.fromEpochMilliseconds(timestamp).toString())
    put("submissionClientAgent", agent)
}

/** Stable across retries, process restarts and batches. The TID time is the listen's start time. */
internal fun ScrobbleData.tealRecordKey(): String {
    if (timestamp !in 1..8_000_000_000_000L) throw TealInvalidListenException("Invalid listen timestamp.")
    validateTealFields()
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$artist\u0000$track\u0000${appId.orEmpty()}".toByteArray(Charsets.UTF_8))
    val clock = ((digest[0].toInt() and 0xff) shl 2) or (digest[1].toInt() and 3)
    var value = (timestamp * 1000 shl 10) or clock.toLong()
    val alphabet = "234567abcdefghijklmnopqrstuvwxyz"
    return CharArray(13).also { chars ->
        for (i in chars.lastIndex downTo 0) {
            chars[i] = alphabet[(value and 31).toInt()]
            value = value ushr 5
        }
    }.concatToString()
}
