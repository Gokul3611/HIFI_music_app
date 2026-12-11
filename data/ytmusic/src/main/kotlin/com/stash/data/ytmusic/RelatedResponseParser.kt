package com.stash.data.ytmusic

import com.stash.core.common.ArtUrlUpgrader
import com.stash.data.ytmusic.model.TrackSummary
import com.stash.data.ytmusic.model.UpNextRadioPage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Parsers for a song's "Related" page (YouTube Music's "You might also like"), Home's "Because you like ‹song›".
 *
 * The page is reached in two calls: `next(videoId)` lists the watch page's tabs, and the Related tab's browse id
 * (`MPTRt_…`) opens it. The tab is found by that id's prefix, never by its position: on 2026-11-01 a "Comments"
 * tab sat at index 2 and Related moved to 3, which silently emptied every client that read `tabs[2]` (Mochy Music's
 * `YouTube.next()` among them). Its songs are the `musicResponsiveListItemRenderer` rows of its carousels, in
 * order; the other carousels (playlists, artists) have none and are passed over.
 */
internal object RelatedResponseParser {

    /** The prefix of a Related page's browse id. */
    const val RELATED_PREFIX = "MPTRt_"

    /** The Related page's browse id among a `next` response's tabs, or null when it has none. */
    fun relatedBrowseId(next: JsonObject): String? =
        tabIds(next).firstOrNull { it.startsWith(RELATED_PREFIX) }

    /**
     * Each tab of a `next` response as its browse id, or `"(none)"` for a tab without one (Up next, Comments): what
     * the log names when no tab is Related, so a moved or renamed tab shows up in a shared log.
     */
    fun tabIds(next: JsonObject): List<String> =
        next.navigatePath(
            "contents", "singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer",
            "watchNextTabbedResultsRenderer", "tabs",
        )?.asArray().orEmpty().map { tab ->
            tab.asObject()?.navigatePath("tabRenderer", "endpoint", "browseEndpoint", "browseId")?.asString() ?: "(none)"
        }

    /** Every song row on a Related page, carousel after carousel, each once (by videoId), in YouTube's order. */
    fun songs(related: JsonObject): List<TrackSummary> {
        val sections = related.navigatePath("contents", "sectionListRenderer", "contents")?.asArray() ?: return emptyList()
        val seen = HashSet<String>()
        return sections.flatMap { section ->
            section.asObject()?.navigatePath("musicCarouselShelfRenderer", "contents")?.asArray().orEmpty().mapNotNull { item ->
                item.asObject()?.get("musicResponsiveListItemRenderer")?.asObject()?.let { parseTrackSummaryFromListItem(it) }
            }
        }.filter { seen.add(it.videoId) }
    }

    /**
     * Parses YouTube Music's Up Next / Radio queue (`playlistPanelRenderer` on page 1 or
     * `continuationContents.playlistPanelContinuation` on subsequent pages) into [UpNextRadioPage].
     */
    fun upNextRadio(next: JsonObject): UpNextRadioPage {
        val panel = next.navigatePath(
            "contents", "singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer",
            "watchNextTabbedResultsRenderer", "tabs",
        )?.asArray()?.firstOrNull()?.asObject()?.navigatePath(
            "tabRenderer", "content", "musicQueueRenderer", "content", "playlistPanelRenderer",
        )?.asObject()
            ?: next.navigatePath("continuationContents", "playlistPanelContinuation")?.asObject()
            ?: return UpNextRadioPage(emptyList(), null)

        val seen = HashSet<String>()
        val tracks = panel["contents"]?.asArray().orEmpty().mapNotNull { item ->
            val obj = item.asObject() ?: return@mapNotNull null
            val renderer = obj["playlistPanelVideoRenderer"]?.asObject()
                ?: obj.navigatePath("playlistPanelVideoWrapperRenderer", "primaryRenderer", "playlistPanelVideoRenderer")?.asObject()
                ?: return@mapNotNull null
            parsePlaylistPanelVideo(renderer)
        }.filter { seen.add(it.videoId) }

        val continuation = panel["continuations"]?.asArray().orEmpty().firstNotNullOfOrNull { c ->
            val obj = c.asObject() ?: return@firstNotNullOfOrNull null
            obj.navigatePath("nextRadioContinuationData", "continuation")?.asString()?.takeIf { it.isNotBlank() }
                ?: obj.navigatePath("nextContinuationData", "continuation")?.asString()?.takeIf { it.isNotBlank() }
        }

        return UpNextRadioPage(tracks = tracks, continuation = continuation)
    }

    private fun parsePlaylistPanelVideo(renderer: JsonObject): TrackSummary? {
        val videoId = renderer["videoId"]?.asString()?.takeIf { it.isNotBlank() } ?: return null
        val title = runsText(renderer.navigatePath("title", "runs"))?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        val longBylineRuns = renderer.navigatePath("longBylineText", "runs")?.asArray().orEmpty().mapNotNull { it.asObject() }
        val shortBylineRuns = renderer.navigatePath("shortBylineText", "runs")?.asArray().orEmpty().mapNotNull { it.asObject() }
        val bylineRuns = longBylineRuns.ifEmpty { shortBylineRuns }
        val artist = bylineRuns
            .takeWhile { it["text"]?.asString()?.trim() != "•" }
            .joinToString("") { it["text"]?.asString().orEmpty() }
            .trim()
        val album = longBylineRuns.firstOrNull {
            it.navigatePath("navigationEndpoint", "browseEndpoint", "browseId")?.asString()?.startsWith("MPREb_") == true
        }?.get("text")?.asString()?.trim()?.takeIf { it.isNotEmpty() }

        val durationMs = LinkResponseParser.durationMs(runsText(renderer.navigatePath("lengthText", "runs")))
        val durationSeconds = (durationMs ?: 0L) / 1000.0

        val thumbnails = renderer.navigatePath("thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails")?.asArray()
            ?: renderer.navigatePath("thumbnail", "thumbnails")?.asArray()
        val thumbnailUrl = ArtUrlUpgrader.upgrade(
            thumbnails?.maxByOrNull { it.asObject()?.get("width")?.asString()?.toIntOrNull() ?: 0 }
                ?.asObject()?.get("url")?.asString(),
        )

        val musicVideoType = renderer.navigatePath("navigationEndpoint", "watchEndpoint")
            ?.asObject()?.watchMusicVideoType()

        return TrackSummary(
            videoId = videoId,
            title = title,
            artist = artist,
            album = album,
            durationSeconds = durationSeconds,
            thumbnailUrl = thumbnailUrl,
            explicit = explicitFromBadge(renderer),
            musicVideoType = musicVideoType,
        )
    }

    private fun runsText(runs: JsonElement?): String? =
        runs?.asArray()?.joinToString("") { it.asObject()?.get("text")?.asString().orEmpty() }
}
