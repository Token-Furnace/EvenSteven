package org.evensteven.phone.simcap.helper

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class HelperTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun frameLayoutVector() {
        assertEquals("53435031" + "02" + "01" + "0000" + "00000004" + "0100ffff", hex(HelperProtocol.pcm(Side.NEAR, shortArrayOf(1, -1))))
        assertEquals("53435031" + "05" + "02" + "0000" + "00000000", hex(HelperProtocol.end()))
    }

    @Test fun decodesAcrossArbitraryChunking() {
        val all = HelperProtocol.hello(16000, 3) + HelperProtocol.pcm(Side.FAR, shortArrayOf(5, 6, 7)) +
            HelperProtocol.text(FrameType.STATUS, "VOICE_UPLINK unavailable") + HelperProtocol.end()
        val d = FrameDecoder(); val got = ArrayList<HelperFrame>()
        for (b in all) got += d.feed(byteArrayOf(b))     // 1 byte at a time
        assertEquals(listOf(FrameType.HELLO, FrameType.PCM, FrameType.STATUS, FrameType.END), got.map { it.type })
        assertEquals(16000, got[0].helloRate()); assertEquals(3, got[0].helloSources())
        assertArrayEquals(shortArrayOf(5, 6, 7), got[1].samples()); assertEquals(Side.FAR, got[1].side)
        assertEquals("VOICE_UPLINK unavailable", got[2].text())
        assertEquals(4, FrameDecoder().feed(all).size)
    }

    @Test fun corruptStreamThrows() {
        fun bad(b: ByteArray) = try { FrameDecoder().feed(b); false } catch (_: IOException) { true }
        val f = HelperProtocol.end()
        assertTrue(bad(f.copyOf().also { it[0] = 0 }))
        assertTrue(bad(f.copyOf().also { it[4] = 99 }))
        assertTrue(bad(f.copyOf().also { it[5] = 9 }))
        assertTrue(bad(f.copyOf().also { it[8] = 0x7f }))   // absurd length
    }

    @Test fun prefersSeparateSides() {
        val s = AudioSourcePlan.select({ true })
        assertEquals(listOf(AudioSourcePlan.VOICE_DOWNLINK, AudioSourcePlan.VOICE_UPLINK), s.sources)
        assertEquals(AudioSourcePlan.MASK_DOWN or AudioSourcePlan.MASK_UP, s.mask)
    }

    @Test fun keepsDownlinkWhenUplinkFails() {
        val s = AudioSourcePlan.select({ it == AudioSourcePlan.VOICE_DOWNLINK })
        assertEquals(listOf(AudioSourcePlan.VOICE_DOWNLINK), s.sources)
        assertTrue(s.notes.single().contains("VOICE_UPLINK"))
    }

    @Test fun fallsBackToMixThenFails() {
        val mix = AudioSourcePlan.select({ it == AudioSourcePlan.VOICE_CALL })
        assertEquals(listOf(AudioSourcePlan.VOICE_CALL), mix.sources); assertEquals(AudioSourcePlan.MASK_MIX, mix.mask)
        assertEquals(Side.MIX, AudioSourcePlan.sideOf(AudioSourcePlan.VOICE_CALL))
        val none = AudioSourcePlan.select({ false })
        assertFalse(none.ok)
    }

    @Test fun throwingOpenerCountsAsUnavailable() {
        val s = AudioSourcePlan.select({ if (it == AudioSourcePlan.VOICE_UPLINK) throw SecurityException("denied") else true })
        assertEquals(listOf(AudioSourcePlan.VOICE_DOWNLINK), s.sources)
    }

    @Test fun silenceFallbackOnlyOnce() {
        val sep = AudioSourcePlan.Selection(listOf(3, 2), emptyList())
        assertEquals(AudioSourcePlan.VOICE_CALL, AudioSourcePlan.nextAfterSilence(sep))
        assertNull(AudioSourcePlan.nextAfterSilence(AudioSourcePlan.Selection(listOf(4), emptyList())))
    }
}
