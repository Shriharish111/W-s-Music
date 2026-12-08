package echopc

import java.net.URLEncoder

/**
 * Links that open a song in W's MUSIC: wsmusic://play/<videoId>, the web page that hands such a link to the app
 * (used by the Discord status button), and YouTube / YouTube Music song links.
 */
object SongLinks {
    const val SCHEME = "wsmusic"
    /** Web page that opens the song in the app, or offers the download and YouTube Music. */
    const val PAGE = "https://yuva1024.github.io/W-s-Music/play/"

    private val videoId = Regex("^[A-Za-z0-9_-]{11}$")
    private val inLink = Regex("""(?:[?&]v=|/play/|youtu\.be/|/shorts/)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])""")

    /** The YouTube video id in [link], or null when it isn't a song link. */
    fun videoId(link: String): String? {
        val t = link.trim()
        if (t.length > 2_000) return null
        if (videoId.matches(t)) return t
        return inLink.find(t)?.groupValues?.get(1)
    }

    /** True for links meant for this app (wsmusic://…). */
    fun isAppLink(link: String): Boolean = link.trim().startsWith("$SCHEME:", ignoreCase = true)

    fun appLink(id: String): String = "$SCHEME://play/$id"

    /** The page for the Discord button; title and artist only make the page look nicer. */
    fun pageUrl(id: String, title: String? = null, artist: String? = null): String {
        fun enc(s: String) = URLEncoder.encode(s.take(80), Charsets.UTF_8)
        return buildString {
            append(PAGE).append("?v=").append(id)
            if (!title.isNullOrBlank()) append("&t=").append(enc(title))
            if (!artist.isNullOrBlank()) append("&a=").append(enc(artist))
        }
    }
}
