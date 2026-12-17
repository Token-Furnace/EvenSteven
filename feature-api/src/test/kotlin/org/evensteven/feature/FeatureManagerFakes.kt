package org.evensteven.feature

/**
 * Hand-written doubles for the FeatureManager tests, in the style of the
 * module's other JVM test fakes: no mocking library, no Android types.
 */

/** Runs every task inline; the direct executor the design's tests use. */
class DirectExecutor : SerialExecutor {
    override fun <T> call(task: () -> T): T = task()
}

/** Configurable probe with call accounting. */
class FakeAvailabilitySource(
    private val answers: MutableMap<OptionalFeature, FeatureAvailability> = mutableMapOf(),
) : FeatureAvailabilitySource {
    val probed: MutableList<OptionalFeature> = mutableListOf()
    var throwOnProbe: Boolean = false

    override fun snapshot(feature: OptionalFeature): FeatureAvailability {
        probed += feature
        if (throwOnProbe) throw IllegalStateException("probe failure")
        return answers[feature] ?: FeatureAvailability()
    }

    fun answer(feature: OptionalFeature, availability: FeatureAvailability) {
        answers[feature] = availability
    }
}

/** Records install/cleanup calls and can report a completion synchronously. */
class RecordingInstaller(
    val log: MutableList<String> = mutableListOf(),
) : FeatureInstaller {
    val attempts: MutableList<FeatureAttempt> = mutableListOf()
    val cleanups: MutableList<OptionalFeature> = mutableListOf()
    var behavior: ((FeatureAttempt, (FeatureEvent) -> Unit) -> Unit)? = null
    var cleanupThrows: Boolean = false

    override fun install(attempt: FeatureAttempt, report: (FeatureEvent) -> Unit) {
        attempts += attempt
        log += "install:${attempt.attemptEpoch}"
        behavior?.invoke(attempt, report)
    }

    override fun cleanup(feature: OptionalFeature) {
        cleanups += feature
        log += "cleanup:${feature.name}"
        if (cleanupThrows) throw IllegalStateException("cleanup failure")
    }
}

/** Records start/stop calls and can report a completion synchronously. */
class RecordingStarter(
    val log: MutableList<String> = mutableListOf(),
) : FeatureStarter {
    val attempts: MutableList<FeatureAttempt> = mutableListOf()
    val stops: MutableList<OptionalFeature> = mutableListOf()
    var behavior: ((FeatureAttempt, (FeatureEvent) -> Unit) -> Unit)? = null
    var stopThrows: Boolean = false

    override fun start(attempt: FeatureAttempt, report: (FeatureEvent) -> Unit) {
        attempts += attempt
        log += "start:${attempt.attemptEpoch}"
        behavior?.invoke(attempt, report)
    }

    override fun stop(feature: OptionalFeature) {
        stops += feature
        log += "stop:${feature.name}"
        if (stopThrows) throw IllegalStateException("stop failure")
    }
}

/** In-memory write-ahead store that keeps every write in order. */
class RecordingStore(
    initial: Map<OptionalFeature, FeatureRecord> = emptyMap(),
    val log: MutableList<String> = mutableListOf(),
) : FeatureStateStore {
    val records: MutableMap<OptionalFeature, FeatureRecord> = linkedMapOf()
    val writes: MutableList<FeatureRecord> = mutableListOf()

    init {
        records.putAll(initial)
    }

    override fun load(feature: OptionalFeature): FeatureRecord? = records[feature]

    override fun save(record: FeatureRecord) {
        records[record.feature] = record
        writes += record
        log += "save:${record.state}@${record.attemptEpoch}"
    }
}

/** Records the derived snapshots the manager publishes. */
class RecordingListener(
    val log: MutableList<String> = mutableListOf(),
) : FeatureListener {
    val models: MutableList<FeatureReadModel> = mutableListOf()

    override fun onFeatureChanged(model: FeatureReadModel) {
        models += model
        log += "notify:${model.features.joinToString(",") { it.state.name }}"
    }
}
