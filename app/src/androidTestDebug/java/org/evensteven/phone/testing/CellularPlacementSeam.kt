package org.evensteven.phone.testing

import android.net.Uri
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.service.UnifiedCallCoordinator
import java.lang.reflect.Field
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Installs the `UnifiedCallCoordinator` test-only cellular placement hook for one test.
 *
 * The hook is `internal @VisibleForTesting` on purpose: it is a test-only
 * seam, not app API. `androidTest` is a separate compilation module, so the
 * test reaches the backing field by reflection instead of widening the
 * production visibility. While installed, an Exact explicit-handle routing
 * case records the exact [PhoneAccountHandle] and Telecom extras the app
 * would have dialed with, and never calls TelecomManager. The install is
 * verified (non-null after set) so a test can fail closed instead of dialing.
 */
class CellularPlacementSeam private constructor(
    private val coordinator: UnifiedCallCoordinator,
    private val field: Field
) : AutoCloseable {

    /** One intercepted cellular placement, exactly as the app built it. */
    data class Attempt(
        val handle: PhoneAccountHandle,
        val uri: Uri,
        val extras: Bundle
    )

    private val attempts = CopyOnWriteArrayList<Attempt>()

    val recorded: List<Attempt> get() = attempts.toList()

    private fun record(handle: PhoneAccountHandle, uri: Uri, extras: Bundle) {
        attempts += Attempt(handle, uri, Bundle(extras))
    }

    override fun close() {
        field.set(coordinator, null)
    }

    companion object {
        /** Mirrors the production property name in UnifiedCallCoordinator. */
        private const val HOOK_FIELD = "cellularPlacementHookForTest"

        fun install(): CellularPlacementSeam {
            val coordinator = EvenStevenApp.instance.callCoordinator
            val field = findHookField()
            field.isAccessible = true
            check(field.get(coordinator) == null) {
                "cellular placement hook is already installed; a previous test leaked it"
            }
            val seam = CellularPlacementSeam(coordinator, field)
            val hook: (PhoneAccountHandle, Uri, Bundle) -> Unit = { handle, uri, extras ->
                seam.record(handle, uri, extras)
            }
            field.set(coordinator, hook)
            check(field.get(coordinator) != null) {
                "cellular placement hook did not install; refusing to run an exact-handle test"
            }
            return seam
        }

        private fun findHookField(): Field =
            UnifiedCallCoordinator::class.java.getDeclaredField(HOOK_FIELD)
    }
}
