package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reflection contract tests for the Android-bound adapter classes in this
 * module, following the `:shell-ui` precedent (`ShellContractReflectionTest`):
 * classes are loaded with `initialize = false`, nothing is instantiated,
 * and no Android framework method is invoked (stub android.jar methods
 * throw `Stub!` on the JVM).
 *
 * These tests pin the wiring shape that the pure `:feature-push` tests
 * cannot see: which Android supertype each component has, the public
 * constructor/method surface the app and the manifest rely on, and that
 * the private platform implementations really implement the pure
 * contracts. Behaviour (actual broadcast delivery, PendingIntent
 * creation, wake-lock timing, binder lifetime) needs a device or
 * Robolectric and is NOT covered here; see FINDINGS. The decision logic
 * behind these adapters ([PushSession], [UnifiedPushReceiverRouter],
 * [PushBindState]) is already unit-tested in `:feature-push`.
 */
class PushAndroidAdapterContractTest {

    private fun load(name: String): Class<*> =
        Class.forName(name, false, javaClass.classLoader)

    private fun methodNames(clazz: Class<*>): Set<String> =
        clazz.declaredMethods.map { it.name }.toSet()

    @Test
    fun pushNotificationManager_hasContextConstructorAndDelegationSurface() {
        val clazz = load("org.evensteven.phone.push.PushNotificationManager")

        assertTrue(
            "PushNotificationManager must have a (Context, PushSettingsProvider, " +
                "WebPushKeyProvider, PushWakeCallbacks) constructor, found: " +
                clazz.declaredConstructors.map { it.parameterTypes.map { p -> p.name } },
            clazz.declaredConstructors.any { ctor ->
                ctor.parameterTypes.map { it.name } == listOf(
                    "android.content.Context",
                    "org.evensteven.phone.push.PushSettingsProvider",
                    "org.evensteven.phone.push.WebPushKeyProvider",
                    "org.evensteven.phone.push.PushWakeCallbacks",
                )
            },
        )

        val methods = methodNames(clazz)
        // Every public method is a one-to-one delegation to PushSession,
        // plus the StateFlow `state` property getter.
        val expected = setOf(
            "getState",
            "startOrUpdate",
            "reregisterUnifiedPush",
            "unregisterUnifiedPushIfNeeded",
            "stop",
            "onSipForegroundStartFailed",
            "onNetworkAvailable",
            "onUnifiedPushNewEndpoint",
            "onUnifiedPushRegistrationFailed",
            "onUnifiedPushUnregistered",
            "handleUnifiedPushMessage",
            "handleIncomingPushWake",
            "currentRfc8599Endpoint",
            "currentShareableEndpoint",
            "currentDisplayEndpoint",
        )
        assertTrue(
            "PushNotificationManager delegation surface drifted, missing: " +
                (expected - methods) + " in " + methods,
            methods.containsAll(expected),
        )
    }

    @Test
    fun unifiedPushReceiver_extendsBroadcastReceiverAndDeclaresOnReceive() {
        val clazz = load("org.evensteven.phone.push.UnifiedPushReceiver")

        assertEquals("android.content.BroadcastReceiver", clazz.superclass?.name)
        assertTrue(
            "UnifiedPushReceiver must declare onReceive(Context, Intent), found: " +
                clazz.declaredMethods.map { it.name to it.parameterTypes.map { p -> p.name } },
            clazz.declaredMethods.any { method ->
                method.name == "onReceive" &&
                    method.parameterTypes.map { it.name } ==
                    listOf("android.content.Context", "android.content.Intent")
            },
        )
    }

    @Test
    fun raiseToForegroundService_extendsServiceDeclaresOnBindAndOwnsBinder() {
        val clazz = load("org.evensteven.phone.push.RaiseToForegroundService")

        assertEquals("android.app.Service", clazz.superclass?.name)
        assertTrue(
            "RaiseToForegroundService must declare onBind(Intent), found: " +
                clazz.declaredMethods.map { it.name to it.parameterTypes.map { p -> p.name } },
            clazz.declaredMethods.any { method ->
                method.name == "onBind" &&
                    method.parameterTypes.map { it.name } == listOf("android.content.Intent")
            },
        )
        val binder = clazz.declaredFields.singleOrNull { it.name == "binder" }
        assertEquals("android.os.Binder", binder?.type?.name)
    }

    @Test
    fun platformImplementations_implementTheirPureContracts() {
        // (class, pure interface from :feature-push, expected method names)
        val expectations = listOf(
            Triple(
                "org.evensteven.phone.push.MainThreadScheduler",
                "org.evensteven.phone.push.PushScheduler",
                setOf("post", "postDelayed"),
            ),
            Triple(
                "org.evensteven.phone.push.PowerManagerWakeLock",
                "org.evensteven.phone.push.PushWakeLock",
                setOf("acquireBriefWakeLock"),
            ),
            Triple(
                "org.evensteven.phone.push.UnifiedPushConnectorOps",
                "org.evensteven.phone.push.PushUnifiedPushOps",
                setOf("discoverDistributorPackage", "register", "unregister"),
            ),
        )

        for ((className, interfaceName, methods) in expectations) {
            val clazz = load(className)
            assertTrue(
                "$className must implement $interfaceName, found: " +
                    clazz.interfaces.map { it.name },
                clazz.interfaces.map { it.name }.contains(interfaceName),
            )
            assertTrue(
                "$className must declare $methods, found: ${methodNames(clazz)}",
                methodNames(clazz).containsAll(methods),
            )
        }
    }

    @Test
    fun unifiedPushProtocol_declaresContextEntryPoints() {
        val clazz = load("org.evensteven.phone.push.UnifiedPushProtocol")
        val methods = methodNames(clazz)

        val expected = setOf("discoverDistributors", "sendRegister", "sendUnregister")
        assertTrue(
            "UnifiedPushProtocol entry points drifted, missing: " + (expected - methods),
            methods.containsAll(expected),
        )
    }
}
