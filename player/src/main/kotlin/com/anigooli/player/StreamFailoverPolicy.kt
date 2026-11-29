package com.anigooli.player

import com.anigooli.streaming.QualitySelector
import com.anigooli.streaming.StreamSource

/**
 * Pure failover policy that selects alternate streaming servers/sources strictly matching
 * the active video quality so playback never silently downgrades resolution (e.g., 1080p -> 360p).
 */
object StreamFailoverPolicy {

    /**
     * Returns true when [candidate] matches [primary]'s resolution strictly
     * (exact pixel height when both known, or exact case-insensitive quality label).
     */
    fun isSameQuality(primary: StreamSource, candidate: StreamSource): Boolean {
        val primaryHeight = primary.height.takeIf { it > 0 } ?: QualitySelector.parseHeight(primary.qualityLabel)
        val candHeight = candidate.height.takeIf { it > 0 } ?: QualitySelector.parseHeight(candidate.qualityLabel)
        if (primaryHeight > 0 && candHeight > 0) {
            return primaryHeight == candHeight
        }
        if (primaryHeight > 0 || candHeight > 0) {
            return false
        }
        return primary.qualityLabel.equals(candidate.qualityLabel, ignoreCase = true)
    }

    /**
     * Returns ordered same-quality backup sources from [allSources] excluding [current]'s URL
     * and any URLs in [excludedUrls], prioritizing different upstream server names first.
     */
    fun sameQualityBackups(
        current: StreamSource,
        allSources: List<StreamSource>,
        excludedUrls: Set<String> = emptySet(),
    ): List<StreamSource> {
        return allSources
            .asSequence()
            .filter { cand ->
                cand.url != current.url &&
                    cand.url !in excludedUrls &&
                    isSameQuality(current, cand)
            }
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<StreamSource> { !it.serverName.equals(current.serverName, ignoreCase = true) }
                    .thenByDescending { !it.subtitleUrl.isNullOrBlank() }
                    .thenByDescending { it.isHls },
            )
            .toList()
    }

    /** Picks the next untried same-quality backup source, or null when exhausted. */
    fun selectNextFailoverSource(
        current: StreamSource,
        allSources: List<StreamSource>,
        failedUrls: Set<String>,
    ): StreamSource? = sameQualityBackups(current, allSources, failedUrls).firstOrNull()
}
