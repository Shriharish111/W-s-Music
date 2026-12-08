package echopc

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Shows the song on your Discord profile ("Listening to W's MUSIC", with title, artist, cover and a progress bar),
 * the way games show "Playing …". It talks to the Discord app running on this PC through Discord's local pipe
 * (\\.\pipe\discord-ipc-N): no login, no token. When Discord isn't running it tries again now and then, so
 * starting Discord later still works. Discord clears the status by itself when this app closes.
 */
class DiscordPresence(private val appId: String) : AutoCloseable {
    private val lock = Object()
    private var wanted: NowListening? = null
    private var dirty = false
    @Volatile private var closed = false
    private var pipe: RandomAccessFile? = null
    /** Discord refused the Application ID: wait longer before asking again. */
    private var refusedAt = 0L

    init { Thread(::run, "discord-presence").apply { isDaemon = true; start() } }

    /** What to show now; null clears the status. Returns at once, the pipe work happens on its own thread. */
    fun update(now: NowListening?) = synchronized(lock) { wanted = now; dirty = true; lock.notifyAll() }

    override fun close() {
        closed = true
        synchronized(lock) { lock.notifyAll() }
        disconnect()
    }

    private fun run() {
        var delivered = true
        while (!closed) {
            val now = synchronized(lock) {
                // Nothing new: wake up now and then anyway, to come back after Discord restarts.
                if (!dirty) lock.wait(if (delivered) 60_000 else 15_000)
                dirty = false
                wanted
            }
            if (closed) break
            if (now == null && pipe == null) { delivered = true; continue } // nothing shown, nothing to clear
            if (System.currentTimeMillis() - refusedAt < 5 * 60_000L) { delivered = false; continue }
            delivered = runCatching { send(now) }.onFailure { disconnect() }.isSuccess ||
                // Discord was restarted since the last song: reconnect once.
                runCatching { send(now) }.onFailure { disconnect() }.isSuccess
        }
    }

    /** Show the song title (not "W's Music") next to your name in member lists; off if this Discord is too old for it. */
    private var songNameInList = true

    private fun send(now: NowListening?) {
        val p = pipe ?: connect() ?: throw IOException("Discord isn't running")
        val nonce = UUID.randomUUID().toString()
        val withSongName = songNameInList
        writeFrame(p, OP_FRAME, activityCommand(now, ProcessHandle.current().pid(), nonce, withSongName))
        // Read until Discord answers this command (it may send other events first).
        repeat(8) {
            val (op, body) = readFrame(p)
            if (op == OP_CLOSE) throw IOException("Discord closed the connection: $body")
            val reply = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return@repeat
            if (reply["nonce"]?.jsonPrimitive?.contentOrNull == nonce) {
                if (reply["evt"]?.jsonPrimitive?.contentOrNull != "ERROR") {
                    AppHooks.log("Discord status: ${if (now == null) "cleared" else "showing ${now.title}"}")
                } else if (withSongName && now != null) {
                    // An older Discord that doesn't know status_display_type: show "Listening to W's Music" instead.
                    AppHooks.log("Discord status: song name in the member list not supported ($body), sending without it")
                    songNameInList = false
                    send(now)
                } else {
                    AppHooks.log("Discord status refused: $body")
                }
                return
            }
        }
    }

    private fun connect(): RandomAccessFile? {
        for (i in 0..9) {
            val p = runCatching { RandomAccessFile("\\\\.\\pipe\\discord-ipc-$i", "rw") }.getOrNull() ?: continue
            try {
                writeFrame(p, OP_HANDSHAKE, buildJsonObject { put("v", 1); put("client_id", appId) }.toString())
                val (op, body) = readFrame(p)
                if (op == OP_FRAME && body.contains("\"READY\"")) { pipe = p; AppHooks.log("Discord status: connected (pipe $i)"); return p }
                AppHooks.log("Discord status: handshake refused on pipe $i: $body")
                if (op == OP_CLOSE) refusedAt = System.currentTimeMillis()
            } catch (e: IOException) {
                AppHooks.log("Discord status: pipe $i failed: ${e.message}")
            }
            runCatching { p.close() }
        }
        return null
    }

