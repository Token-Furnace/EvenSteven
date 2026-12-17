package org.evensteven.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureRecordCodecTest {

    @Test
    fun roundTrip_allStatesFailuresAndCleanupFlags() {
        val failures: List<FeatureFailure?> = listOf(null) + FeatureFailure.entries
        for (feature in OptionalFeature.entries) {
            for (state in FeatureInstallState.entries) {
                for (failure in failures) {
                    for (cleanup in listOf(false, true)) {
                        val record = FeatureRecord(
                            feature = feature,
                            state = state,
                            attemptEpoch = 42L,
                            lastFailure = failure,
                            cleanupRequired = cleanup,
                        )
                        val encoded = FeatureRecordCodec.encode(record)
                        val decoded = FeatureRecordCodec.decode(encoded)
                        assertEquals("round trip failed for $record", record, decoded)
                    }
                }
            }
        }
    }

    @Test
    fun encode_usesFixedOrderAndCategorySafeFormat() {
        val record = FeatureRecord(
            feature = OptionalFeature.AMR_CODEC,
            state = FeatureInstallState.INSTALLING,
            attemptEpoch = 7L,
            lastFailure = FeatureFailure.INTERRUPTED_INSTALL,
            cleanupRequired = true,
        )
        assertEquals(
            "feature=AMR_CODEC|state=INSTALLING|epoch=7|failure=INTERRUPTED_INSTALL|cleanup=1",
            FeatureRecordCodec.encode(record),
        )
    }

    @Test
    fun encode_nullFailureIsEmptyField_andCleanupFalseIsZero() {
        val record = FeatureRecord(
            feature = OptionalFeature.SMS_ROLE_PROOF,
            state = FeatureInstallState.ABSENT,
            attemptEpoch = 0L,
            lastFailure = null,
            cleanupRequired = false,
        )
        assertEquals(
            "feature=SMS_ROLE_PROOF|state=ABSENT|epoch=0|failure=|cleanup=0",
            FeatureRecordCodec.encode(record),
        )
    }

    @Test
    fun decode_rejectsBlank() {
        assertNull(FeatureRecordCodec.decode(""))
        assertNull(FeatureRecordCodec.decode("   "))
        assertNull(FeatureRecordCodec.decode("\n"))
    }

    @Test
    fun decode_rejectsMalformedInputs() {
        val valid = "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0"
        val malformed = listOf(
            // wrong field count
            "",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0|extra=x",
            "feature=AMR_CODEC",
            // wrong order
            "state=READY|feature=AMR_CODEC|epoch=3|failure=|cleanup=0",
            "feature=AMR_CODEC|epoch=3|state=READY|failure=|cleanup=0",
            // wrong prefixes / missing prefix
            "feat=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0",
            "feature=AMR_CODEC|status=READY|epoch=3|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|attempt=3|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=3|fail=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|clean=0",
            "AMR_CODEC|READY|3||0",
            // unknown enum names
            "feature=UNKNOWN|state=READY|epoch=3|failure=|cleanup=0",
            "feature=amr_codec|state=READY|epoch=3|failure=|cleanup=0",
            "feature=AMR_CODEC|state=ready|epoch=3|failure=|cleanup=0",
            "feature=AMR_CODEC|state=BOGUS|epoch=3|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=install_failed|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=BOGUS|cleanup=0",
            // bad epoch
            "feature=AMR_CODEC|state=READY|epoch=-1|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=3.0|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=3L|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=+3|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch= 3|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=3 |failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=999999999999999999999999|failure=|cleanup=0",
            // bad cleanup flag
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=2",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=true",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=false",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=00",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=01",
            // structural junk
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0\n",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0\r",
            " feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0 ",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0|",
            // free text / injection attempt
            "feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0|note=oops",
            "feature=AMR_CODEC|state=READY|epoch=3|failure=START_FAILED|cleanup=1|state=ABSENT",
        )

        // Sanity check: the baseline is actually valid.
        assertEquals(
            FeatureRecord(OptionalFeature.AMR_CODEC, FeatureInstallState.READY, 3L, null, false),
            FeatureRecordCodec.decode(valid),
        )

        for (input in malformed) {
            try {
                val decoded = FeatureRecordCodec.decode(input)
                assertNull("expected null for malformed input: [$input] but got $decoded", decoded)
            } catch (t: Throwable) {
                throw AssertionError("decode must never throw for malformed input: [$input]", t)
            }
        }
    }

    @Test
    fun decode_acceptsZeroEpoch_andLargeValidEpoch() {
        val zero = FeatureRecordCodec.decode("feature=AMR_CODEC|state=ABSENT|epoch=0|failure=|cleanup=0")
        assertEquals(0L, zero?.attemptEpoch)

        val large = FeatureRecordCodec.decode(
            "feature=AMR_CODEC|state=ABSENT|epoch=${Long.MAX_VALUE}|failure=|cleanup=0",
        )
        assertEquals(Long.MAX_VALUE, large?.attemptEpoch)
    }

    @Test
    fun decode_neverReturnsPartialRecordOnWrongFeatureOrState() {
        // If someone loosened parsing to default, this would silently produce a record.
        val wrongFeature = FeatureRecordCodec.decode(
            "feature=SMS_ROLE_PROOF|state=READY|epoch=1|failure=|cleanup=0",
        )
        assertEquals(OptionalFeature.SMS_ROLE_PROOF, wrongFeature?.feature)
        assertEquals(FeatureInstallState.READY, wrongFeature?.state)

        // But unknown feature must not map to a default.
        assertNull(
            FeatureRecordCodec.decode("feature=NOT_A_FEATURE|state=READY|epoch=1|failure=|cleanup=0"),
        )
    }

    @Test
    fun decode_isStrictAboutFieldCountAndSeparators() {
        // Extra pipe creates extra field.
        assertNull(
            FeatureRecordCodec.decode("feature=AMR_CODEC|state=READY|epoch=3|failure=|cleanup=0|"),
        )
        // Missing field.
        assertNull(FeatureRecordCodec.decode("feature=AMR_CODEC|state=READY|epoch=3|cleanup=0"))
        // Reordered but otherwise plausible.
        assertNull(
            FeatureRecordCodec.decode("feature=AMR_CODEC|state=READY|failure=|epoch=3|cleanup=0"),
        )
    }

    @Test
    fun roundTrip_preservesEachConcreteFailure() {
        for (failure in FeatureFailure.entries) {
            val record = FeatureRecord(
                feature = OptionalFeature.AMR_CODEC,
                state = FeatureInstallState.FAILED,
                attemptEpoch = 9L,
                lastFailure = failure,
                cleanupRequired = false,
            )
            val decoded = FeatureRecordCodec.decode(FeatureRecordCodec.encode(record))
            assertEquals(record, decoded)
            assertEquals(failure, decoded?.lastFailure)
        }
    }

    @Test
    fun decode_doesNotAcceptNegativeOrSignedEpoch() {
        val negatives = listOf("-0", "-1", "+0", "+1")
        for (text in negatives) {
            val input = "feature=AMR_CODEC|state=ABSENT|epoch=$text|failure=|cleanup=0"
            assertNull("epoch '$text' must be rejected", FeatureRecordCodec.decode(input))
        }
    }
}
