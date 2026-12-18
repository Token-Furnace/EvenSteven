package org.evensteven.phone.feature

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import org.evensteven.feature.AvailabilityDetail
import org.evensteven.feature.BundledFeatures
import org.evensteven.feature.FeatureAttempt
import org.evensteven.feature.FeatureAvailability
import org.evensteven.feature.FeatureAvailabilitySource
import org.evensteven.feature.FeatureEvent
import org.evensteven.feature.FeatureFailure
import org.evensteven.feature.FeatureInstaller
import org.evensteven.feature.FeatureListener
import org.evensteven.feature.FeatureManager
import org.evensteven.feature.FeatureRecord
import org.evensteven.feature.FeatureRecordCodec
import org.evensteven.feature.FeatureStarter
import org.evensteven.feature.FeatureStateStore
import org.evensteven.feature.OptionalFeature
import org.evensteven.feature.SerialExecutor

/**
 * App-side adapters wiring the pure `:feature-api` [FeatureManager] into the
 * running app (issue #13). The state machine, restart reconciliation and
 * read model already live in feature-api with exhaustive JVM tests; this
 * file only supplies the platform pieces the manager cannot own:
 * durable storage, a build-flag availability probe, fail-closed
 * installer/starter stubs for build-bundled features, and a serial
 * executor. No download mechanism exists or is invented here: bundled
 * presence comes from the probe/adoption path, never from install.
 */

/** Durable [FeatureStateStore] over SharedPreferences via the pure codec. */
class SharedPreferencesFeatureStateStore(context: Context) : FeatureStateStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(feature: OptionalFeature): FeatureRecord? =
        prefs.getString(feature.name, null)?.let { FeatureRecordCodec.decode(it) }

    override fun save(record: FeatureRecord) {
        // commit(): write-ahead state must survive process death before any
        // side effect the manager commits for it.
        val persisted = prefs.edit()
            .putString(record.feature.name, FeatureRecordCodec.encode(record))
            .commit()
        if (!persisted) {
            // Log-and-continue (#13 audit): throwing here would crash the
            // main thread at launch (persist() runs inside construction);
            // silently dropping voids the write-ahead guarantee. Surface
            // it; reconciliation re-derives state from the probe on restart.
            Log.e(TAG, "feature state not persisted: ${record.feature.name}")
        }
    }

    private companion object {
        const val PREFS_NAME = "feature_state"
        const val TAG = "FeatureStateStore"
    }
}

/**
 * Build-flag availability probe (issue #24 truth table): a bundled feature
 * reports a present, verified artifact; an omitted one reports
 * [AvailabilityDetail.NOT_BUNDLED]. Nothing is ever installable at runtime
 * and no runtime is claimed running — a dead process therefore never
 * restores READY on faith during reconciliation.
 */
class BundledFeatureAvailabilitySource(
    private val fdroidWithoutAmr: Boolean,
    private val smsRoleProof: Boolean,
    private val embeddedTailscaleBundled: Boolean = true,
) : FeatureAvailabilitySource {

    override fun snapshot(feature: OptionalFeature): FeatureAvailability {
        val bundled = BundledFeatures.isBundled(
            feature,
            fdroidWithoutAmr = fdroidWithoutAmr,
            smsRoleProof = smsRoleProof,
            embeddedTailscaleBundled = embeddedTailscaleBundled,
        )
        return if (bundled) {
            FeatureAvailability(
                installable = false,
                artifactPresent = true,
                artifactVerified = true,
                running = false,
                detail = AvailabilityDetail.OK,
            )
        } else {
            FeatureAvailability(
                installable = false,
                artifactPresent = false,
                artifactVerified = false,
                running = false,
                detail = AvailabilityDetail.NOT_BUNDLED,
            )
        }
    }
}

/**
 * Fail-closed installer: there is no runtime download mechanism for
 * bundled features, so an install attempt always reports
 * [FeatureFailure.INSTALL_FAILED] and never touches storage outside the
 * manager's own write-ahead record. Cleanup is a no-op because the
 * bundled artifact is part of the APK itself.
 */
class BundledFeatureInstaller : FeatureInstaller {

    override fun install(attempt: FeatureAttempt, report: (FeatureEvent) -> Unit) {
        report(FeatureEvent.InstallErr(attempt, FeatureFailure.INSTALL_FAILED))
    }

    override fun cleanup(feature: OptionalFeature) {
        // Bundled artifacts are never removed at runtime.
    }
}

/**
 * Starter for build-bundled features: presence in the bundled set is the
 * whole runtime, so start succeeds synchronously for bundled features and
 * fails closed ([FeatureFailure.START_FAILED]) for anything else. Stop is
 * a no-op: in-process bundled libraries have no teardown to run.
 */
class BundledFeatureStarter(
    private val bundled: Set<OptionalFeature>,
) : FeatureStarter {

    override fun start(attempt: FeatureAttempt, report: (FeatureEvent) -> Unit) {
        val event = if (attempt.feature in bundled) {
            FeatureEvent.StartOk(attempt)
        } else {
            FeatureEvent.StartErr(attempt, FeatureFailure.START_FAILED)
        }
        report(event)
    }

    override fun stop(feature: OptionalFeature) {
        // In-process bundled libraries; nothing to tear down.
    }
}

/**
 * [SerialExecutor] on one daemon worker thread. Calls from the worker
 * itself (a completion reported synchronously by an installer/starter)
 * run inline, per the interface contract; calls from any other thread
 * submit and wait for the result.
 */
class SingleThreadSerialExecutor : SerialExecutor {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "feature-serial").apply { isDaemon = true }
    }
    private val running = ThreadLocal<Boolean>()

    override fun <T> call(task: () -> T): T {
        if (running.get() == true) return task()
        val future = executor.submit<T> {
            running.set(true)
            try {
                task()
            } finally {
                running.remove()
            }
        }
        return try {
            future.get()
        } catch (e: ExecutionException) {
            throw RuntimeException(e.cause ?: e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RuntimeException(e)
        }
    }
}

/** Builds the app's [FeatureManager] with the bundled-feature adapters. */
fun createAppFeatureManager(
    context: Context,
    fdroidWithoutAmr: Boolean,
    smsRoleProof: Boolean,
    embeddedTailscaleBundled: Boolean = true,
    listener: FeatureListener? = null,
    store: FeatureStateStore? = null,
): FeatureManager = FeatureManager(
    features = OptionalFeature.entries,
    store = store ?: SharedPreferencesFeatureStateStore(context),
    availability = BundledFeatureAvailabilitySource(
        fdroidWithoutAmr = fdroidWithoutAmr,
        smsRoleProof = smsRoleProof,
        embeddedTailscaleBundled = embeddedTailscaleBundled,
    ),
    installer = BundledFeatureInstaller(),
    starter = BundledFeatureStarter(
        BundledFeatures.bundledFeatures(
            fdroidWithoutAmr = fdroidWithoutAmr,
            smsRoleProof = smsRoleProof,
            embeddedTailscaleBundled = embeddedTailscaleBundled,
        )
    ),
    executor = SingleThreadSerialExecutor(),
    listener = listener,
)
