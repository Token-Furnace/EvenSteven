package org.evensteven.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * regression tests for intent parsing, derived independently from the original
 * `MainActivity.parseIntent` logic:
 * thread extra > initial-number extra > tel/sip/sips data URI; extra/thread values are
 * used verbatim (only blank-checked); the data scheme-specific part is trimmed;
 * tel parts are Uri-decoded by the supplied lambda; sip/sips parts are NEVER decoded
 * (decoding could turn %40 into '@' and change user/host parsing) and keep their
 * scheme instead of being downgraded, without doubling an existing sip:/sips: prefix.
 */
class MainIntentRoutingTest {

    private fun snapshot(
        openMessageThreadKey: String? = null,
        initialNumber: String? = null,
        openLinePicker: Boolean = false,
        dataScheme: String? = null,
        dataSchemeSpecificPart: String? = null
    ): MainIntentSnapshot = MainIntentSnapshot(
        openMessageThreadKey = openMessageThreadKey,
        initialNumber = initialNumber,
        openLinePicker = openLinePicker,
        dataScheme = dataScheme,
        dataSchemeSpecificPart = dataSchemeSpecificPart
    )

    private val identityDecode: (String) -> String = { it }

    /** Fails the test if the router ever tries to decode. Safe only on paths that must not decode. */
    private val forbiddenDecode: (String) -> String = { input ->
        throw AssertionError("decodeTel must not be called here, got: $input")
    }

    // ---------- precedence: thread extra > initial number extra > data ----------

    @Test
    fun threadKey_takesPrecedenceOverExtraNumberAndData() {
        val route = MainIntentRouter.route(
            snapshot(
                openMessageThreadKey = "thread-42",
                initialNumber = "5550100",
                openLinePicker = true,
                dataScheme = "tel",
                dataSchemeSpecificPart = "999"
            ),
            forbiddenDecode
        )
        assertEquals(MainIntentRoute.OpenMessageThread(key = "thread-42"), route)
    }

    @Test
    fun threadKey_isPreservedVerbatim_whenNonBlankWithSurroundingSpaces() {
        // Original code only blank-checks the extra; it does not trim it.
        val route = MainIntentRouter.route(
            snapshot(openMessageThreadKey = "  thread-7  "),
            forbiddenDecode
        )
        assertEquals(MainIntentRoute.OpenMessageThread(key = "  thread-7  "), route)
    }

    @Test
    fun blankThreadKey_fallsThroughToExtraNumber() {
        val route = MainIntentRouter.route(
            snapshot(
                openMessageThreadKey = "   ",
                initialNumber = "5550100",
                openLinePicker = true,
                dataScheme = "tel",
                dataSchemeSpecificPart = "999"
            ),
            forbiddenDecode
        )
        assertEquals(MainIntentRoute.Dial(number = "5550100", openLinePicker = true), route)
    }

    @Test
    fun nullThreadKey_fallsThroughToData() {
        val route = MainIntentRouter.route(
            snapshot(
                openMessageThreadKey = null,
                dataScheme = "tel",
                dataSchemeSpecificPart = "123"
            ),
            identityDecode
        )
        assertEquals(MainIntentRoute.Dial(number = "123", openLinePicker = false), route)
    }

    @Test
    fun extraNumber_takesPrecedenceOverData_andKeepsPickerFlagWithoutDecoding() {
        val route = MainIntentRouter.route(
            snapshot(
                initialNumber = "5550100",
                openLinePicker = true,
                dataScheme = "tel",
                dataSchemeSpecificPart = "999"
            ),
            forbiddenDecode
        )
        assertEquals(MainIntentRoute.Dial(number = "5550100", openLinePicker = true), route)
    }

    @Test
    fun extraNumber_isPreservedVerbatim_whenNonBlankWithSurroundingSpaces() {
        val route = MainIntentRouter.route(
            snapshot(initialNumber = "  5550100  ", openLinePicker = false),
            forbiddenDecode
        )
        assertEquals(MainIntentRoute.Dial(number = "  5550100  ", openLinePicker = false), route)
    }

    @Test
    fun blankExtraNumber_fallsThroughToData_andDataDialNeverOpensPicker() {
        // The picker extra only applies to the extra-number branch; data dials always use false.
        val route = MainIntentRouter.route(
            snapshot(
                initialNumber = "  ",
                openLinePicker = true,
                dataScheme = "tel",
                dataSchemeSpecificPart = "123"
            ),
            identityDecode
        )
        assertEquals(MainIntentRoute.Dial(number = "123", openLinePicker = false), route)
    }

    @Test
    fun noExtrasAndNoData_isNone_andDecoderNotCalled() {
        val route = MainIntentRouter.route(snapshot(), forbiddenDecode)
        assertEquals(MainIntentRoute.None, route)
    }

