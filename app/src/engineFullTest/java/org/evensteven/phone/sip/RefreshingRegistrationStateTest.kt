package org.evensteven.phone.sip

import org.evensteven.phone.model.RegistrationState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #492: `Refreshing` must never flip an unregistered or failed
 * account online. Pure function, no liblinphone Core needed.
 */
class RefreshingRegistrationStateTest {

    @Test
    fun failedRefreshStaysErrorEvenIfPreviouslyRegistered() {
        // Progress -> Failed(503) -> Refreshing(503): stays non-REGISTERED.
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(code = 503, previouslyRegistered = true),
        )
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(code = 503, previouslyRegistered = false),
        )
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(code = 404, previouslyRegistered = true),
        )
    }

    @Test
    fun cleanRefreshKeepsPreviouslyRegisteredOnline() {
        assertEquals(
            RegistrationState.REGISTERED,
            refreshingRegistrationState(code = 0, previouslyRegistered = true),
        )
    }

    @Test
    fun firstRefreshWithoutErrorIsStillRegistering() {
        assertEquals(
            RegistrationState.REGISTERING,
            refreshingRegistrationState(code = 0, previouslyRegistered = false),
        )
        assertEquals(
            RegistrationState.REGISTERING,
            refreshingRegistrationState(code = 100, previouslyRegistered = false),
        )
    }

    @Test
    fun nonErrorCodesBelow400StayOutOfError() {
        assertEquals(
            RegistrationState.REGISTERED,
            refreshingRegistrationState(code = 180, previouslyRegistered = true),
        )
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(code = 400, previouslyRegistered = true),
        )
    }
}
