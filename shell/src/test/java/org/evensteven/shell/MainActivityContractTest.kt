package org.evensteven.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * JVM contract tests for the standalone shell entry point [MainActivity],
 * following the reflection-contract precedent in `:shell-ui`
 * (`ShellContractReflectionTest`): no Robolectric, no device, and no
 * Activity is ever instantiated (the stub android.jar constructors throw).
 *
 * The class is loaded with `initialize = false` so no static initializer
 * runs; only its declared shape is inspected. That shape is the real
 * contract Android depends on: the manifest instantiates the activity
 * reflectively through its public no-arg constructor and dispatches
 * `onCreate(Bundle)`. Everything inside `onCreate` (edge-to-edge mode,
 * Compose `setContent`, the `ShellScreen` UI from `:shell-ui`) needs a
 * running Android/Compose runtime and is deliberately NOT faked here;
 * it remains a device/instrumented gap (see the module FINDINGS).
 */
class MainActivityContractTest {

    private fun loadMainActivity(): Class<*> =
        Class.forName("org.evensteven.shell.MainActivity", false, javaClass.classLoader)

    @Test
    fun mainActivity_isPublicConcreteComponentActivityWithPublicNoArgConstructor() {
        val clazz = loadMainActivity()

        assertTrue("MainActivity must be public", Modifier.isPublic(clazz.modifiers))
        assertFalse("MainActivity must not be abstract", Modifier.isAbstract(clazz.modifiers))
        assertEquals(
            "androidx.activity.ComponentActivity",
            clazz.superclass?.name,
        )
        // Android instantiates manifest activities via the public no-arg constructor.
        assertTrue(
            "MainActivity must have a public no-arg constructor, found: " +
                clazz.declaredConstructors.map { it.parameterTypes.map { p -> p.name } },
            clazz.declaredConstructors.any { ctor ->
                ctor.parameterCount == 0 && Modifier.isPublic(ctor.modifiers)
            },
        )
    }

    @Test
    fun mainActivity_declaresOnCreateWithBundleParameter() {
        val clazz = loadMainActivity()

        assertTrue(
            "MainActivity must declare onCreate(android.os.Bundle), found: " +
                clazz.declaredMethods.map { it.name },
            clazz.declaredMethods.any { method ->
                method.name == "onCreate" &&
                    method.parameterTypes.map { it.name } == listOf("android.os.Bundle")
            },
        )
    }

    @Test
    fun mainActivity_declaresNoPermissionRequestEntryPoint() {
        // The class doc promises the standalone shell "requests no runtime
        // permissions or phone roles"; pin the method surface so a future
        // permission-request entry point cannot appear unnoticed. Actual
        // permission behaviour at runtime remains a device-test gap.
        val clazz = loadMainActivity()
        val methodNames = clazz.declaredMethods.map { it.name }

        assertTrue(
            "MainActivity must not declare a permission entry point, found: $methodNames",
            methodNames.none { it.contains("Permission") },
        )
    }
}
