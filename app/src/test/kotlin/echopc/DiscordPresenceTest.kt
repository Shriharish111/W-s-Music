package echopc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscordPresenceTest {
    private val song = NowListening(
        title = "Get Lucky", artist = "Daft Punk, Pharrell Williams", album = "Random Access Memories",
        coverUrl = "https://lh3.googleusercontent.com/abc=w60-h60-l90-rj",
        startedAt = 1_000_000L, endsAt = 1_369_000L, videoId = "5NV6Rdv1a3I",
    )

    @Test fun frameIsLittleEndianOpLengthThenJson() {
        val bytes = DiscordPresence.frame(1, "{\"a\":1}")
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, b.int)
        assertEquals(7, b.int)
        assertEquals("{\"a\":1}", String(bytes, 8, 7))
    }

    @Test fun activityIsListeningWithSongArtistCoverAndProgress() {
        val cmd = Json.parseToJsonElement(DiscordPresence.activityCommand(song, 42, "n1")).jsonObject
        assertEquals("SET_ACTIVITY", cmd["cmd"]!!.jsonPrimitive.content)
        assertEquals("n1", cmd["nonce"]!!.jsonPrimitive.content)
        val args = cmd["args"]!!.jsonObject
        assertEquals(42L, args["pid"]!!.jsonPrimitive.long)
        val a = args["activity"]!!.jsonObject
        assertEquals(2, a["type"]!!.jsonPrimitive.int) // Listening
        assertEquals(2, a["status_display_type"]!!.jsonPrimitive.int) // the song title next to your name
        assertEquals("Get Lucky", a["details"]!!.jsonPrimitive.content)
        assertEquals("by Daft Punk, Pharrell Williams", a["state"]!!.jsonPrimitive.content)
        assertEquals(1_000_000L, a["timestamps"]!!.jsonObject["start"]!!.jsonPrimitive.long)
        assertEquals(1_369_000L, a["timestamps"]!!.jsonObject["end"]!!.jsonPrimitive.long)
        val assets = a["assets"]!!.jsonObject
        assertTrue(assets["large_image"]!!.jsonPrimitive.content.contains("=w512-h512"), "cover asks for a big picture")
        assertEquals("Random Access Memories", assets["large_text"]!!.jsonPrimitive.content)
        assertEquals("logo", assets["small_image"]!!.jsonPrimitive.content)
        assertEquals("W's MUSIC", assets["small_text"]!!.jsonPrimitive.content)
        val buttons = a["buttons"]!!.jsonArray.map { it.jsonObject }
        assertEquals("Listen in W's MUSIC", buttons[0]["label"]!!.jsonPrimitive.content)
        assertEquals("https://yuva1024.github.io/W-s-Music/play/?v=5NV6Rdv1a3I&t=Get+Lucky&a=Daft+Punk%2C+Pharrell+Williams", buttons[0]["url"]!!.jsonPrimitive.content)
        assertEquals("https://music.youtube.com/watch?v=5NV6Rdv1a3I", buttons[1]["url"]!!.jsonPrimitive.content)
        buttons.forEach { assertTrue(it["label"]!!.jsonPrimitive.content.length <= 32) }
    }

    @Test fun olderDiscordGetsNoDisplayType() {
        assertNull(DiscordPresence.activity(song, songNameInList = false)["status_display_type"])
    }

    @Test fun nullClearsTheStatus() {
        val args = Json.parseToJsonElement(DiscordPresence.activityCommand(null, 1, "n")).jsonObject["args"]!!.jsonObject
        assertNull(args["activity"])
    }

    @Test fun localFileHasNoButtonAndFallsBackToTheLogo() {
        val a = DiscordPresence.activity(song.copy(coverUrl = null, videoId = null, album = null))
        assertNull(a["buttons"])
        assertNull(a["assets"]!!.jsonObject["small_image"], "no badge on top of the logo itself")
        assertEquals("logo", a["assets"]!!.jsonObject["large_image"]!!.jsonPrimitive.content)
        assertEquals("Get Lucky", a["assets"]!!.jsonObject["large_text"]!!.jsonPrimitive.content)
    }

    @Test fun textsFitDiscordsLimits() {
        assertEquals(2, DiscordPresence.fit("A").length)
        val long = DiscordPresence.fit("x".repeat(300))
        assertEquals(128, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test fun smallClockDriftIsTheSameStatusButASeekIsNot() {
        assertTrue(song.sameAs(song.copy(startedAt = song.startedAt + 1_500, endsAt = song.endsAt!! + 1_500)))
        assertFalse(song.sameAs(song.copy(startedAt = song.startedAt - 30_000, endsAt = song.endsAt!! - 30_000)))
        assertFalse(song.sameAs(song.copy(title = "Instant Crush")))
        assertFalse(song.sameAs(null))
    }

    @Test fun appIdComesFromTheOverrideFile() {
        val dir = kotlin.io.path.createTempDirectory("wsm-discord").toFile()
        java.io.File(dir, "discord-app-id.txt").writeText(" 123456789012345678\n")
        if (System.getenv("WSMUSIC_DISCORD_APP_ID") == null) assertEquals("123456789012345678", DiscordPresence.appId(dir))
        java.io.File(dir, "discord-app-id.txt").writeText("not a number")
        if (System.getenv("WSMUSIC_DISCORD_APP_ID") == null) assertNull(DiscordPresence.appId(dir))
        dir.deleteRecursively()
    }

    @Test fun buttonLinkStaysWithinDiscordsLimitForLongNonLatinTitles() {
        val a = DiscordPresence.activity(song.copy(title = "స".repeat(120), artist = "అ".repeat(120)))
        val url = a["buttons"]!!.jsonArray[0].jsonObject["url"]!!.jsonPrimitive.content
        assertTrue(url.length <= 512)
        assertTrue(url.contains("v=5NV6Rdv1a3I"))
    }
}
