package org.evensteven.phone.i18n;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Policy tests for every feature module's resources (no Android or Gradle needed). */
public class LanguagePolicyTest {
    private static void writeUtf8(Path path, String text) throws IOException {
        Files.write(path, text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static final String NS = "xmlns:android=\"http://schemas.android.com/apk/res/android\"";

    private static Path tempRes() throws IOException {
        return Files.createTempDirectory("evensteven-res");
    }

    private static void strings(Path res, String folder, String body) throws IOException {
        Path dir = res.resolve(folder);
        Files.createDirectories(dir);
        writeUtf8(dir.resolve("strings.xml"),
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>" + body + "</resources>\n");
    }

    private static void locales(Path res, String entries) throws IOException {
        Path dir = res.resolve("xml");
        Files.createDirectories(dir);
        writeUtf8(dir.resolve("locales_config.xml"),
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<locale-config " + NS + ">" + entries + "</locale-config>\n");
    }

    private static LanguagePolicy.Result audit(Path res, String... advertised) throws IOException {
        return LanguagePolicy.auditRes("feature-x", res, Set.of(advertised));
    }

    private static boolean has(LanguagePolicy.Result result, String kind) {
        return result.findings().stream().anyMatch(f -> f.kind().equals(kind));
    }

    @Test
    public void completeLocaleHasNoErrors() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"ok\">Hello %1$s</string>");
        strings(res, "values-de", "<string name=\"ok\">Hallo %1$s</string>");
        LanguagePolicy.Result result = audit(res, "en", "de");
        assertTrue(result.summary(), result.ok());
        assertEquals(Set.of("de"), result.present());
    }

    @Test
    public void missingKeyReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">A</string><string name=\"b\">B</string>");
        strings(res, "values-de", "<string name=\"a\">A</string>");
        assertTrue(has(audit(res, "en", "de"), "MISSING_KEY"));
    }

