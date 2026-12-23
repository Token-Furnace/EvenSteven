package org.evensteven.phone.scamcheck

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** ES-PEI23 restore-screen copy pin: online lookups are OFF after a restore. */
class ScamCallCheckRestoreCopyTest {

    @Test fun restoreScreenSaysLookupsOff() {
        val ui = File("src/main/java/org/evensteven/phone/ui/settings/SettingsBackupUi.kt").readText()
        assertTrue(ui.contains("restore_done_lookups_off"))
        val base = File("src/main/res/values/strings.xml").readText()
        assertTrue(base.contains("Online lookups are OFF after a restore."))
    }
}