    // ---------- tel: decoding ----------

    @Test
    fun telScheme_decoderIsAppliedToTrimmedSsp_exactlyOnce() {
        val inputs = mutableListOf<String>()
        val decode: (String) -> String = { input ->
            inputs += input
            input.replace("%2B", "+").replace("%20", " ")
        }
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "tel", dataSchemeSpecificPart = "  %2B1%20555  "),
            decode
        )
        assertEquals(MainIntentRoute.Dial(number = "+1 555", openLinePicker = false), route)
        assertEquals(listOf("%2B1%20555"), inputs)
    }

    @Test
    fun telScheme_blankDecodeResult_isNone() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "tel", dataSchemeSpecificPart = "123"),
            decodeTel = { "" }
        )
        assertEquals(MainIntentRoute.None, route)
    }

    @Test
    fun telScheme_whitespaceDecodeResult_isNone() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "tel", dataSchemeSpecificPart = "123"),
            decodeTel = { "   " }
        )
        assertEquals(MainIntentRoute.None, route)
    }

    @Test
    fun telScheme_blankSsp_isNone() {
        val inputs = mutableListOf<String>()
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "tel", dataSchemeSpecificPart = "   "),
            decodeTel = { input -> inputs += input; input }
        )
        assertEquals(MainIntentRoute.None, route)
        assertEquals(listOf(""), inputs)
    }

    @Test
    fun telScheme_nullSsp_isNone() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "tel", dataSchemeSpecificPart = null),
            identityDecode
        )
        assertEquals(MainIntentRoute.None, route)
    }

    // ---------- sip/sips: never decoded, scheme preserved, no prefix doubling ----------

    @Test
    fun sipScheme_sSPIsNeverDecoded_percent40StaysEscaped() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sip", dataSchemeSpecificPart = "alice%40acme.com"),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sip:alice%40acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipsScheme_neverDecoded_andNotDowngradedToSip() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sips", dataSchemeSpecificPart = "alice%40acme.com"),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sips:alice%40acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipScheme_plainSspGetsSchemePrefix_afterTrimming() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sip", dataSchemeSpecificPart = "  alice@acme.com  "),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sip:alice@acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipScheme_existingSipPrefixIsNotDoubled() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sip", dataSchemeSpecificPart = "sip:alice@acme.com"),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sip:alice@acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipsScheme_existingSipsPrefixIsNotDoubled() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sips", dataSchemeSpecificPart = "sips:alice@acme.com"),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sips:alice@acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipScheme_withSipsSspPrefix_keptAsIs_notRewritten() {
        // Original checks both prefixes regardless of the outer scheme.
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sip", dataSchemeSpecificPart = "sips:alice@acme.com"),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sips:alice@acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipsScheme_withSipSspPrefix_keptAsIs_notRewritten() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sips", dataSchemeSpecificPart = "sip:alice@acme.com"),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sip:alice@acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipScheme_uppercaseSspPrefix_preservedVerbatim_notDoubled() {
        // Prefix check is case-insensitive, but the ssp itself is kept byte-for-byte.
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sip", dataSchemeSpecificPart = "SIP:alice@acme.com"),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "SIP:alice@acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipScheme_sspStartingWithSipx_isNotAPrefix_soSchemeIsPrepended() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sip", dataSchemeSpecificPart = "sipx:alice@acme.com"),
            forbiddenDecode
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sip:sipx:alice@acme.com", openLinePicker = false),
            route
        )
    }

    @Test
    fun sipScheme_blankSsp_pinsOriginalQuirk_bareSchemeIsDialled() {
        // Original parseIntent built "$scheme:$ssp" = "sip:", which isNotBlank, so it dialled.
        // This pins that pre-existing behavior rather than silently changing it.
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sip", dataSchemeSpecificPart = "   "),
            forbiddenDecode
        )
        assertEquals(MainIntentRoute.Dial(number = "sip:", openLinePicker = false), route)
    }

    @Test
    fun sipsScheme_blankSsp_pinsOriginalQuirk_bareSchemeIsDialled() {
        val route = MainIntentRouter.route(
            snapshot(dataScheme = "sips", dataSchemeSpecificPart = null),
            forbiddenDecode
        )
        assertEquals(MainIntentRoute.Dial(number = "sips:", openLinePicker = false), route)
    }

    // ---------- scheme handling ----------

    @Test
    fun uppercaseSchemes_areAccepted() {
        assertEquals(
            MainIntentRoute.Dial(number = "+123", openLinePicker = false),
            MainIntentRouter.route(
                snapshot(dataScheme = "TEL", dataSchemeSpecificPart = "%2B123"),
                decodeTel = { it.replace("%2B", "+") }
            )
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sip:alice@acme.com", openLinePicker = false),
            MainIntentRouter.route(
                snapshot(dataScheme = "SIP", dataSchemeSpecificPart = "alice@acme.com"),
                forbiddenDecode
            )
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sips:alice@acme.com", openLinePicker = false),
            MainIntentRouter.route(
                snapshot(dataScheme = "SIPS", dataSchemeSpecificPart = "alice@acme.com"),
                forbiddenDecode
            )
        )
        assertEquals(
            MainIntentRoute.Dial(number = "0177", openLinePicker = false),
            MainIntentRouter.route(
                snapshot(dataScheme = "Tel", dataSchemeSpecificPart = "0177"),
                identityDecode
            )
        )
    }

    @Test
    fun unknownOrMissingSchemes_areNone_andDecoderNotCalled() {
        val schemes = listOf<String?>("http", "https", "sms", "mailto", "telx", "sipx", "", " tel", "tel ", null)
        for (scheme in schemes) {
            val route = MainIntentRouter.route(
                snapshot(dataScheme = scheme, dataSchemeSpecificPart = "alice@acme.com"),
                forbiddenDecode
            )
            assertEquals("scheme=$scheme must not route", MainIntentRoute.None, route)
        }
    }

    // ---------- routeNullable ----------

    @Test
    fun routeNullable_nullSnapshot_isNone_andDecoderNotCalled() {
        assertEquals(MainIntentRoute.None, MainIntentRouter.routeNullable(null, forbiddenDecode))
    }

    @Test
    fun routeNullable_nonNullSnapshot_delegatesToRoute() {
        assertEquals(
            MainIntentRoute.OpenMessageThread(key = "t-1"),
            MainIntentRouter.routeNullable(snapshot(openMessageThreadKey = "t-1"), forbiddenDecode)
        )
        assertEquals(
            MainIntentRoute.Dial(number = "sip:bob@acme.com", openLinePicker = false),
            MainIntentRouter.routeNullable(
                snapshot(dataScheme = "sip", dataSchemeSpecificPart = "bob@acme.com"),
                forbiddenDecode
            )
        )
    }

    // ---------- toEvent mapping ----------

    @Test
    fun toEvent_none_isNull() {
        assertNull(MainIntentRouter.toEvent(MainIntentRoute.None))
    }

    @Test
    fun toEvent_openMessageThread_setsOnlyThreadKey() {
        val event = MainIntentRouter.toEvent(MainIntentRoute.OpenMessageThread(key = "thread-9"))
        assertEquals("thread-9", event?.openMessageThreadKey)
        assertEquals("", event?.dialNumber)
        assertEquals(false, event?.openLinePicker)
    }

    @Test
    fun toEvent_dial_setsNumberAndPickerFlag() {
        val withPicker = MainIntentRouter.toEvent(
            MainIntentRoute.Dial(number = "5550100", openLinePicker = true)
        )
        assertEquals("5550100", withPicker?.dialNumber)
        assertEquals(true, withPicker?.openLinePicker)
        assertEquals("", withPicker?.openMessageThreadKey)

        val withoutPicker = MainIntentRouter.toEvent(
            MainIntentRoute.Dial(number = "5550100", openLinePicker = false)
        )
        assertEquals("5550100", withoutPicker?.dialNumber)
        assertEquals(false, withoutPicker?.openLinePicker)
        assertEquals("", withoutPicker?.openMessageThreadKey)
    }

    @Test
    fun routeThenToEvent_roundTripsExtraWithPicker() {
        val event = MainIntentRouter.toEvent(
            MainIntentRouter.route(
                snapshot(initialNumber = "alice@acme.com", openLinePicker = true),
                forbiddenDecode
            )
        )
        assertEquals("alice@acme.com", event?.dialNumber)
        assertEquals(true, event?.openLinePicker)
        assertTrue(event?.openMessageThreadKey.isNullOrEmpty())
    }

    @Test
    fun routeThenToEvent_roundTripsThreadKey() {
        val event = MainIntentRouter.toEvent(
            MainIntentRouter.route(snapshot(openMessageThreadKey = "thread-3"), forbiddenDecode)
        )
        assertEquals("thread-3", event?.openMessageThreadKey)
        assertEquals("", event?.dialNumber)
    }

    @Test
    fun routeThenToEvent_noneRouteProducesNoEvent() {
        val event = MainIntentRouter.toEvent(
            MainIntentRouter.route(
                snapshot(dataScheme = "http", dataSchemeSpecificPart = "example.com"),
                forbiddenDecode
            )
        )
        assertNull(event)
    }
}
