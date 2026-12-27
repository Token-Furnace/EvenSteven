package android.provider

/**
 * Test-shadow of the API 31+ SimPhonebookContract used ONLY by BuiltInNumberNamesSdkGuardTest
 * to count SimRecords query-path attempts (the real stub throws inside runCatching, which
 * swallows everything; a static counter makes zero-on-30 / nonzero-on-31 observable).
 * Classpath precedence puts this test class ahead of android.jar inside the unit test JVM.
 */
object SimPhonebookContractShadowCounter {
    @Volatile var getContentUriCalls = 0
}

class SimPhonebookContract {
    class SimRecords {
        companion object {
            const val NAME = "name"
            const val PHONE_NUMBER = "phone_number"

            @JvmStatic
            fun getContentUri(subId: Int, efType: Int): android.net.Uri {
                SimPhonebookContractShadowCounter.getContentUriCalls++
                return android.net.Uri.parse("content://simrecords/$subId/$efType")
            }
        }
    }

    class ElementaryFiles {
        companion object {
            const val EF_ADN = 1
            const val EF_SDN = 3
        }
    }
}
