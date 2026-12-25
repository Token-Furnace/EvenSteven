package org.evensteven.phone.remote

import org.evensteven.phone.labcontrol.LabControl
import org.evensteven.phone.labcontrol.LabControlHolder
import org.evensteven.remotecontrol.RemoteControlTransport
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The switch (allowed) and what requests get (refresh) always agree. */
class RemoteControlPermissionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var marker: File
    private lateinit var permission: RemoteControlPermission
    private lateinit var manager: RemoteControlSessionManager
    private var fireIdle: () -> Unit = {}

    @Before
    fun setUp() {
        marker = File(tmp.root, "remote-control/enabled")
        permission = RemoteControlPermission(marker)
        manager = RemoteControlSessionManager(
            scheduler = object : IdleScheduler {
                override fun schedule(delayMs: Long, action: () -> Unit): IdleScheduler.Cancel {
                    fireIdle = action
                    return IdleScheduler.Cancel { }
                }
            },
        )
        LabControlHolder.permission = permission
        LabControlHolder.manager = manager
    }

    @After
    fun tearDown() {
        LabControlHolder.permission = null
        LabControlHolder.manager = null
    }

    private fun assertAllowed(expected: Boolean) {
        assertTrue("switch", permission.allowed.value == expected)
        assertTrue("requests", permission.refresh() == expected)
        assertTrue("after restart", RemoteControlPermission(marker).allowed.value == expected)
    }

    @Test
    fun offByDefaultAndSwitchTurnsItOnAndOff() {
        assertAllowed(false)
        permission.allow()
        assertAllowed(true)
        LabControl.turnOff()
        assertAllowed(false)
    }

    @Test
    fun idleExpiryEndsTheSessionButTheSwitchStaysOn() {
        permission.allow()
        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)
        fireIdle()
        assertFalse(manager.isBannerVisible)
        assertAllowed(true)
    }

    @Test
    fun turnOffWorksAfterTheSessionHasExpired() {
        permission.allow()
        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)
        fireIdle()
        LabControl.turnOff()
        assertAllowed(false)
    }

    @Test
    fun bannerTapEndsTheSessionAndTurnsTheSwitchOff() {
        permission.allow()
        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)
        LabControl.turnOff()
        assertFalse(manager.isBannerVisible)
        assertAllowed(false)
    }

    @Test
    fun sessionStateNeverTurnsThePermissionOn() {
        manager.enable()
        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)
        assertAllowed(false)
    }

    @Test
    fun pairingFromTheHostIsPickedUp() {
        marker.parentFile!!.mkdirs()
        marker.createNewFile()
        assertTrue(permission.refresh())
        assertAllowed(true)
    }

    @Test
    fun failedDeleteStillRefusesUntilTurnedOnAgain() {
        val stuck = object : File(marker.path) {
            override fun isFile() = true
            override fun delete() = false
        }
        val p = RemoteControlPermission(stuck)
        assertTrue(p.allowed.value)
        p.revoke()
        assertFalse(p.allowed.value)
        assertFalse(p.refresh())
        p.allow()
        assertTrue(p.refresh())
    }
}
