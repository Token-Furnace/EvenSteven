package org.evensteven.phone.telecom

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.os.Build
import android.provider.SimPhonebookContractShadowCounter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Field

/**
 * Guard branches of [BuiltInNumberNames.readSimEntries]: the SIM phonebook provider
 * (SimPhonebookContract) ships with API 31+, so on API 30 (Android 11, the minSdk 30
 * floor) the SimRecords query path is skipped entirely while voicemail and emergency
 * lookups stay live. SDK levels are simulated by reflecting the host's
 * android.os.Build.VERSION.SDK_INT (read dynamically, never inlined) and restored.
 */
class BuiltInNumberNamesSdkGuardTest {

    @Test
    fun `api30 skips the SimRecords query path and yields no SIM entries`() {
        val original = Build.VERSION.SDK_INT
        setSdkInt(30)
        SimPhonebookContractShadowCounter.getContentUriCalls = 0
        try {
            val names = BuiltInNumberNames(FakeFrameworkContext())
            assertEquals(
                "API 30 must skip the unavailable SIM provider entirely",
                emptyMap<String, String>(),
                readSimEntries(names, 1),
            )
            assertEquals(
                "API 30 must make zero SimRecords query-path attempts",
                0,
                SimPhonebookContractShadowCounter.getContentUriCalls,
            )
        } finally {
            setSdkInt(original)
        }
    }

    @Test
    fun `api31 runs the SimRecords query path per name-bearing EF type`() {
        val original = Build.VERSION.SDK_INT
        setSdkInt(31)
        SimPhonebookContractShadowCounter.getContentUriCalls = 0
        try {
            val names = BuiltInNumberNames(FakeFrameworkContext())
            // API 31+ proceeds into the provider query; stub resolver failures are
            // swallowed per EF type inside runCatching, so the map stays empty while
            // the query path demonstrably ran (no early return).
            assertEquals(emptyMap<String, String>(), readSimEntries(names, 1))
            assertEquals(
                "API 31 must query SimRecords once per name-bearing EF type (positive control: counter observes)",
                2,
                SimPhonebookContractShadowCounter.getContentUriCalls,
            )
        } finally {
            setSdkInt(original)
        }
    }

    @Test
    fun `guard boundary exactly 31 is not skipped`() {
        val original = Build.VERSION.SDK_INT
        setSdkInt(31)
        try {
            assertFalse(Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
        } finally {
            setSdkInt(original)
        }
    }

    @Test
    fun `guard boundary 30 is skipped`() {
        val original = Build.VERSION.SDK_INT
        setSdkInt(30)
        try {
            assertTrue(Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
        } finally {
            setSdkInt(original)
        }
    }

    @Test
    fun `guard precedes the SimRecords query inside readSimEntries`() {
        val source = mainSource("telecom/BuiltInNumberNames.kt")
        val body = source.substringAfter("private fun readSimEntries(")
            .substringBefore("\n    }")
        val guard = body.indexOf("Build.VERSION.SDK_INT < Build.VERSION_CODES.S")
        val query = body.indexOf("SimPhonebookContract.SimRecords.getContentUri")
        val skip = body.indexOf("return emptyMap()")
        assertTrue("guard must exist in readSimEntries", guard >= 0)
        assertTrue("query must exist in readSimEntries", query >= 0)
        assertTrue("guard must precede the SimRecords query", guard >= 0 && guard < query)
        assertTrue(
            "skip must return before any EF loop query",
            skip >= 0 && skip < query,
        )
    }

    private fun mainSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$relative"),
        File("app/src/main/java/org/evensteven/phone/$relative"),
    ).first { it.exists() }.readText()

    private fun readSimEntries(names: BuiltInNumberNames, subId: Int): Map<String, String> {
        val method = BuiltInNumberNames::class.java.getDeclaredMethod("readSimEntries", Int::class.java)
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(names, subId) as Map<String, String>
    }

    private fun setSdkInt(value: Int) {
        val field = Build.VERSION::class.java.getField("SDK_INT")
        field.isAccessible = true
        try {
            field.set(null, value)
        } catch (e: IllegalAccessException) {
            // static final on this JDK: bypass via Unsafe, resolved at runtime only
            // (the compile classpath does not expose sun.misc); the write is visible
            // to the dynamic getstatic reads production makes (SDK_INT carries no ConstantValue).
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
            unsafeField.isAccessible = true
            val unsafe = unsafeField.get(null)
            val putInt = unsafeClass.getMethod("putInt", Any::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val base = unsafeClass.getMethod("staticFieldBase", Field::class.java).invoke(unsafe, field)
            val offset = unsafeClass.getMethod("staticFieldOffset", Field::class.java).invoke(unsafe, field) as Long
            putInt.invoke(unsafe, base, offset, value)
        }
    }

    private class FakeFrameworkContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getContentResolver(): ContentResolver =
            unsafeAlloc(java.lang.Class.forName("org.evensteven.phone.telecom.NullResolver")) as ContentResolver
        override fun getResources(): Resources =
            unsafeAlloc(java.lang.Class.forName("org.evensteven.phone.telecom.NullResources")) as Resources
        override fun getSystemService(name: String): Any? = null
    }
}

private class NullResolver : ContentResolver(null)
private class NullResources : Resources(null, null, null)

private fun unsafeAlloc(clazz: Class<*>): Any {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
    unsafeField.isAccessible = true
    val unsafe = unsafeField.get(null)
    val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
    return allocate.invoke(unsafe, clazz)
}
