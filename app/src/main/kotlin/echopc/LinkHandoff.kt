package echopc

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * One W's MUSIC at a time, and wsmusic:// links (the "Listen in W's MUSIC" button on a friend's Discord status).
 *
 * When W's MUSIC is already open, a new launch hands its link to it over a loopback socket (port in
 * %APPDATA%\WsMusic\app.port) and quits: the open window comes to the front and plays the song. Opened without a link
 * (the Start menu, a second double-click) it sends [ACTIVATE], which only brings the window to the front.
 */
object LinkHandoff {
    /** "Come to the front": a second launch without a song link. */
    const val ACTIVATE = "wsmusic://open"
    /** Started by the updater once the new version is installed: never hand off to an older copy that is still closing. */
    const val AFTER_UPDATE = "--after-update"

    // app.port (1.3.6+), not 1.3.5's instance.port: a 1.3.5 that hasn't closed yet after an update must not swallow the new launch.
    private val portFile: File get() = File(settingsFile().parentFile, "app.port")

    /** The wsmusic:// link among the program arguments, if any. */
    fun linkIn(args: Array<String>): String? = args.firstOrNull { SongLinks.isAppLink(it) }

    /** Gives [link] to the running W's MUSIC. False when none is running (this process should start the app). */
    fun handToRunningApp(link: String): Boolean {
        val port = runCatching { portFile.readText().trim().toInt() }.getOrNull() ?: return false
        return runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1_500)
                s.soTimeout = 3_000
                s.getOutputStream().write((link.take(2_000) + "\n").toByteArray())
                s.getOutputStream().flush()
                s.getInputStream().read() == 'k'.code // the app answers "k" once it has the link
            }
        }.getOrDefault(false)
    }

    private val lock = Any()
    private var handler: ((String) -> Unit)? = null
    private val waiting = mutableListOf<String>()

    /** Where links go once the window is ready; links that came in during start-up are delivered now. */
    fun deliverTo(onLink: (String) -> Unit) {
        val early = synchronized(lock) { handler = onLink; waiting.toList().also { waiting.clear() } }
        early.forEach(onLink)
    }

    private fun received(link: String) {
        val h = synchronized(lock) { handler ?: run { if (waiting.size < 20) waiting += link; null } }
        h?.invoke(link)
    }

    /**
     * Starts answering later launches; called first thing at start-up (before the window exists), so a second
     * double-click while the app is still starting doesn't open another copy.
     */
    fun listen(): AutoCloseable? = runCatching {
        val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val port = server.localPort.toString()
        portFile.parentFile?.mkdirs()
        portFile.writeText(port)
        Thread({
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: continue
                runCatching {
                    s.use {
                        it.soTimeout = 3_000
                        val line = it.getInputStream().bufferedReader().readLine()?.take(2_000)
                        if (line != null && SongLinks.isAppLink(line)) {
                            it.getOutputStream().write('k'.code)
                            received(line)
                        }
                    }
                }
            }
        }, "link-handoff").apply { isDaemon = true; start() }
        AutoCloseable {
            runCatching { server.close() }
            runCatching { if (portFile.readText().trim() == port) portFile.delete() } // not another copy's port
        }
    }.onFailure { Device.log("Link handoff: can't listen: ${it.message}") }.getOrNull()

    /**
     * Tells Windows that wsmusic:// links open this WsMusic.exe (per user, no admin rights). Done at every start, so it
     * follows the app when it moves; skipped when not running from the installed launcher (gradle run, tests).
     */
    fun registerProtocol() {
        val exe = ProcessHandle.current().info().command().orElse(null) ?: return
        if (!exe.endsWith("WsMusic.exe", ignoreCase = true)) return
        runCatching {
            val key = "Software\\Classes\\${SongLinks.SCHEME}"
            val command = "\"$exe\" \"%1\""
            val hk = WinReg.HKEY_CURRENT_USER
            if (Advapi32Util.registryKeyExists(hk, "$key\\shell\\open\\command") &&
                Advapi32Util.registryGetStringValue(hk, "$key\\shell\\open\\command", "") == command) return
            Advapi32Util.registryCreateKey(hk, "$key\\shell\\open\\command")
            Advapi32Util.registryCreateKey(hk, "$key\\DefaultIcon")
            Advapi32Util.registrySetStringValue(hk, key, "", "URL:$APP_NAME")
            Advapi32Util.registrySetStringValue(hk, key, "URL Protocol", "")
            Advapi32Util.registrySetStringValue(hk, "$key\\DefaultIcon", "", "\"$exe\",0")
            Advapi32Util.registrySetStringValue(hk, "$key\\shell\\open\\command", "", command)
            Device.log("Registered wsmusic:// links to $exe")
        }.onFailure { Device.log("Couldn't register wsmusic:// links: ${it.message}") }
    }
}
