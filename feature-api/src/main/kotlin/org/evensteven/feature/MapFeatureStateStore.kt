package org.evensteven.feature

/**
 * Pure in-memory [FeatureStateStore] backed by a caller-supplied string map.
 *
 * This is an adapter-prep building block: platform stores (e.g. SharedPreferences
 * or a file) can delegate to the same [FeatureRecordCodec] while providing their
 * own [MutableMap]-like persistence, and tests can use a plain map directly.
 *
 * Keys are the feature enum name ([OptionalFeature.name]) so the mapping is
 * stable, explicit, and independent of enum ordinal.
 *
 * Malformed values decode as null (absent). This is intentionally fail-closed:
 * FeatureManager's restart reconciliation treats a missing record as "no durable
 * intent" and derives state from the availability probe (adopting only a present
 * artifact when there is no record). Returning null for corrupt/unreadable data
 * routes the same way rather than constructing a partial record or throwing,
 * which would risk reviving a runtime or persisting a guessed state. The next
 * successful save rewrites the entry with a well-formed encoding.
 */
class MapFeatureStateStore(
    private val backing: MutableMap<String, String>,
) : FeatureStateStore {

    override fun load(feature: OptionalFeature): FeatureRecord? {
        val encoded = backing[feature.name] ?: return null
        return FeatureRecordCodec.decode(encoded)
        // null from decode => absent semantics (fail-closed), see class KDoc.
    }

    override fun save(record: FeatureRecord) {
        backing[record.feature.name] = FeatureRecordCodec.encode(record)
    }
}
