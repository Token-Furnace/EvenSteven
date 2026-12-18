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
        assertTrue(window.contains("route_err_sip_engine_unavailable"))
        assertTrue(window.contains("_lastStrictError.value = msg"))
        assertTrue("single-lambda seam must be gone", !source.contains("createSipEngine"))
        assertTrue(
            "availability must not be hardcoded to the default kind",
            !window.contains("setOf(EngineSelection.currentKind)"),
        )
    }

    @Test
    fun appWiresLinphoneAndFailClosedBaresipFactories() {
        val app = listOf(
            File("src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
            File("app/src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
        ).first { it.exists() }.readText()
        assertTrue(app.contains("sipEngineFactories = mapOf("))
        assertTrue(app.contains("SipEngineKind.LINPHONE to"))
        // Issue #44: BARESIP factory is registered fail-closed — the native
        // library loads lazily at initialize(); without the staged pinned
        // build the selection surfaces Unavailable with no fallback.
        assertTrue(app.contains("SipEngineKind.BARESIP to"))
        assertTrue(app.contains("NativeBaresipDialogPort(NativeBaresipPort())"))
        // Delivery confinement (issue #45 F2): production factory MUST
        // inject the main-looper poster, never the inline default.
        assertTrue(
            "BARESIP factory must inject the main-looper eventPoster",
            app.contains("eventPoster"),
        )
    }

    // Issue #47: a FAILED engine construction must surface the localized
    // unavailable message exactly like the Unavailable branch (previously
    // only the throwable simple-name reached logs/account status), and
    // must never fall through to constructing another engine.
    @Test
    fun failedEngineConstructionSurfacesLocalizedUnavailableMessage() {
        val failedBranch = source.indexOf("CreateResult.Failed ->")
        assertTrue("missing Failed branch", failedBranch >= 0)
        val window = source.substring(failedBranch, minOf(source.length, failedBranch + 900))
        assertTrue(
            "Failed branch must publish the localized unavailable message",
            window.contains("route_err_sip_engine_unavailable"),
        )
        assertTrue(
            "Failed branch must set the strict-error state",
            window.contains("_lastStrictError.value = msg"),
        )
        assertTrue(
            "Failed branch keeps the sanitized category in logs only",
            window.contains("Engine init error:"),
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
}
