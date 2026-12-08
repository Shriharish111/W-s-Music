package echopc

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * wsmusic:// links (the "Listen in W's MUSIC" button on a friend's Discord status opens one).
 *
 * Windows starts WsMusic.exe with the link as its argument. When W's MUSIC is already open, the new process hands the
 * link to it over a loopback socket (its port is in %APPDATA%\WsMusic\instance.port) and quits, so the song plays in
 * the window you have instead of a second copy of the app.
 */
object LinkHandoff {
    private val portFile: File get() = File(settingsFile().parentFile, "instance.port")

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

    /** Listens for links from later launches; [onLink] runs on the listener thread. */
    fun listen(onLink: (String) -> Unit): AutoCloseable? = runCatching {
        val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        portFile.parentFile?.mkdirs()
        portFile.writeText(server.localPort.toString())
        Thread({
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: continue
                runCatching {
                    s.use {
                        it.soTimeout = 3_000
                        val line = it.getInputStream().bufferedReader().readLine()?.take(2_000)
                        if (line != null && SongLinks.isAppLink(line)) {
                            it.getOutputStream().write('k'.code)
                            onLink(line)
                        }
                    }
                }
            }
        }, "link-handoff").apply { isDaemon = true; start() }
        AutoCloseable { runCatching { server.close() }; runCatching { portFile.delete() } }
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
