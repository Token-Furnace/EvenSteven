package org.evensteven.phone.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Extends the language policy audit from :app to every feature module.
 *
 * The reusable engine lives in :feature-api ([LanguagePolicy]); this test proves the
 * app and each feature module keep English as default, advertise exactly the locales
 * they ship (no partial locales), and match keys, plurals and argument formats.
 * It also carries the negative controls (missing key, bidi, long text) and the
 * runtime handoff proposal for RTL, scaling and locale switches.
 */
class FeatureModuleLanguagePolicyTest {

    private fun projectRoot(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("settings.gradle.kts not found above ${File(".").absolutePath}")
    }

    @Test
    fun appResources_passFullLanguagePolicy() {
        val root = projectRoot()
        val appRes = File(root, "app/src/main/res").toPath()
        val advertised = LanguagePolicy.advertisedLocales(appRes)
        assertTrue("locales_config.xml must advertise locales", advertised.size >= 19)
        assertTrue("English must be advertised", advertised.contains("en"))
        val result = LanguagePolicy.auditRes("app", appRes, advertised)
        assertTrue(result.summary(), result.ok())
    }

    @Test
    fun everyFeatureModule_isAuditedWithoutErrors() {
        val root = projectRoot()
        val appRes = File(root, "app/src/main/res").toPath()
        val advertised = LanguagePolicy.advertisedLocales(appRes)
        val modules = LanguagePolicy.discoverModules(root.toPath())
        assertTrue("expected at least app and feature-api, got $modules", modules.containsAll(listOf("app", "feature-api")))
        for (name in modules) {
            val moduleDir = File(root, name).toPath()
            val result = LanguagePolicy.auditModule(moduleDir, advertised)
            assertTrue("$name: ${result.summary()}", result.ok())
        }
    }

    @Test
    fun noPartialLocales_anywhere() {
        val root = projectRoot()
        val advertised = LanguagePolicy.advertisedLocales(File(root, "app/src/main/res").toPath())
        for (name in LanguagePolicy.discoverModules(root.toPath())) {
            val res = File(root, "$name/src/main/res")
            if (!res.isDirectory) continue
            val result = LanguagePolicy.auditModule(File(root, name).toPath(), advertised)
            assertFalse("$name ships unadvertised locales: ${result.findings().filter { it.kind() == "UNADVERTISED_LOCALE" }}",
                result.findings().any { it.kind() == "UNADVERTISED_LOCALE" })
        }
    }

    @Test
    fun negativeControls_missingKey_bidi_longText_areCaught() {
        val res = Files.createTempDirectory("policy-negative").toFile()
        val default = File(res, "values").apply { mkdirs() }
        File(default, "strings.xml").writeText(
            "<resources><string name=\"kept\">Kept</string><string name=\"gap\">Gap</string>" +
                "<string name=\"rtl\">Hello \u200F world</string>" +
                "<string name=\"long\">${"x".repeat(1300)}</string></resources>"
        )
        val de = File(res, "values-de").apply { mkdirs() }
        File(de, "strings.xml").writeText(
            """<resources><string name="kept">Behalten</string></resources>"""
        )
        val result = LanguagePolicy.auditRes("negative", res.toPath(), setOf("en", "de"))
        val kinds = result.findings().map { it.kind() }.toSet()
        assertTrue("missing key not caught: $kinds", "MISSING_KEY" in kinds)
        assertTrue("bidi in default not caught: $kinds", "BIDI_IN_DEFAULT" in kinds)
        assertTrue("long text not caught: $kinds", "LONG_TEXT" in kinds)
    }

    @Test
    fun runtimeHandoffProposal_rtlScalingAndLocaleSwitch() {
        val rtl = LocaleHandoff.plan("ar", "en", 1.25f, true)
        assertEquals("rtl", rtl.layoutDirection)
        assertEquals(1.25f, rtl.fontScale, 0f)
        assertTrue(rtl.recreateRequired)
        val unsupported = LocaleHandoff.plan("ar", "en", 1.25f, false)
        assertEquals("ltr", unsupported.layoutDirection)
        val sameLocale = LocaleHandoff.plan("de-DE", "de-DE", 1f, true)
        assertFalse(sameLocale.recreateRequired)
        assertTrue(LocaleHandoff.plan("de-AT", "de-DE", 1f, true).recreateRequired)
        assertEquals(1f, sameLocale.fontScale, 0f)
    }
}
