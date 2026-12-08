package echopc

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

class UpdateScriptTest {
    private val script = Updater.updateScript(
        listOf(111, 222), Path.of("C:\\Users\\A B\\AppData\\WsMusic\\update\\WsMusic-1.3.6.msi"),
        Path.of("C:\\Users\\A B\\AppData\\WsMusic\\update"), Path.of("C:\\Program Files\\WsMusic\\WsMusic.exe"), "1.3.6",
    )

    @Test fun isPlainAsciiSoWindowsPowerShellReadsItRight() {
        assertTrue(script.all { it.code < 128 }, "non-ASCII character in the update script")
    }

    @Test fun waitsForTheOldAppThenEndsItInstallsAndReopensTheNewOne() {
        assertTrue("@(111,222)" in script)
        assertTrue("Stop-Process -Force" in script)
        assertTrue("'/qn'" in script)
        assertTrue("Start-Process -FilePath 'C:\\Program Files\\WsMusic\\WsMusic.exe' -ArgumentList '--after-update'" in script)
        assertTrue("Updating W's MUSIC" in script && "Version 1.3.6" in script)
    }
}