    private fun disconnect() { runCatching { pipe?.close() }; pipe = null }

    companion object {
        /**
         * The "W's MUSIC" application on the Discord Developer Portal: its name is what Discord shows after
         * "Listening to". Can be overridden with %APPDATA%\WsMusic\discord-app-id.txt or WSMUSIC_DISCORD_APP_ID.
         */
        const val APP_ID = "1579732452157689858"

        fun appId(dir: File = settingsFile().parentFile): String? =
            (System.getenv("WSMUSIC_DISCORD_APP_ID")
                ?: runCatching { File(dir, "discord-app-id.txt").readText() }.getOrNull()
                ?: APP_ID).trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

        const val OP_HANDSHAKE = 0
        const val OP_FRAME = 1
        const val OP_CLOSE = 2

        /** The SET_ACTIVITY command for [now]; with null it clears the status. */
        internal fun activityCommand(now: NowListening?, pid: Long, nonce: String, songNameInList: Boolean = true): String = buildJsonObject {
            put("cmd", "SET_ACTIVITY")
            put("nonce", nonce)
            putJsonObject("args") {
                put("pid", pid)
                if (now != null) put("activity", activity(now, songNameInList))
            }
        }.toString()

        internal fun activity(n: NowListening, songNameInList: Boolean = true): JsonObject = buildJsonObject {
            put("type", 2) // "Listening to"
            // Member list and small profile: "Listening to Get Lucky" (2 = details) rather than "Listening to W's Music".
            if (songNameInList) put("status_display_type", 2)
            put("details", fit(n.title))
            put("state", fit("by ${n.artist.ifBlank { "Unknown artist" }}"))
            putJsonObject("timestamps") {
                put("start", n.startedAt)
                n.endsAt?.let { put("end", it) }
            }
            putJsonObject("assets") {
                val cover = n.coverUrl?.let { ThumbCache.sized(it, 512) }?.takeIf { it.startsWith("https://") && it.length <= 256 }
                put("large_image", cover ?: "logo")
                put("large_text", fit(n.album?.takeIf { it.isNotBlank() } ?: n.title))
                // The W's MUSIC logo as a small badge on the cover (the "logo" art asset of the Discord app).
                if (cover != null) { put("small_image", "logo"); put("small_text", APP_NAME) }
            }
            val id = n.videoId
            if (id != null) put("buttons", buildJsonArray {
                // Opens the song in a friend's W's MUSIC (or offers the download); Discord allows https links only.
                val page = SongLinks.pageUrl(id, n.title, n.artist).takeIf { it.length <= 512 } ?: SongLinks.pageUrl(id)
                add(buildJsonObject { put("label", "Listen in $APP_NAME"); put("url", page) })
                add(buildJsonObject { put("label", "Play on YouTube Music"); put("url", "https://music.youtube.com/watch?v=$id") })
            })
        }

        /** Discord wants 2..128 characters. */
        internal fun fit(s: String): String {
            val t = s.trim()
            return when {
                t.length > 128 -> t.take(127) + "…"
                t.length < 2 -> t.padEnd(2, '⠀')
                else -> t
            }
        }

        internal fun frame(op: Int, json: String): ByteArray {
            val body = json.toByteArray(Charsets.UTF_8)
            return ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN).putInt(op).putInt(body.size).put(body).array()
        }

        private fun writeFrame(p: RandomAccessFile, op: Int, json: String) = p.write(frame(op, json))

        private fun readFrame(p: RandomAccessFile): Pair<Int, String> {
            val head = ByteArray(8).also(p::readFully)
            val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            val op = b.int
            val len = b.int
            if (len !in 0..1_000_000) throw IOException("Bad frame from Discord ($len bytes)")
            return op to String(ByteArray(len).also(p::readFully), Charsets.UTF_8)
        }
    }
}
