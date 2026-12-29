package org.evensteven.phone

import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.ui.setup.SetupStore
import org.junit.runner.Description
import org.junit.runner.notification.RunListener

/**
 * #1507: tests open MainActivity on a fresh install; the first-run wizard must
 * not cover it. Registered as the runner's `listener` in app/build.gradle.kts.
 */
class SetupSeenListener : RunListener() {
    override fun testRunStarted(description: Description?) {
        SetupStore.markSeen(InstrumentationRegistry.getInstrumentation().targetContext)
    }
}
