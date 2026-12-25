package org.evensteven.phone.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * D4 regression coverage for RemoteControlAppServer.isEnabledNow() marker
 * fallback. The full start()-with-bind-failure path needs android.util.Log
 * (not mocked in this module's host-side unit tests), so the marker fallback
 * is exercised against the remembered-dir field and the start()/stop()
 * wiring is pinned on the source (same pattern as FullScreenIntentCompatTest).
 */
class RemoteControlAppServerTest {

    private fun setRememberedFilesDir(dir: File?) {
        RemoteControlAppServer.isEnabledNow() // ensure the object is initialized
        val field = RemoteControlAppServer::class.java.getDeclaredField("rememberedFilesDir")
        field.isAccessible = true
        field.set(null, dir)
    }

    private fun mainSource(): String = listOf(
        File("src/remoteControlFull/java/org/evensteven/phone/remote/RemoteControlAppServer.kt"),
        File("app/src/remoteControlFull/java/org/evensteven/phone/remote/RemoteControlAppServer.kt")
    ).first { it.exists() }.readText()

    @Test
    fun isEnabledNow_fallsBackToMarkerFromRememberedFilesDir() {
        val filesDir = Files.createTempDirectory("es-rc-enabled").toFile()
        try {
            RemoteControlAppServer.stop()
            assertFalse(RemoteControlAppServer.isEnabledNow())

            setRememberedFilesDir(filesDir)
            assertFalse("no marker yet", RemoteControlAppServer.isEnabledNow())

            val dir = File(filesDir, RemoteControlKeyLoader.DIR_NAME)
            assertTrue(dir.mkdirs())
            assertTrue(File(dir, RemoteControlKeyLoader.ENABLED_MARKER_NAME).createNewFile())
            assertTrue("marker enables without running hooks", RemoteControlAppServer.isEnabledNow())

            RemoteControlAppServer.stop()
            assertFalse("stop() clears the remembered dir", RemoteControlAppServer.isEnabledNow())
        } finally {
            RemoteControlAppServer.stop()
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun startRemembersFilesDirBeforeBind() {
        val source = mainSource()
        val startBody = source.substringAfter("fun start(").substringBefore("private fun startTailnetRelayWatch")
        val remember = startBody.indexOf("rememberedFilesDir = filesDir")
        val bind = startBody.indexOf("val started = server.start()")
        assertTrue("start() must remember filesDir", remember >= 0)
        assertTrue("filesDir must be remembered before the bind attempt", bind > remember)
        val stopBody = source.substringAfter("fun stop()").substringBefore("class RemoteControlFileHooks")
        assertTrue("stop() must clear rememberedFilesDir", stopBody.contains("rememberedFilesDir = null"))
    }
}
