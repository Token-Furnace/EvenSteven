package org.evensteven.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * regression tests for permission decisions, derived from the original
 * MainActivity permission code:
 *  - startup launchers: READ_PHONE_STATE, CALL_PHONE,
 *    ANSWER_PHONE_CALLS, then POST_NOTIFICATIONS on SDK >= 33 (Tiramisu), then
 *    BLUETOOTH_CONNECT on SDK >= 31 (S) — in that append order. #1105 removed
 *    RECORD_AUDIO from the startup ask (it is a first-need permission now,
 *    needsMicrophonePermissionForCall at call placement); the Play submission
 *    moved READ_CONTACTS out of the startup ask as well — it is asked after
 *    the user Agrees to the calls explanation, only when still missing;
 *  - after becoming default dialer: READ_CALL_LOG then WRITE_CALL_LOG, gated on
 *    actually being the default dialer;
 *  - contacts tab requests READ_CONTACTS + READ_PHONE_STATE + CALL_PHONE, shows
 *    content only when contacts AND phone are granted, but device contacts are
 *    loaded with contacts permission alone (intentional asymmetry);
 *  - camera is requested only for video calls without the camera permission;
 *  - microphone is requested at call placement when missing and not an emergency
 *    dial (#1105), never at startup;
 *  - the SIP foreground service starts when an enabled SIP account exists OR
 *    embedded Tailscale is enabled.
 *
 * Permission literals are used instead of android.Manifest constants so the tests
 * run on the plain JVM unit-test classpath without Android stubs.
 */
class MainPermissionDecisionsTest {

    private companion object {
        const val RECORD_AUDIO = "android.permission.RECORD_AUDIO"
        const val READ_CONTACTS = "android.permission.READ_CONTACTS"
        const val READ_PHONE_STATE = "android.permission.READ_PHONE_STATE"
        const val CALL_PHONE = "android.permission.CALL_PHONE"
        const val ANSWER_PHONE_CALLS = "android.permission.ANSWER_PHONE_CALLS"
        const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
        const val BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
        const val READ_CALL_LOG = "android.permission.READ_CALL_LOG"
        const val WRITE_CALL_LOG = "android.permission.WRITE_CALL_LOG"
        const val CAMERA = "android.permission.CAMERA"

        val BASE = listOf(READ_PHONE_STATE, CALL_PHONE, ANSWER_PHONE_CALLS)
    }

    // ---------- startupPermissions(sdkInt) boundaries & order ----------

    @Test
    fun startupPermissions_sdk30_isBaseListOnly() {
        // #1105: RECORD_AUDIO is no longer part of the startup ask.
        val actual = MainPermissionDecisions.startupPermissions(sdkInt = 30)
        assertEquals(BASE, actual)
        assertFalse(actual.contains(RECORD_AUDIO))
    }

    @Test
    fun startupPermissions_sdk31_addsBluetoothConnectLast_butNotPostNotifications() {
        // #1105: RECORD_AUDIO is no longer part of the startup ask.
        val expected = BASE + BLUETOOTH_CONNECT
        val actual = MainPermissionDecisions.startupPermissions(sdkInt = 31)
        assertEquals(expected, actual)
        assertFalse(actual.contains(RECORD_AUDIO))
    }

    @Test
    fun startupPermissions_sdk32_sameAsSdk31_noPostNotificationsYet() {
        // #1105: RECORD_AUDIO is no longer part of the startup ask.
        val expected = BASE + BLUETOOTH_CONNECT
        val actual = MainPermissionDecisions.startupPermissions(sdkInt = 32)
        assertEquals(expected, actual)
        assertFalse(actual.contains(POST_NOTIFICATIONS))
        assertFalse(actual.contains(RECORD_AUDIO))
    }

    @Test
    fun startupPermissions_sdk33_addsPostNotificationsBeforeBluetoothConnect() {
        // Original append order: TIRAMISU (33) permission first, then S (31) permission.
        // #1105: RECORD_AUDIO is no longer part of the startup ask.
        val expected = BASE + listOf(POST_NOTIFICATIONS, BLUETOOTH_CONNECT)
        val actual = MainPermissionDecisions.startupPermissions(sdkInt = 33)
        assertEquals(expected, actual)
        assertFalse(actual.contains(RECORD_AUDIO))
    }

    @Test
    fun startupPermissions_sdk34And35_sameAsSdk33() {
        // #1105: RECORD_AUDIO is no longer part of the startup ask.
        val expected = BASE + listOf(POST_NOTIFICATIONS, BLUETOOTH_CONNECT)
        assertEquals(expected, MainPermissionDecisions.startupPermissions(sdkInt = 34))
        assertEquals(expected, MainPermissionDecisions.startupPermissions(sdkInt = 35))
        assertFalse(MainPermissionDecisions.startupPermissions(sdkInt = 34).contains(RECORD_AUDIO))
        assertFalse(MainPermissionDecisions.startupPermissions(sdkInt = 35).contains(RECORD_AUDIO))
    }

    @Test
    fun startupPermissions_belowSdk31_isBaseListOnly() {
        // #1105: RECORD_AUDIO is no longer part of the startup ask.
        for (sdk in listOf(0, 25, 26, 29)) {
            val actual = MainPermissionDecisions.startupPermissions(sdkInt = sdk)
            assertEquals("sdk=$sdk", BASE, actual)
            assertFalse("sdk=$sdk", actual.contains(RECORD_AUDIO))
        }
    }

    // ---------- missingPermissions(requested, granted) ----------

    @Test
    fun missingPermissions_filtersGranted_preservingRequestedOrder() {
        val requested = listOf(RECORD_AUDIO, READ_CONTACTS, READ_PHONE_STATE, CALL_PHONE)
        val granted = setOf(READ_CONTACTS, CALL_PHONE)
        assertEquals(
            listOf(RECORD_AUDIO, READ_PHONE_STATE),
            MainPermissionDecisions.missingPermissions(requested = requested, granted = granted)
        )
    }

    @Test
    fun missingPermissions_allGranted_isEmpty() {
        val requested = listOf(READ_CONTACTS, CALL_PHONE)
        assertEquals(
            emptyList<String>(),
            MainPermissionDecisions.missingPermissions(requested, granted = requested.toSet())
        )
    }

    @Test
    fun missingPermissions_noneGranted_returnsRequestedVerbatimInOrder() {
        val requested = listOf(CALL_PHONE, RECORD_AUDIO, READ_CONTACTS)
        assertEquals(
            requested,
            MainPermissionDecisions.missingPermissions(requested, granted = emptySet())
        )
    }

    @Test
    fun missingPermissions_duplicatesAreNotSpecialCased_theyStayDuplicated() {
        val requested = listOf(READ_CONTACTS, CALL_PHONE, READ_CONTACTS, RECORD_AUDIO, CALL_PHONE)
        assertEquals(
            listOf(READ_CONTACTS, READ_CONTACTS, RECORD_AUDIO),
            MainPermissionDecisions.missingPermissions(requested, granted = setOf(CALL_PHONE))
        )
    }

    @Test
    fun missingPermissions_emptyRequested_isEmpty() {
        assertEquals(
            emptyList<String>(),
            MainPermissionDecisions.missingPermissions(emptyList(), granted = setOf(READ_CONTACTS))
        )
    }

    @Test
    fun missingPermissions_unrelatedGrantedEntriesDoNotAffectResult() {
        assertEquals(
            listOf(READ_CONTACTS),
            MainPermissionDecisions.missingPermissions(
                requested = listOf(READ_CONTACTS),
                granted = setOf(CAMERA, RECORD_AUDIO)
            )
        )
    }

    // ---------- callLogPermissionsToRequestAfterDefaultDialer ----------

    @Test
    fun callLogPermissions_notDefaultDialer_isEmpty_evenWhenBothCallLogPermissionsMissing() {
        assertEquals(
            emptyList<String>(),
            MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(
                isDefaultDialer = false,
                granted = emptySet()
            )
        )
    }

    @Test
    fun callLogPermissions_notDefaultDialer_isEmpty_whenPartiallyGrantedToo() {
        assertEquals(
            emptyList<String>(),
            MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(
                isDefaultDialer = false,
                granted = setOf(READ_CALL_LOG)
            )
        )
    }

    @Test
    fun callLogPermissions_defaultDialer_bothGranted_isEmpty() {
        assertEquals(
            emptyList<String>(),
            MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(
                isDefaultDialer = true,
                granted = setOf(READ_CALL_LOG, WRITE_CALL_LOG)
            )
        )
    }

    @Test
    fun callLogPermissions_defaultDialer_onlyReadMissing_requestsReadOnly() {
        assertEquals(
            listOf(READ_CALL_LOG),
            MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(
                isDefaultDialer = true,
                granted = setOf(WRITE_CALL_LOG)
            )
        )
    }

    @Test
    fun callLogPermissions_defaultDialer_onlyWriteMissing_requestsWriteOnly() {
        assertEquals(
            listOf(WRITE_CALL_LOG),
            MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(
                isDefaultDialer = true,
                granted = setOf(READ_CALL_LOG)
            )
        )
    }

    @Test
    fun callLogPermissions_defaultDialer_bothMissing_requestsReadThenWrite() {
        assertEquals(
            listOf(READ_CALL_LOG, WRITE_CALL_LOG),
            MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(
                isDefaultDialer = true,
                granted = emptySet()
            )
        )
    }

    // ---------- contacts: request list, show vs load asymmetry ----------

    @Test
    fun contactsTabPermissions_exactListAndOrder() {
        assertEquals(
            listOf(READ_CONTACTS, READ_PHONE_STATE, CALL_PHONE),
            MainPermissionDecisions.contactsTabPermissions()
        )
    }

    @Test
    fun canShowContactsContent_requiresBothContactsAndPhone() {
        assertTrue(MainPermissionDecisions.canShowContactsContent(hasContacts = true, hasPhone = true))
        assertFalse(MainPermissionDecisions.canShowContactsContent(hasContacts = true, hasPhone = false))
        assertFalse(MainPermissionDecisions.canShowContactsContent(hasContacts = false, hasPhone = true))
        assertFalse(MainPermissionDecisions.canShowContactsContent(hasContacts = false, hasPhone = false))
    }

    @Test
    fun shouldLoadDeviceContacts_needsOnlyContactsPermission() {
        // Asymmetry vs canShowContactsContent: loading is gated on contacts alone,
        // while showing the contacts tab content requires phone state as well.
        assertTrue(MainPermissionDecisions.shouldLoadDeviceContacts(hasContacts = true))
        assertFalse(MainPermissionDecisions.shouldLoadDeviceContacts(hasContacts = false))
    }

    // ---------- camera (video calls only) ----------

    @Test
    fun needsCameraPermissionForCall_truthTable_videoOnly() {
        assertTrue(
            MainPermissionDecisions.needsCameraPermissionForCall(withVideo = true, hasCamera = false)
        )
        assertFalse(
            MainPermissionDecisions.needsCameraPermissionForCall(withVideo = true, hasCamera = true)
        )
        assertFalse(
            MainPermissionDecisions.needsCameraPermissionForCall(withVideo = false, hasCamera = false)
        )
        assertFalse(
            MainPermissionDecisions.needsCameraPermissionForCall(withVideo = false, hasCamera = true)
        )
    }

    // ---------- microphone: first-need at call placement, never at startup (#1105) ----------

    @Test
    fun needsMicrophonePermissionForCall_missingMicAsksBeforeCallPlacement() {
        assertTrue(
            "mic missing and dialable must ask before placing",
            MainPermissionDecisions.needsMicrophonePermissionForCall(hasMic = false)
        )
        assertTrue(
            MainPermissionDecisions.needsMicrophonePermissionForCall(hasMic = false, emergencyDial = false)
        )
    }

    @Test
    fun needsMicrophonePermissionForCall_grantedMicNeverAsks() {
        assertFalse(
            "granted mic must place directly",
            MainPermissionDecisions.needsMicrophonePermissionForCall(hasMic = true)
        )
        assertFalse(
            MainPermissionDecisions.needsMicrophonePermissionForCall(hasMic = true, emergencyDial = true)
        )
    }

    @Test
    fun needsMicrophonePermissionForCall_emergencyDialNeverAsksEvenWhenMicMissing() {
        assertFalse(
            "an emergency dial must never wait for a microphone prompt",
            MainPermissionDecisions.needsMicrophonePermissionForCall(hasMic = false, emergencyDial = true)
        )
    }

    // ---------- SIP foreground service: SIP account OR embedded Tailscale ----------

    @Test
    fun shouldStartSipForegroundService_truthTable() {
        assertTrue(
            MainPermissionDecisions.shouldStartSipForegroundService(
                hasEnabledSip = true,
                embeddedTsEnabled = true
            )
        )
        assertTrue(
            "SIP account alone must start the service",
            MainPermissionDecisions.shouldStartSipForegroundService(
                hasEnabledSip = true,
                embeddedTsEnabled = false
            )
        )
        assertTrue(
            "embedded Tailscale alone must start the service",
            MainPermissionDecisions.shouldStartSipForegroundService(
                hasEnabledSip = false,
                embeddedTsEnabled = true
            )
        )
        assertFalse(
            MainPermissionDecisions.shouldStartSipForegroundService(
                hasEnabledSip = false,
                embeddedTsEnabled = false
            )
        )
    }

    // ---------- POST_NOTIFICATIONS exists only from API 33 ----------

    @Test
    fun notificationPermission_isNeverMissingBelowApi33() {
        for (sdk in 30..32) {
            assertFalse("sdk=$sdk", MainPermissionDecisions.notificationPermissionMissing(sdk, granted = false))
        }
    }

    @Test
    fun notificationPermission_countsFromApi33() {
        assertTrue(MainPermissionDecisions.notificationPermissionMissing(33, granted = false))
        assertFalse(MainPermissionDecisions.notificationPermissionMissing(33, granted = true))
    }
}
