package org.evensteven.phone

import android.telephony.PhoneNumberUtils
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On a device: what Android itself answers for each testdata/intl-numbers.tsv row. Results vary with
 * the image, so this reports (logcat tag INTL) rather than ratchets. Nothing is dialled.
 */
@RunWith(AndroidJUnit4::class)
class IntlNumberMatrixInstrumentedTest {
    @Test fun countries() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val rows = instrumentation.context.assets.open("intl-numbers.tsv").bufferedReader().readLines()
            .drop(1).filter { it.isNotBlank() }.map { it.split('\t') }
        val detector = AndroidEmergencyDetector(instrumentation.targetContext)
        var formatted = 0
        for (r in rows) {
            val e164 = PhoneNumberUtils.formatNumberToE164(r[2], r[0])
            if (e164 == r[3]) formatted++
            val missed = r[7].split(';').filterNot { detector.isEmergencyNumber(it) }
            Log.i("INTL", "${r[0]} android-e164=${e164 == r[3]} got=$e164 emergency-missed=$missed")
        }
        Log.i("INTL", "rows=${rows.size} android-e164-ok=$formatted")
        assertTrue(rows.size >= 30)
    }
}
