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
import org.evensteven.remotecontrol.RemoteControlActionPlanner
import org.evensteven.remotecontrol.RemoteControlActionPlan
import org.evensteven.remotecontrol.RemoteControlActionRequest
import org.evensteven.remotecontrol.RemoteControlAuditOutcome
import org.evensteven.remotecontrol.RemoteControlActionKind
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

/** Outcome of [RemoteControlRegistry.execute] (main-thread entry points). */
sealed class RemoteControlExecution {
    data class SeenCaptured(val snapshot: SeenScreenSnapshot) : RemoteControlExecution()
    data class TapPerformed(val nodeId: String) : RemoteControlExecution()
    data class TextPerformed(val nodeId: String) : RemoteControlExecution()
    data class KeyPerformed(val key: String) : RemoteControlExecution()
    data class DtmfPerformed(val nodeId: String, val digit: Char) : RemoteControlExecution()

    /** Plan or executor refused; [reason] is stable wire vocabulary. */
    data class Rejected(val reason: String) : RemoteControlExecution() {
        fun auditOutcome(): RemoteControlAuditOutcome =
            if (reason == RemoteControlActionPlan.Reason.EMERGENCY_NUMBER.name) {
                RemoteControlAuditOutcome.REJECTED_EMERGENCY
            } else {
                RemoteControlAuditOutcome.REJECTED_MALFORMED
            }
    }

    /** No host registered, semantics root unavailable, or main-thread hop timed out. */
    data object Unavailable : RemoteControlExecution()
}

/**
 * Process-wide registry decoupling the transport (W1/W5, any thread)
 * from the foreground Compose host (#489 MVP): `seen` capture and
 * `act` dispatch are offered here as typed entries the loopback/tsnet
 * servers call, with main-thread hops built in.
 *
 * Threading contract: [captureSeen] / [execute] run on the main thread
 * (semantics tree reads + KeyEvent dispatch). Transport threads must
 * use [captureSeenOnMain] / [executeOnMain], which hop to the main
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

    fun execute(request: RemoteControlActionRequest): RemoteControlExecution {
        if (request.kind == RemoteControlActionKind.SEEN) {
            val snapshot = captureSeen() ?: return RemoteControlExecution.Unavailable
            return RemoteControlExecution.SeenCaptured(snapshot)
        }
        val current = currentHost() ?: return RemoteControlExecution.Unavailable
        val snapshot = captureSeen() ?: return RemoteControlExecution.Unavailable
        val root = current.semanticsRoot() ?: return RemoteControlExecution.Unavailable
        // SAFETY GATE layer 2 activation (#489 P5, arch-core PR #539):
        // mark the whole dispatch remote-originated so placeCall refuses
        // emergency dials reached through stored-number row taps (the
        // planner cannot see the row's number). Touch dispatch never
        // enters here, so manual emergency dialing is unchanged.
        // RemoteControlDispatchContext.kt is vendored verbatim from
        // #539 (same path/content — dedupe at merge).
        return RemoteControlDispatchContext.withRemoteDispatch {
            dispatchPlanned(current, snapshot, root, request)
        }
    }

    private fun dispatchPlanned(
        current: RemoteControlHost,
        snapshot: SeenScreenSnapshot,
        root: SemanticsNode,
        request: RemoteControlActionRequest,
    ): RemoteControlExecution {
        return when (val plan = RemoteControlActionPlanner.plan(snapshot, request)) {
            is RemoteControlActionPlan.Seen ->
                RemoteControlExecution.SeenCaptured(snapshot)
            is RemoteControlActionPlan.Rejected ->
                RemoteControlExecution.Rejected(plan.reason.name)
            is RemoteControlActionPlan.Tap ->
                when (RemoteControlSemanticsExecutor.dispatchTap(root, plan.nodeId)) {
                    RemoteControlSemanticsExecutor.TapOutcome.PERFORMED ->
                        RemoteControlExecution.TapPerformed(plan.nodeId)
                    RemoteControlSemanticsExecutor.TapOutcome.NOT_FOUND ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_FOUND.name,
                        )
                    RemoteControlSemanticsExecutor.TapOutcome.NOT_CLICKABLE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE.name,
                        )
                    RemoteControlSemanticsExecutor.TapOutcome.ACTION_RETURNED_FALSE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE.name,
                        )
                }
            is RemoteControlActionPlan.SetText ->
                when (
                    RemoteControlSemanticsExecutor.dispatchSetText(
                        root,
                        plan.nodeId,
                        plan.text,
                    )
                ) {
                    RemoteControlSemanticsExecutor.TextOutcome.PERFORMED ->
                        RemoteControlExecution.TextPerformed(plan.nodeId)
                    RemoteControlSemanticsExecutor.TextOutcome.NOT_FOUND ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_FOUND.name,
                        )
                    RemoteControlSemanticsExecutor.TextOutcome.NOT_EDITABLE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE.name,
                        )
                    RemoteControlSemanticsExecutor.TextOutcome.ACTION_RETURNED_FALSE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE.name,
                        )
                }
            is RemoteControlActionPlan.KeyPress -> {
                val view = current.keyView() ?: return RemoteControlExecution.Unavailable
                if (RemoteControlSemanticsExecutor.dispatchKey(view, plan.key)) {
                    RemoteControlExecution.KeyPerformed(plan.key)
                } else {
                    RemoteControlExecution.Rejected(
                        RemoteControlActionPlan.Reason.INVALID_REQUEST.name,
                    )
                }
            }
            is RemoteControlActionPlan.Dtmf ->
                when (RemoteControlSemanticsExecutor.dispatchTap(root, plan.nodeId)) {
                    RemoteControlSemanticsExecutor.TapOutcome.PERFORMED ->
                        RemoteControlExecution.DtmfPerformed(plan.nodeId, plan.digit)
                    RemoteControlSemanticsExecutor.TapOutcome.NOT_FOUND ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_FOUND.name,
                        )
                    RemoteControlSemanticsExecutor.TapOutcome.NOT_CLICKABLE,
                    RemoteControlSemanticsExecutor.TapOutcome.ACTION_RETURNED_FALSE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE.name,
                        )
                }
        }
    }

    // ---- any-thread entry points (main-looper hop) ----

    fun captureSeenOnMain(timeoutMs: Long = 2_000L): SeenScreenSnapshot? {
        if (Looper.myLooper() == Looper.getMainLooper()) return captureSeen()
        return hopToMain(timeoutMs) { captureSeen() }
    }

    fun executeOnMain(
        request: RemoteControlActionRequest,
        timeoutMs: Long = 2_000L,
    ): RemoteControlExecution {
        if (Looper.myLooper() == Looper.getMainLooper()) return execute(request)
        return hopToMain(timeoutMs) { execute(request) }
            ?: RemoteControlExecution.Unavailable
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
