package echopc

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.Properties
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull


/**
 * Self-update: looks for a newer release in the repositories below (the newest wins, so updates can be
 * published from either one), downloads its installer, checks it and starts it. The app then closes so the
 * installer can replace it; the library and settings live in %APPDATA% and are kept.
 */
object Updater : UpdateService {
    /** Where releases are published. The first one wins when both have the same version. */
    val repos = listOf("Yuva1024/W-s-Music", "Shriharish111/W-s-Music")

    /** The version this build was made as (written into version.properties by the Gradle build). */
    override fun currentVersion(): String = runCatching {
        Updater::class.java.getResourceAsStream("/version.properties")?.use { Properties().apply { load(it) }.getProperty("version") }
    }.getOrNull()?.takeIf { it.isNotBlank() && !it.contains('$') } ?: "0.0.0"

    /** "v1.2.3", "1.2.3-lowend" ... -> [1, 2, 3]. */
    fun parseVersion(text: String): List<Int>? =
        Regex("""(\d+)\.(\d+)\.(\d+)""").find(text)?.groupValues?.drop(1)?.map { it.toInt() }

    fun isNewer(candidate: List<Int>, current: List<Int>): Boolean {
        for (i in 0 until maxOf(candidate.size, current.size)) {
            val a = candidate.getOrElse(i) { 0 }; val b = current.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /**
     * Picks the update to offer from the JSON of each repository's "latest release" ([responses]: repo -> body).
     * Drafts and pre-releases are ignored, the download must be an .exe hosted by that same repository's releases, and
     * only a version higher than [current] counts.
     */
    fun choose(responses: Map<String, String>, current: String): UpdateInfo? {
        val now = parseVersion(current) ?: return null
        var best: UpdateInfo? = null
        var bestVersion: List<Int>? = null
        for (repo in repos) {
            val body = responses[repo] ?: continue
            val info = runCatching { parseRelease(repo, body) }.getOrNull() ?: continue
            val v = parseVersion(info.tag) ?: continue
            if (!isNewer(v, now)) continue
            if (bestVersion == null || isNewer(v, bestVersion)) { best = info; bestVersion = v }
        }
        return best
    }

    private fun parseRelease(repo: String, body: String): UpdateInfo? {
        val release = Json.parseToJsonElement(body).jsonObject
        if (release["draft"]?.jsonPrimitive?.booleanOrNull == true || release["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return null
        val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return null
        val assets = release["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        fun name(a: kotlinx.serialization.json.JsonObject) = a["name"]?.jsonPrimitive?.contentOrNull ?: ""
        // The .msi installs silently (no window, no questions) and the app reopens; the setup .exe is the fallback.
        val msi = assets.firstOrNull { name(it).endsWith(".msi", ignoreCase = true) }
        val exes = assets.filter { name(it).endsWith(".exe", ignoreCase = true) }
        val asset = msi ?: exes.firstOrNull { name(it).contains("setup", ignoreCase = true) } ?: exes.firstOrNull() ?: return null
        val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null
        if (!url.startsWith("https://github.com/$repo/releases/download/")) return null // only this repository's own release files
        val digest = asset["digest"]?.jsonPrimitive?.contentOrNull?.removePrefix("sha256:")?.lowercase()?.takeIf { Regex("[0-9a-f]{64}").matches(it) }
        return UpdateInfo(
            version = parseVersion(tag)!!.joinToString("."), tag = tag, repo = repo,
            assetName = asset["name"]!!.jsonPrimitive.content, downloadUrl = url,
            sizeBytes = asset["size"]?.jsonPrimitive?.longOrNull ?: 0L, sha256 = digest,
            notes = release["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
        )
    }

    /**
     * OkHttp, not java.net.http: GitHub's download host has several addresses and some networks can't reach one of
     * them. java.net.http only tries the first address (every try timed out when that one was unreachable);
     * OkHttp moves on to the next.
     */
    private val http: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(6)).readTimeout(Duration.ofSeconds(30))
            .followRedirects(true).followSslRedirects(true).retryOnConnectionFailure(true)
            .build()
    }

    /** Asks GitHub for the latest release of each repository; null if there is nothing newer (or no network). */
    override fun check(): UpdateInfo? = check(currentVersion())

    fun check(current: String): UpdateInfo? {
        val responses = HashMap<String, String>()
        for (repo in repos) {
            runCatching {
                val request = okhttp3.Request.Builder().url("https://api.github.com/repos/$repo/releases/latest")
                    .header("Accept", "application/vnd.github+json").header("User-Agent", "WsMusic-updater").build()
                http.newCall(request).execute().use { response -> if (response.code == 200) responses[repo] = response.body.string() }
            }.onFailure { Device.log("Update check for $repo failed: ${it.message?.take(120)}") }
        }
        return choose(responses, current)
    }

    fun sha256Hex(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Downloads the installer to a temp folder and verifies its size and checksum; [onProgress] gets 0..1. */
    override fun download(info: UpdateInfo, onProgress: (Float) -> Unit): Path {
        val dir = Files.createTempDirectory("WsMusic-update-")
        val file = dir.resolve(info.assetName.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        try {
            // A dropped connection continues from where it stopped (up to 6 tries) instead of starting over.
            var done = 0L
            var total = info.sizeBytes
            var attempt = 0
            Files.newOutputStream(file).use { out ->
                while (true) {
                    val request = okhttp3.Request.Builder().url(info.downloadUrl).header("User-Agent", "WsMusic-updater")
                        .apply { if (done > 0) header("Range", "bytes=$done-") }.build()
                    val finished = runCatching {
                        http.newCall(request).execute().use { response ->
                            check(response.code == 200 || response.code == 206) { "Download failed: HTTP ${response.code}" }
                            if (done > 0 && response.code == 200) error("The server can't continue the download") // would restart from 0
                            if (total <= 0) total = done + (response.body.contentLength().takeIf { it > 0 } ?: 0)
                            response.body.byteStream().use { input ->
                                val buffer = ByteArray(128 * 1024)
                                while (true) {
                                    val n = input.read(buffer); if (n < 0) break
                                    out.write(buffer, 0, n); done += n
                                    if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                                }
                            }
                        }
                        total <= 0 || done >= total
                    }
                    if (finished.getOrDefault(false)) break
                    attempt++
                    val error = finished.exceptionOrNull()
                    Device.log("Update download stopped at $done of $total bytes (try $attempt): ${error?.message ?: "connection ended early"}")
                    if (attempt >= 6 || error?.message?.startsWith("Download failed") == true) throw error ?: IllegalStateException("The download is incomplete")
                    Thread.sleep(1000L * attempt)
                }
            }
            if (info.sizeBytes > 0) check(Files.size(file) == info.sizeBytes) { "The download is incomplete" }
            info.sha256?.let { expected -> check(sha256Hex(file) == expected) { "The download does not match its checksum, so it was discarded" } }
            return file
        } catch (e: Throwable) {
            runCatching { Files.deleteIfExists(file) }
            throw e
        }
    }

    /** Starts the downloaded installer. An .msi is installed silently by a hidden helper that then reopens the app. */
    override fun launchInstaller(file: Path) {
        val exe = appExe()
        if (!file.toString().endsWith(".msi", ignoreCase = true) || exe == null) {
            ProcessBuilder(installerCommand(file)).start()
            return
        }
        val dir = file.parent
        val script = dir.resolve("update.ps1")
        val version = Regex("""(\d+(?:\.\d+)+)""").find(file.fileName.toString())?.value
        Files.writeString(script, updateScript(appPids(), file, dir, exe, version))
        pendingFile().toFile().writeText("${file.fileName}|$dir")
        val helper = listOf(systemProgram("WindowsPowerShell/v1.0/powershell.exe"), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File", script.toString())
        startHelperOrInstaller(
            startHelper = { ProcessBuilder(helper).redirectErrorStream(true).redirectOutput(dir.resolve("helper.log").toFile()).start() },
            startInstaller = {
                runCatching { Files.deleteIfExists(pendingFile()) } // no helper will report a result
                ProcessBuilder(installerCommand(file)).start()
            },
        )
    }

    /**
     * The PowerShell helper that installs an .msi while the app is closed. It shows a small "Updating W's MUSIC" window
     * with a progress bar for the whole time; waits up to 20 s for the old app to close and then ends it if it is still
     * there (an old window that hangs must not keep the files locked, or run next to the new one); installs silently;
     * starts the new version with [LinkHandoff.AFTER_UPDATE]; and closes its window. ASCII only: Windows PowerShell
     * reads a script file without a BOM in the ANSI code page.
     */
    internal fun updateScript(pids: List<Long>, msi: Path, dir: Path, exe: Path, version: String?): String {
        fun q(p: Any) = "'" + p.toString().replace("'", "''") + "'"
        val ids = pids.joinToString(",").ifEmpty { "0" }
        val title = if (version != null) "Updating W's MUSIC to $version..." else "Updating W's MUSIC..."
        return """
            |${'$'}ErrorActionPreference = 'SilentlyContinue'
            |${'$'}script:oldIds = @($ids)
            |${'$'}script:started = Get-Date
            |${'$'}script:stage = 0
            |${'$'}script:msi = ${'$'}null
            |function Finish-Update {
            |    Set-Content -Path ${q(dir.resolve("result.txt"))} -Value ${'$'}script:code
            |    Start-Process -FilePath ${q(exe)} -ArgumentList '${LinkHandoff.AFTER_UPDATE}'
            |}
            |try {
            |    Add-Type -AssemblyName System.Windows.Forms, System.Drawing
            |    [System.Windows.Forms.Application]::EnableVisualStyles()
            |    ${'$'}form = New-Object System.Windows.Forms.Form
            |    ${'$'}form.Text = "W's MUSIC"
            |    ${'$'}form.ClientSize = New-Object System.Drawing.Size(380, 118)
            |    ${'$'}form.StartPosition = 'CenterScreen'
            |    ${'$'}form.FormBorderStyle = 'FixedDialog'
            |    ${'$'}form.ControlBox = ${'$'}false
            |    ${'$'}form.TopMost = ${'$'}true
            |    ${'$'}form.BackColor = [System.Drawing.Color]::FromArgb(18, 18, 20)
            |    ${'$'}form.ForeColor = [System.Drawing.Color]::FromArgb(242, 242, 242)
            |    ${'$'}form.Font = New-Object System.Drawing.Font('Segoe UI', 10)
            |    try { ${'$'}form.Icon = [System.Drawing.Icon]::ExtractAssociatedIcon(${q(exe)}) } catch {}
            |    ${'$'}title = New-Object System.Windows.Forms.Label
            |    ${'$'}title.Text = "$title"
            |    ${'$'}title.Font = New-Object System.Drawing.Font('Segoe UI Semibold', 11)
            |    ${'$'}title.SetBounds(20, 16, 340, 24)
            |    ${'$'}script:status = New-Object System.Windows.Forms.Label
            |    ${'$'}script:status.Text = 'Closing the old version...'
            |    ${'$'}script:status.ForeColor = [System.Drawing.Color]::FromArgb(168, 168, 173)
            |    ${'$'}script:status.SetBounds(20, 44, 340, 22)
            |    ${'$'}bar = New-Object System.Windows.Forms.ProgressBar
            |    ${'$'}bar.Style = 'Marquee'
            |    ${'$'}bar.MarqueeAnimationSpeed = 25
            |    ${'$'}bar.SetBounds(20, 78, 340, 14)
            |    ${'$'}form.Controls.AddRange(@(${'$'}title, ${'$'}script:status, ${'$'}bar))
            |    ${'$'}timer = New-Object System.Windows.Forms.Timer
            |    ${'$'}timer.Interval = 300
            |    ${'$'}timer.Add_Tick({
            |        if (${'$'}script:stage -eq 0) {
            |            ${'$'}alive = @(Get-Process -Id ${'$'}script:oldIds -ErrorAction SilentlyContinue)
            |            if (${'$'}alive.Count -gt 0 -and ((Get-Date) - ${'$'}script:started).TotalSeconds -lt 20) { return }
            |            ${'$'}alive | Stop-Process -Force -ErrorAction SilentlyContinue
            |            ${'$'}script:status.Text = 'Installing the new version...'
            |            ${'$'}script:stage = 1
            |            ${'$'}script:msi = Start-Process -FilePath 'msiexec.exe' -ArgumentList @('/i', ${q("\"$msi\"")}, '/qn', '/norestart', '/l*v', ${q("\"${dir.resolve("install.log")}\"")}) -PassThru
            |        } elseif (${'$'}script:stage -eq 1 -and (${'$'}script:msi -eq ${'$'}null -or ${'$'}script:msi.HasExited)) {
            |            ${'$'}script:stage = 2
            |            ${'$'}script:code = if (${'$'}script:msi -eq ${'$'}null) { -1 } else { ${'$'}script:msi.ExitCode }
            |            ${'$'}script:status.Text = 'Opening W''s MUSIC...'
            |            Finish-Update
            |            ${'$'}timer.Stop()
            |            ${'$'}form.Close()
            |        }
            |    })
            |    ${'$'}form.Add_Shown({ ${'$'}timer.Start() })
            |    [void]${'$'}form.ShowDialog()
            |} catch {
            |    # No window possible: do the same steps without one.
            |    Wait-Process -Id ${'$'}script:oldIds -Timeout 20
            |    Get-Process -Id ${'$'}script:oldIds -ErrorAction SilentlyContinue | Stop-Process -Force
            |    ${'$'}p = Start-Process -FilePath 'msiexec.exe' -ArgumentList @('/i', ${q("\"$msi\"")}, '/qn', '/norestart', '/l*v', ${q("\"${dir.resolve("install.log")}\"")}) -Wait -PassThru
            |    ${'$'}script:code = ${'$'}p.ExitCode
            |    Finish-Update
            |}
            |""".trimMargin()
    }

    /** The installer with its own window. */
    private fun installerCommand(file: Path): List<String> =
        if (file.toString().endsWith(".msi", ignoreCase = true)) listOf(systemProgram("msiexec.exe"), "/i", file.toString()) else listOf(file.toString())

    /**
     * A Windows program by its full path in System32: some PCs have a broken PATH, where starting it by name fails
     * ("Cannot run program powershell.exe"). The bare name if it isn't there.
     */
    fun systemProgram(path: String, systemRoot: String? = System.getenv("SystemRoot")): String =
        systemRoot?.let { java.io.File(it, "System32/$path") }?.takeIf { it.isFile }?.path ?: path.substringAfterLast('/')

    /** The silent update needs PowerShell; where it can't be started (removed or blocked), the normal installer opens instead. */
    fun startHelperOrInstaller(startHelper: () -> Unit, startInstaller: () -> Unit) {
        try {
            startHelper()
        } catch (e: java.io.IOException) {
            Device.log("Silent update can't start, opening the installer instead: ${e.message?.take(160)}")
            startInstaller()
        }
    }

    /**
     * First start after an update (the old version wrote update-pending.txt before it installed): any other
     * WsMusic.exe still running is the old version that hung while closing (1.3.5 and older could, and their updater
     * then started the new version next to it). Its files were replaced, so it is ended.
     */
    fun endOldCopiesAfterUpdate() {
        if (!Files.exists(pendingFile())) return
        val me = ProcessHandle.current()
        val mine = setOfNotNull(me.pid(), me.parent().orElse(null)?.pid())
        ProcessHandle.allProcesses()
            .filter { it.pid() !in mine && it.info().command().orElse("").endsWith("\\WsMusic.exe", ignoreCase = true) }
            .forEach { p -> Device.log("Ending the old W's MUSIC left from the update (pid ${p.pid()})"); runCatching { p.destroyForcibly() } }
    }

    override fun installsSilently(info: UpdateInfo): Boolean = info.assetName.endsWith(".msi", ignoreCase = true) && appExe() != null

    /** This process and its WsMusic.exe launcher parent: the installer can only replace the files once both have exited. */
    private fun appPids(): List<Long> {
        val me = ProcessHandle.current()
        val parent = me.parent().orElse(null)?.takeIf { p -> p.info().command().orElse("").endsWith("WsMusic.exe", ignoreCase = true) }
        return listOfNotNull(me.pid(), parent?.pid())
    }

    /** The installed WsMusic.exe that is running now; null when started another way (from the build, tests). */
    private fun appExe(): Path? = ProcessHandle.current().info().command().orElse(null)
        ?.let { Path.of(it) }?.takeIf { it.fileName.toString().equals("WsMusic.exe", ignoreCase = true) && Files.isRegularFile(it) }

    private fun pendingFile(): Path = Path.of(System.getenv("APPDATA") ?: System.getProperty("user.home"), "WsMusic", "update-pending.txt")

    /**
     * After a silent update the app starts again: says whether it worked (and cleans up the download). Null when
     * no update was pending.
     */
    override fun lastUpdateResult(): String? {
        val pending = pendingFile()
        if (!Files.exists(pending)) return null
        val dir = runCatching { Path.of(Files.readString(pending).substringAfter('|').trim()) }.getOrNull()
        runCatching { Files.delete(pending) }
        val code = dir?.let { runCatching { Files.readString(it.resolve("result.txt")).trim().toInt() }.getOrNull() }
        if (code == 0 || code == 3010) { runCatching { dir.toFile().deleteRecursively() }; return "W's MUSIC was updated to ${currentVersion()}" }
        Device.log("Silent update failed: msiexec exit code $code, log in $dir")
        return "The update didn't install (code ${code ?: "unknown"}). You can try again from the update button."
    }
}
