package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** The stub capability choice (#834, Task B): bundled engines only, Nemotron first. */
class CaptionCapabilityTest {

    @Test
    fun `nemotron bundled wins over moonshine`() {
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.choose(nemotronEngineBundled = true, moonshineEngineBundled = true),
        )
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.choose(nemotronEngineBundled = true, moonshineEngineBundled = false),
        )
    }

    @Test
    fun `moonshine only downloads moonshine`() {
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.choose(nemotronEngineBundled = false, moonshineEngineBundled = true),
        )
    }

    @Test
    fun `no bundled downloadable engine means no pack`() {
        assertEquals(
            CaptionModelPack.NONE,
            CaptionCapability.choose(nemotronEngineBundled = false, moonshineEngineBundled = false),
        )
    }
}