    @Test
    public void extraKeyReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">A</string>");
        strings(res, "values-de", "<string name=\"a\">A</string><string name=\"z\">Z</string>");
        assertTrue(has(audit(res, "en", "de"), "EXTRA_KEY"));
    }

    @Test
    public void blankValueReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">A</string>");
        strings(res, "values-de", "<string name=\"a\">   </string>");
        assertTrue(has(audit(res, "en", "de"), "BLANK_VALUE"));
    }

    @Test
    public void positionalArgumentMismatchReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">%1$s and %2$d</string>");
        strings(res, "values-de", "<string name=\"a\">%1$s und %2$s</string>");
        assertTrue(has(audit(res, "en", "de"), "ARGUMENT_MISMATCH"));
    }

    @Test
    public void reorderedPositionalArgumentsAreAllowed() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">%1$s has %2$d</string>");
        strings(res, "values-de", "<string name=\"a\">%2$d hat %1$s</string>");
        assertTrue(audit(res, "en", "de").ok());
    }

    @Test
    public void nonPositionalArgumentMismatchReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">%s has %d</string>");
        strings(res, "values-de", "<string name=\"a\">%s hat %s</string>");
        assertTrue(has(audit(res, "en", "de"), "ARGUMENT_MISMATCH"));
    }

    @Test
    public void mixedArgumentsReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">%1$s</string>");
        strings(res, "values-de", "<string name=\"a\">%s %1$s</string>");
        assertTrue(has(audit(res, "en", "de"), "MIXED_ARGUMENTS"));
    }

    @Test
    public void pluralQuantityMustBeCldrValid() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<plurals name=\"n\"><item quantity=\"other\">%d items</item></plurals>");
        strings(res, "values-ja", "<plurals name=\"n\"><item quantity=\"other\">%d 件</item><item quantity=\"one\">1 件</item></plurals>");
        assertTrue(has(audit(res, "en", "ja"), "INVALID_QUANTITY"));
    }

    @Test
    public void pluralMissingQuantityReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<plurals name=\"n\"><item quantity=\"one\">%d item</item><item quantity=\"other\">%d items</item></plurals>");
        strings(res, "values-de", "<plurals name=\"n\"><item quantity=\"other\">%d Dinge</item></plurals>");
        assertTrue(has(audit(res, "en", "de"), "MISSING_QUANTITY"));
    }

    @Test
    public void nonLocaleQualifierIsNotALocale() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">A</string>");
        strings(res, "values-night", "<string name=\"a\">A</string>");
        LanguagePolicy.Result result = audit(res, "en");
        assertTrue(result.ok());
        assertTrue(has(result, "NON_LOCALE_QUALIFIER"));
        assertTrue(result.present().isEmpty());
        assertTrue(LanguagePolicy.isLocaleQualifier("zh-rCN"));
        assertFalse(LanguagePolicy.isLocaleQualifier("night"));
        assertFalse(LanguagePolicy.isLocaleQualifier("v31"));
        assertFalse(LanguagePolicy.isLocaleQualifier("car"));
    }

    @Test
    public void discoverModulesHandlesGroovyAndKotlinSyntax() throws IOException {
        Path groovy = Files.createTempDirectory("root-groovy");
        writeUtf8(groovy.resolve("settings.gradle"), "include ':app'\ninclude ':feature-x'\n");
        assertEquals(java.util.List.of("app", "feature-x"), LanguagePolicy.discoverModules(groovy));
    }

    @Test
    public void pluralMustDefineOther() throws IOException {        Path res = tempRes();
        strings(res, "values", "<plurals name=\"n\"><item quantity=\"other\">%d items</item></plurals>");
        strings(res, "values-de", "<plurals name=\"n\"><item quantity=\"one\">%d Ding</item></plurals>");
        assertTrue(has(audit(res, "en", "de"), "MISSING_OTHER"));
    }

    @Test
    public void pluralArgumentsCompared() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<plurals name=\"n\"><item quantity=\"other\">%1$d items</item></plurals>");
        strings(res, "values-ru", "<plurals name=\"n\"><item quantity=\"other\">%1$s предметов</item></plurals>");
        assertTrue(has(audit(res, "en", "ru"), "ARGUMENT_MISMATCH"));
    }

    @Test
    public void bidiInEnglishDefaultReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">Hello \u200Fworld</string>");
        strings(res, "values-de", "<string name=\"a\">Hallo Welt</string>");
        assertTrue(has(audit(res, "en", "de"), "BIDI_IN_DEFAULT"));
    }

    @Test
    public void unbalancedBidiInLocaleReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">Hello</string>");
        strings(res, "values-ar", "<string name=\"a\">\u2067مرحبا</string>");
        assertTrue(has(audit(res, "en", "ar"), "UNBALANCED_BIDI"));
    }

    @Test
    public void longTextWarnedAndErrored() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">A</string>");
        strings(res, "values-de", "<string name=\"a\">" + "x".repeat(LanguagePolicy.LONG_TEXT_ERROR + 1) + "</string>");
        LanguagePolicy.Result result = audit(res, "en", "de");
        assertTrue(has(result, "LONG_TEXT"));
        assertEquals(1, result.errors().size());
    }

    @Test
    public void unadvertisedLocaleReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">A</string>");
        strings(res, "values-fr", "<string name=\"a\">A</string>");
        assertTrue(has(audit(res, "en"), "UNADVERTISED_LOCALE"));
    }

    @Test
    public void advertisedMissingLocaleReported() throws IOException {
        Path res = tempRes();
        strings(res, "values", "<string name=\"a\">A</string>");
        assertTrue(has(audit(res, "en", "de"), "MISSING_LOCALE"));
    }

    @Test
    public void moduleWithoutResourcesIsOnlyAWarning() throws IOException {
        Path module = Files.createTempDirectory("feature-empty");
        LanguagePolicy.Result result = LanguagePolicy.auditModule(module, Set.of("en"));
        assertTrue(result.ok());
        assertTrue(has(result, "NO_RESOURCES"));
    }

    @Test
    public void moduleOwnLocaleConfigOverridesInherited() throws IOException {
        Path module = Files.createTempDirectory("feature-own");
        Path res = module.resolve("src/main/res");
        strings(res, "values", "<string name=\"a\">A</string>");
        strings(res, "values-fr", "<string name=\"a\">A</string>");
        locales(res, "<locale android:name=\"en\"/><locale android:name=\"fr\"/>");
        assertTrue(LanguagePolicy.auditModule(module, Set.of("en")).ok());
    }

    @Test
    public void advertisedLocalesParsedFromNamespacedConfig() throws IOException {
        Path res = tempRes();
        locales(res, "<locale android:name=\"en\"/><locale android:name=\"zh-CN\"/>");
        assertEquals(Set.of("en", "zh-CN"), LanguagePolicy.advertisedLocales(res));
    }

    @Test
    public void discoverModulesFromSettings() throws IOException {
        Path root = Files.createTempDirectory("root");
        writeUtf8(root.resolve("settings.gradle.kts"),
                "rootProject.name = \"X\"\ninclude(\":app\")\ninclude(\":feature-api\")\n");
        assertEquals(java.util.List.of("app", "feature-api"), LanguagePolicy.discoverModules(root));
    }

    @Test
    public void localeNormalizationAndRtl() {
        assertEquals("he", LanguagePolicy.normalizeLocale("iw"));
        assertEquals("zh-CN", LanguagePolicy.normalizeLocale("zh-rCN"));
        assertEquals("es-419", LanguagePolicy.normalizeLocale("b+es+419"));
        assertTrue(LanguagePolicy.isRtlLocale("ar"));
        assertTrue(LanguagePolicy.isRtlLocale("he"));
        assertFalse(LanguagePolicy.isRtlLocale("de"));
    }
}
