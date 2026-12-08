package echopc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SongLinksTest {
    private val id = "5NV6Rdv1a3I"

    @Test fun findsTheSongInEveryKindOfLink() {
        assertEquals(id, SongLinks.videoId("wsmusic://play/$id"))
        assertEquals(id, SongLinks.videoId("wsmusic://play/$id/"))
        assertEquals(id, SongLinks.videoId("wsmusic://play?v=$id"))
        assertEquals(id, SongLinks.videoId("https://yuva1024.github.io/W-s-Music/play/?v=$id&t=Get+Lucky"))
        assertEquals(id, SongLinks.videoId("https://music.youtube.com/watch?v=$id&si=abc"))
        assertEquals(id, SongLinks.videoId("https://youtu.be/$id"))
        assertEquals(id, SongLinks.videoId(id))
    }

    @Test fun rejectsWhatIsNotASong() {
        assertNull(SongLinks.videoId("wsmusic://play/"))
        assertNull(SongLinks.videoId(LinkHandoff.ACTIVATE)) // "come to the front" plays nothing
        assertTrue(SongLinks.isAppLink(LinkHandoff.ACTIVATE))
        assertNull(SongLinks.videoId("wsmusic://play/short"))
        assertNull(SongLinks.videoId("wsmusic://play/${id}XYZ")) // too long: not an id
        assertNull(SongLinks.videoId("https://example.com/"))
        assertNull(SongLinks.videoId("x".repeat(5_000)))
    }

    @Test fun appLinksAreRecognised() {
        assertTrue(SongLinks.isAppLink("wsmusic://play/$id"))
        assertTrue(SongLinks.isAppLink("WSMUSIC://play/$id"))
        assertFalse(SongLinks.isAppLink("https://music.youtube.com/watch?v=$id"))
        assertEquals("wsmusic://play/$id", SongLinks.appLink(id))
    }

    @Test fun launchArgumentsArePickedUp() {
        assertEquals("wsmusic://play/$id", LinkHandoff.linkIn(arrayOf("--foo", "wsmusic://play/$id")))
        assertNull(LinkHandoff.linkIn(emptyArray()))
    }
}
