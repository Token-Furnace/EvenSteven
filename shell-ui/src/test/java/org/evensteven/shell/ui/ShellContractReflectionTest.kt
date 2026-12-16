package org.evensteven.shell.ui

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reflection-based contract checks that run on a plain JVM (no device, no
 * Robolectric -- neither is a dependency of this project).
 *
 * They verify the required shape: a ShellPreferences
 * class taking a Context with a mutable themeMode property, and a
 * ShellScreen composable function in the shell-ui package. Behaviour that
 * needs a real Context/Compose runtime (actual SharedPreferences round-trip,
 * dark-theme resolution against the system setting, recomposition) is NOT
 * faked here; it is covered by source-level assertions in
 * ``scripts/test_shell_ui_contract.py`` and remains a device-test gap.
 */
class ShellContractReflectionTest {

    @Test
    fun shellPreferences_classExistsWithContextConstructorAndThemeModeProperty() {
        val clazz = Class.forName("org.evensteven.shell.settings.ShellPreferences")
        assertNotNull(clazz)

        val constructors = clazz.declaredConstructors
        assertTrue(
            "ShellPreferences must have a (Context) constructor, found: ${constructors.toList()}",
            constructors.any { ctor ->
                ctor.parameterTypes.any { it.name == "android.content.Context" }
            }
        )

        val methodNames = clazz.declaredMethods.map { it.name }.toSet()
        assertTrue(
            "ShellPreferences must expose getThemeMode/setThemeMode (var themeMode), found: $methodNames",
            "getThemeMode" in methodNames && "setThemeMode" in methodNames
        )
    }

    @Test
    fun shellScreen_composableFunctionExistsInShellUiPackage() {
        val clazz = Class.forName("org.evensteven.shell.ui.ShellScreenKt")
        assertNotNull(clazz)
        val methodNames = clazz.declaredMethods.map { it.name }.toSet()
        assertTrue(
            "ShellScreenKt must declare the ShellScreen composable, found: $methodNames",
            "ShellScreen" in methodNames
        )
    }
}
