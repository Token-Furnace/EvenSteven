package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #750 Part B slice 2: pure video-capability catalogue.
 * UNSUPPORTED iff the shared audio-only provider classifier matches;
 * no provider is recorded as SUPPORTED yet; everything else is UNKNOWN.
 * UNKNOWN never means UNSUPPORTED.
 */
class VideoCapabilityPolicyTest {

    @Test
    fun voipMsAndSubdomainsAreUnsupported() {
        val forms = listOf(
            "voip.ms",
            "toronto3.voip.ms",
            "sip.voip.ms:5061",
            "sips://atlanta.voip.ms",
            "  TORONTO3.VOIP.MS ",
            "https://voip.ms/path?q=1",
        )
        for (domain in forms) {
            assertEquals(
                "domain=$domain",
                VideoCapability.UNSUPPORTED,
                VideoCapabilityPolicy.videoCapability(domain),
            )
        }
    }

    @Test
    fun otherBlankAndNullDomainsAreUnknownNeverUnsupported() {
        val forms = listOf<String?>(
            "pbx.lab.example.net",
            "fakevoip.ms",
            "voip.ms.evil.example",
            "sip.linphone.org",
            "sip.telnyx.com",
            "[2001:db8::1]:5061",
            "",
            "   ",
            null,
        )
        for (domain in forms) {
            val verdict = VideoCapabilityPolicy.videoCapability(domain)
            assertEquals("domain=$domain", VideoCapability.UNKNOWN, verdict)
            assertNotEquals("domain=$domain", VideoCapability.UNSUPPORTED, verdict)
        }
    }

    @Test
    fun supportedExistsInCatalogueButNoProviderIsRecordedYet() {
        assertEquals(
            listOf("UNSUPPORTED", "SUPPORTED", "UNKNOWN"),
            VideoCapability.entries.map { it.name },
        )
        assertTrue(VideoCapabilityPolicy.supportedDomains.isEmpty())
        // No known-capable provider is recorded in this slice: every
        // non-audio-only domain stays UNKNOWN, never SUPPORTED.
        for (domain in listOf("sip.linphone.org", "sip.telnyx.com", "example.com", "", null)) {
            assertEquals(
                "domain=$domain",
                VideoCapability.UNKNOWN,
                VideoCapabilityPolicy.videoCapability(domain),
            )
        }
    }

    @Test
    fun classifierAgreesWithSharedAudioOnlyProviderPolicy() {
        for (domain in listOf(
            "voip.ms", "toronto3.voip.ms", "sips://voip.ms:5061",
            "example.com", "", null,
        )) {
            val expected = if (AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain)) {
                VideoCapability.UNSUPPORTED
            } else {
                VideoCapability.UNKNOWN
            }
            assertEquals("domain=$domain", expected, VideoCapabilityPolicy.videoCapability(domain))
        }
    }
}
