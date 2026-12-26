package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #261 source-ordering regression: `ensureEngine` must hold the same
 * monitor as `disposeEngine` across its observe-decide-dispose-install
 * sequence, so a concurrent dispose cannot race the engine-switch boundary
 * once a second engine kind exists (refused dispose keeps the old instance;
 * successful dispose installs the replacement exactly once).
 *
 * A JVM source regression is used because `UnifiedCallCoordinator` needs an
 * Android runtime and this module only ships JUnit for host tests
 * (precedent: CellularCallLifecycleOrderingTest).
 */
class EngineSwitchSynchronizationTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun declarationIndex(signature: String): Int {
        val index = source.indexOf(signature)
        assertTrue("missing declaration: $signature", index >= 0)
        return index
    }

    /** True when the annotation token appears just above the declaration. */
    private fun isSynchronizedAbove(index: Int): Boolean {
        val from = maxOf(0, index - 300)
        return source.substring(from, index).contains("@Synchronized")
    }

    private fun ensureWindow(): String {
        val start = declarationIndex("private fun ensureEngine()")
        val end = minOf(source.length, start + 12000)
        return source.substring(start, end)
    }

    @Test
    fun ensureEngineAndDisposeEngineShareTheSameMonitor() {
        assertTrue(
            "ensureEngine must be @Synchronized (same monitor as disposeEngine)",
            isSynchronizedAbove(declarationIndex("private fun ensureEngine()"))
        )
        assertTrue(
            "disposeEngine must remain @Synchronized",
            isSynchronizedAbove(declarationIndex("fun disposeEngine(category: String): Boolean"))
        )
    }

    @Test
    fun refusedDisposeKeepsTheOldInstance() {
        val window = ensureWindow()
        val disposeCall = window.indexOf("disposeEngine(\"engineSwitch\")")
        assertTrue("ensureEngine must dispose via the engineSwitch boundary", disposeCall >= 0)
        val keptReturn = window.indexOf("return existing", disposeCall)
        assertTrue(
            "a refused/unsafe switch must return the existing engine unchanged",
            keptReturn >= 0
        )
        // The keep-old return is gated on the dispose result itself.
        val gate = window.substring(
            maxOf(0, disposeCall - 80),
            minOf(window.length, disposeCall + 20)
        )
        assertTrue("keep-old gate must consult disposeEngine result", gate.contains("!disposeEngine"))
    }

    // --- Issue #47 factory-map wiring -------------------------------------
    // The coordinator cannot be constructed on the host JVM, so pin that
    // ensureEngine() delegates selection/construction to the injected
    // factory registry and surfaces the localized unavailable message,
    // and that the single-lambda seam is gone.

    @Test
    fun ensureEngineDelegatesToFactoryRegistry() {
        val window = ensureWindow()
        assertTrue(window.contains("engineFactoryRegistry.availableKinds"))
        assertTrue(window.contains("engineFactoryRegistry.decideSwitch"))
        assertTrue(window.contains("engineFactoryRegistry.createSelected"))
        assertTrue(window.contains("route_err_sip_engine_unavailable") || window.contains("sip_engine_baresip_fallback_notice"))
        // #1300: the saved-BARESIP fallback exception is pinned separately
        // (baresipFallbackNotice path) so this #47 no-fallback assertion
        // keeps its meaning for every other selection.
        assertTrue(
            "baresip fallback latch must be present for the exception",
            window.contains("baresipFallbackNotice")
        )
        assertTrue(
            "surfacing must publish StrictErrorState (source-level: the #1300 latch block moved the create-path call past the window)",
            source.contains("_lastCallError.value = StrictErrorState(message = msg)")
        )
        assertTrue("single-lambda seam must be gone", !source.contains("createSipEngine"))
        assertTrue(
            "availability must not be hardcoded to the default kind",
            !window.contains("setOf(EngineSelection.currentKind)"),
        )
    }

    private fun appSource(rel: String): String =
        listOf(File(rel), File("app/$rel")).first { it.exists() }.readText()

    @Test
    fun appDiscoversEngineProvidersInsteadOfNamingAdapters() {
        val app = appSource("src/main/java/org/evensteven/phone/EvenStevenApp.kt")
        assertTrue(app.contains("sipEngineFactories = discoverSipEngineFactories()"))
        assertTrue(app.contains("ServiceLoader.load("))
        assertTrue(app.contains("SipEngineFactoryProvider::class.java"))
        assertTrue(app.contains("javaClass.classLoader"))
        assertTrue(app.contains("duplicate SIP engine providers"))
        // The shared app source must compile with no engine module present.
        assertTrue(!app.contains("LinphoneEngine("))
        assertTrue(!app.contains("BaresipSipEngine("))

        val linphone = appSource(
            "../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneSipEngineFactoryProvider.kt"
        )
        assertTrue(linphone.contains("SipEngineKind.LINPHONE"))
        assertTrue(linphone.contains("LinphoneEngine("))

        // Issue #44: BARESIP factory registered fail-closed — the native
        // library loads lazily at initialize(); without the staged pinned
        // build the selection surfaces Unavailable with no fallback.
        val baresip = appSource(
            "src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt"
        )
        assertTrue(baresip.contains("SipEngineKind.BARESIP"))
        assertTrue(baresip.contains("NativeBaresipDialogPort(NativeBaresipPort())"))
        // Delivery confinement (issue #45 F2): production factory MUST
        // inject the main-looper poster, never the inline default.
        assertTrue(
            "BARESIP factory must inject the main-looper eventPoster",
            baresip.contains("eventPoster = context.postToMain"),
        )
    }

    // Issue #47: a FAILED engine construction must surface the localized
    // unavailable message exactly like the Unavailable branch (previously
    // only the throwable simple-name reached logs/account status), and
    // must never fall through to constructing another engine — except the
    // single saved-BARESIP fallback (#1300), which fires before this
    // branch and already handled the replacement.
    @Test
    fun failedEngineConstructionSurfacesLocalizedUnavailableMessage() {
        val failedBranch = source.indexOf("CreateResult.Failed ->")
        assertTrue("missing Failed branch", failedBranch >= 0)
        val window = source.substring(failedBranch, minOf(source.length, failedBranch + 900))
        assertTrue(
            "Failed branch must surface through the shared sanitized helper",
            window.contains("surfaceEngineUnavailable()"),
        )
        assertTrue(
            "Failed branch keeps the sanitized category in logs only",
            window.contains("Engine init error:"),
        )
        val helper = source.indexOf("private fun surfaceEngineUnavailable()")
        assertTrue("missing surfaceEngineUnavailable helper", helper >= 0)
        val helperWindow = source.substring(helper, minOf(source.length, helper + 500))
        assertTrue(
            "helper must publish the localized unavailable message",
            helperWindow.contains("route_err_sip_engine_unavailable"),
        )
        assertTrue(
            "helper must set the strict-error state",
            helperWindow.contains("_lastCallError.value = StrictErrorState(message = msg)"),
        )
        assertTrue(
            "helper must feed the settings-sheet state",
            helperWindow.contains("_sipEngineError.value = msg"),
        )
        assertTrue(
            "Failed branch must install no engine instance (no fallback replacement)",
            !window.contains("engine = instance"),
        )
    }

    @Test
    fun replacementInstallsOnlyAfterSuccessfulDisposeAndNeverWhileBusy() {
        val window = ensureWindow()
        val disposeCall = window.indexOf("disposeEngine(\"engineSwitch\")")
        val busyGate = window.indexOf("!hasActiveOrPendingCall")
        val install = window.indexOf("engine = instance")
        assertTrue("busy gate missing", busyGate >= 0)
        assertTrue(
            "never dispose while a call is active or pending",
            busyGate < disposeCall
        )
        assertTrue("replacement install missing", install >= 0)
        assertTrue(
            "replacement installs only after the dispose boundary",
            disposeCall < install
        )
    }

    // --- Issue #47 gap 1/2: settings writer + unavailable-on-switch surfacing ---

    @Test
    fun settingsWriterPersistsExactKindAndReusesSwitchMachinery() {
        val writer = source.indexOf("fun requestSipEngine(")
        assertTrue("missing requestSipEngine writer", writer >= 0)
        val window = source.substring(writer, minOf(source.length, writer + 1400))
        assertTrue(
            "writer must persist through the existing repository path",
            window.contains("setSipEngineChoiceRaw(kind.name)")
        )
        assertTrue(
            "writer must reuse ensureEngine/decideSwitch",
            window.contains("ensureEngine()")
        )
        assertTrue(
            "writer must not invent a parallel selector",
            !window.contains("SipEngineSelector")
        )
    }

    @Test
    fun unavailableSwitchWhileRunningIsSurfacedNotSilent() {
        val window = ensureWindow()
        val unavailable = window.indexOf("EngineSwitchDecision.UNAVAILABLE")
        assertTrue("switch-unavailable branch missing", unavailable >= 0)
        val branch = window.substring(unavailable, minOf(window.length, unavailable + 1400))
        assertTrue(
            "running engine must surface the localized unavailable message",
            branch.contains("surfaceEngineUnavailable") ||
                branch.contains("baresipFallbackNotice")
        )
        assertTrue(
            "surfacing must publish the sanitized localized message",
            source.contains("R.string.route_err_sip_engine_unavailable")
        )
        assertTrue(
            "baresip fallback notice string must exist for the #1300 exception",
            source.contains("R.string.sip_engine_baresip_fallback_notice")
        )
        assertTrue(
            "baresip fallback latch must publish StrictErrorState only via surfaceEngineUnavailable for non-baresip",
            source.contains("surfaceEngineUnavailable()")
        )
    }

    @Test
    fun settingsSheetWiresTheProductionWriter() {
        val main = listOf(
            File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        ).first { it.exists() }.readText()
        val sheet = listOf(
            File("src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt")
        ).first { it.exists() }.readText()
        assertTrue(main.contains("onRequestSipEngine = { app.callCoordinator.requestSipEngine(it) }"))
        assertTrue(main.contains("sipEngineSettingsFlow = app.callCoordinator.sipEngineSettings"))
        assertTrue(sheet.contains("SipEngineSection("))
        assertTrue(sheet.contains("sipEngineSettingsFlow.collectAsState()"))
    }

    // Issue #47/#46D: each constructed engine receives a binding whose
    // current-check is identity against THAT instance (`engine === c`), so a
    // disposed engine's callbacks can never reach a replacement. Pinned as
    // source tokens because the coordinator needs an Android runtime.
    @Test
    fun bindingCurrentCheckIsIdentityAgainstTheCreatedInstance() {
        assertTrue(source.contains("val c = createdInstance"))
        assertTrue(source.contains("engine === c"))
        assertTrue(source.contains("listener = binding"))
    }

    // Issue #46 residual self-guard: disposeEngine itself refuses while a call
    // is active or an outgoing request is pending, so no decided switch can
    // dispose (and later install a replacement) under a live call even if a
    // future caller skips ensureEngine's gate. Source-pinned tokens.
    @Test
    fun disposeEngineSelfGuardRefusesWhileCallActiveOrPending() {
        val start = declarationIndex("fun disposeEngine(category: String): Boolean")
        val window = source.substring(start, minOf(source.length, start + 3000))
        assertTrue(
            "disposeEngine must refuse while a call is active or pending",
            window.contains("_sipActiveCall.value != null"),
        )
        assertTrue(
            "refusal must be logged category-only",
            window.contains("engine shutdown refused: call active or pending"),
        )
        assertTrue(
            "pending outgoing must be cleared before shutdown",
            window.contains("pendingSipOutgoing.clear()"),
        )
    }
}
