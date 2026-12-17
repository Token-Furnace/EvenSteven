package org.evensteven.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapFeatureStateStoreTest {

    @Test
    fun saveThenLoad_roundTripsRecord() {
        val backing = linkedMapOf<String, String>()
        val store = MapFeatureStateStore(backing)
        val record = FeatureRecord(
            feature = OptionalFeature.AMR_CODEC,
            state = FeatureInstallState.INSTALLING,
            attemptEpoch = 7L,
            lastFailure = FeatureFailure.INTERRUPTED_INSTALL,
            cleanupRequired = true,
        )

        store.save(record)

        assertEquals(record, store.load(OptionalFeature.AMR_CODEC))
    }

    @Test
    fun load_missingReturnsNull() {
        val store = MapFeatureStateStore(linkedMapOf())
        assertNull(store.load(OptionalFeature.AMR_CODEC))
    }

    @Test
    fun save_overwritesExistingValue() {
        val backing = linkedMapOf<String, String>()
        val store = MapFeatureStateStore(backing)
        val first = FeatureRecord(
            feature = OptionalFeature.AMR_CODEC,
            state = FeatureInstallState.INSTALLING,
            attemptEpoch = 1L,
            lastFailure = null,
            cleanupRequired = false,
        )
        val second = FeatureRecord(
            feature = OptionalFeature.AMR_CODEC,
            state = FeatureInstallState.FAILED,
            attemptEpoch = 2L,
            lastFailure = FeatureFailure.START_FAILED,
            cleanupRequired = true,
        )

        store.save(first)
        store.save(second)

        assertEquals(second, store.load(OptionalFeature.AMR_CODEC))
        assertEquals(1, backing.size)
    }

    @Test
    fun load_malformedStoredValueReturnsNull_failClosedAsAbsent() {
        // Fail-closed-as-absent: a corrupt/unreadable value decodes to null so the
        // caller (FeatureManager reconciliation) takes the "no durable intent"
        // path. That path derives state from the availability probe and only
        // adopts a present artifact when there is no record at all, rather than
        // reviving a runtime or persisting a guessed/partial state. The next
        // successful save overwrites the malformed entry with a valid encoding.
        val backing = linkedMapOf(
            OptionalFeature.AMR_CODEC.name to "garbage-not-a-record",
        )
        val store = MapFeatureStateStore(backing)

        val loaded = store.load(OptionalFeature.AMR_CODEC)

        assertNull(loaded)
        // Load is non-mutating; the malformed entry remains until a real save.
        assertEquals("garbage-not-a-record", backing[OptionalFeature.AMR_CODEC.name])
    }

    @Test
    fun load_malformedStoredValueDoesNotThrow() {
        val backing = linkedMapOf(
            OptionalFeature.AMR_CODEC.name to "feature=AMR_CODEC|state=BOGUS|epoch=1|failure=|cleanup=0",
        )
        val store = MapFeatureStateStore(backing)

        try {
            assertNull(store.load(OptionalFeature.AMR_CODEC))
        } catch (t: Throwable) {
            throw AssertionError("load must not throw on malformed stored value", t)
        }
    }

    @Test
    fun featuresAreIndependent() {
        val backing = linkedMapOf<String, String>()
        val store = MapFeatureStateStore(backing)
        val amr = FeatureRecord(
            feature = OptionalFeature.AMR_CODEC,
            state = FeatureInstallState.READY,
            attemptEpoch = 3L,
            lastFailure = null,
            cleanupRequired = false,
        )
        val sms = FeatureRecord(
            feature = OptionalFeature.SMS_ROLE_PROOF,
            state = FeatureInstallState.DISABLED,
            attemptEpoch = 9L,
            lastFailure = FeatureFailure.INSTALL_FAILED,
            cleanupRequired = true,
        )

        store.save(amr)
        store.save(sms)

        assertEquals(amr, store.load(OptionalFeature.AMR_CODEC))
        assertEquals(sms, store.load(OptionalFeature.SMS_ROLE_PROOF))
        assertEquals(2, backing.size)
        assertTrue(backing.containsKey(OptionalFeature.AMR_CODEC.name))
        assertTrue(backing.containsKey(OptionalFeature.SMS_ROLE_PROOF.name))
    }

    @Test
    fun overwriteOneFeatureDoesNotAffectOther() {
        val backing = linkedMapOf<String, String>()
        val store = MapFeatureStateStore(backing)
        val amr1 = FeatureRecord(OptionalFeature.AMR_CODEC, FeatureInstallState.INSTALLED, 1L, null, false)
        val sms = FeatureRecord(OptionalFeature.SMS_ROLE_PROOF, FeatureInstallState.READY, 5L, null, false)
        val amr2 = FeatureRecord(
            OptionalFeature.AMR_CODEC,
            FeatureInstallState.FAILED,
            2L,
            FeatureFailure.RUNTIME_LOST,
            true,
        )

        store.save(amr1)
        store.save(sms)
        store.save(amr2)

        assertEquals(amr2, store.load(OptionalFeature.AMR_CODEC))
        assertEquals(sms, store.load(OptionalFeature.SMS_ROLE_PROOF))
    }

    @Test
    fun saveUsesFeatureNameAsKey() {
        val backing = linkedMapOf<String, String>()
        val store = MapFeatureStateStore(backing)
        val record = FeatureRecord(
            feature = OptionalFeature.AMR_CODEC,
            state = FeatureInstallState.ABSENT,
            attemptEpoch = 0L,
            lastFailure = null,
            cleanupRequired = false,
        )

        store.save(record)

        assertEquals(setOf("AMR_CODEC"), backing.keys)
        // Value is the codec encoding (pinned by the codec's own contract).
        assertEquals(FeatureRecordCodec.encode(record), backing["AMR_CODEC"])
    }

    @Test
    fun malformedValueCanBeReplacedByValidSave() {
        val backing = linkedMapOf(
            OptionalFeature.AMR_CODEC.name to "broken",
        )
        val store = MapFeatureStateStore(backing)
        assertNull(store.load(OptionalFeature.AMR_CODEC))

        val repaired = FeatureRecord(
            feature = OptionalFeature.AMR_CODEC,
            state = FeatureInstallState.ABSENT,
            attemptEpoch = 4L,
            lastFailure = FeatureFailure.INTERRUPTED_INSTALL,
            cleanupRequired = false,
        )
        store.save(repaired)

        assertEquals(repaired, store.load(OptionalFeature.AMR_CODEC))
    }
}
