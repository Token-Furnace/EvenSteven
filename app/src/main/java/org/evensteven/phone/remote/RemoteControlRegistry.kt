package org.evensteven.phone.remote

import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import org.evensteven.phone.EvenStevenApp
import org.evensteven.remotecontrol.SeenScreenSnapshot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The currently-foreground Compose host registered for remote-control
 * capture/dispatch (#489 W2/W3). Activities register one host for their
 * composition lifetime; the newest registration wins, and closing an
 * older registration never unregisters a newer host.
 */
class RemoteControlHost(
    val activityName: String,
    val activeTab: () -> String?,
    val openDialogs: () -> List<String>,
    val semanticsRoot: () -> SemanticsNode?,
    val keyView: () -> View?,
)

/**
 * Process-wide registry decoupling the transport (W1/W5, any thread)
 * from the foreground Compose host (#489 MVP): `seen` capture and
 * `act` dispatch are offered here as typed entries the loopback/tsnet
 * servers call, with main-thread hops built in.
 *
 * Threading contract: [captureSeen] runs on the main thread
 * (semantics tree reads). Transport threads must use
 * [captureSeenOnMain], which hops to the main
 * looper and wait up to a timeout; a timeout is reported as
 * [RemoteControlExecution.Unavailable] / null, never a partial action.
 *
 * [sessionActive] is owned by the transport/indicator lanes (W1/W4):
 * they set it while a signed session is being served; `seen` snapshots
 * stamp it into `remoteControlActive`.
 */
object RemoteControlRegistry {

    @Volatile
    var sessionActive: Boolean = false

    // Registration stack: activities register a base host, screens with
    // richer dialog state register on top; closing the top registration
    // re-exposes the host below instead of dropping to none.
    private val hostStack = ArrayDeque<RemoteControlHost>()

    fun interface Registration {
        fun close()
    }

    fun register(candidate: RemoteControlHost): Registration {
        synchronized(hostStack) { hostStack.addLast(candidate) }
        return Registration {
            synchronized(hostStack) { hostStack.remove(candidate) }
        }
    }

    fun currentHost(): RemoteControlHost? =
        synchronized(hostStack) { hostStack.lastOrNull() }

    // ---- main-thread entry points ----

    fun captureSeen(): SeenScreenSnapshot? {
        val current = currentHost() ?: return null
        val root = current.semanticsRoot()?.toSeenNode() ?: return null
        val app = try {
            EvenStevenApp.instance
        } catch (e: UninitializedPropertyAccessException) {
            return null
        }
        val settings = app.settingsRepository.current
        return SeenScreenSnapshot(
            capturedAtMs = System.currentTimeMillis(),
            activityName = current.activityName,
            activeTab = runCatching { current.activeTab() }.getOrNull(),
            openDialogs = runCatching { current.openDialogs() }.getOrDefault(emptyList()),
            remoteControlActive = sessionActive,
            callState = SeenStateMapper.callState(app.callCoordinator.callState.value),
            accounts = SeenStateMapper.accounts(
                accounts = app.sipAccountRepository.accounts.value,
                statuses = app.callCoordinator.accountStatuses.value,
            ),
            root = root,
            lines = SeenStateMapper.lines(
                snapshot = app.callCoordinator.availableLines.value,
                selectedLineId = settings.selectedLineId,
            ),
            selectedLineId = SeenStateMapper.selectedLineKey(settings.selectedLineId),
            pathProfile = SeenStateMapper.pathProfile(
                settings = settings,
                embeddedTailscaleState =
                    app.embeddedTailscaleManager.status.value.state.name,
            ),
            sipEngineChoice = settings.sipEngineChoiceRaw,
        )
    }

    // ---- any-thread entry points (main-looper hop) ----

    fun captureSeenOnMain(timeoutMs: Long = 2_000L): SeenScreenSnapshot? {
        if (Looper.myLooper() == Looper.getMainLooper()) return captureSeen()
        return hopToMain(timeoutMs) { captureSeen() }
    }

    private fun <T> hopToMain(timeoutMs: Long, block: () -> T): T? {
        val result = AtomicReference<T?>()
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                result.set(block())
            } catch (e: Exception) {
                result.set(null)
            } finally {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result.get()
    }
}

/**
 * Registers the enclosing activity's Compose host for remote-control
 * capture/dispatch for the composition lifetime (#489 W2/W3). The
 * semantics root is read lazily at capture time from the live
 * the AndroidComposeView (unmerged tree, matching the seen adapter);
 * [activeTab]/[openDialogs] lambdas are re-read through
 * [rememberUpdatedState] so activity state changes are seen without
 * re-registering.
 *
 * The semantics owner is reached reflectively: `AndroidComposeView`
 * is `@InternalComposeUiApi` in Compose 1.7 (verified by javap — the
 * getter is public bytecode but the Kotlin class is internal), and
 * there is no public `LocalSemanticsOwner` in 1.7. The reflective
 * `getSemanticsOwner` call falls back to null (capture unavailable)
 * on any mismatch instead of failing composition.
 */
@Composable
fun RegisterRemoteControlHost(
    activityName: String,
    activeTab: () -> String?,
    openDialogs: () -> List<String>,
) {
    val view = LocalView.current
    val tabState = rememberUpdatedState(activeTab)
    val dialogsState = rememberUpdatedState(openDialogs)
    DisposableEffect(view) {
        val host = RemoteControlHost(
            activityName = activityName,
            activeTab = { tabState.value() },
            openDialogs = { dialogsState.value() },
            semanticsRoot = { semanticsRootOf(view) },
            keyView = { view },
        )
        val registration = RemoteControlRegistry.register(host)
        onDispose { registration.close() }
    }
}


private fun semanticsRootOf(view: View): SemanticsNode? {
    val owner = runCatching {
        val method = view.javaClass.methods.firstOrNull { it.name == "getSemanticsOwner" }
            ?: return null
        method.invoke(view) as? SemanticsOwner
    }.getOrNull() ?: return null
    return owner.unmergedRootSemanticsNode
}
