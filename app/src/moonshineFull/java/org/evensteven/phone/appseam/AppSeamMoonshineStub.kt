package org.evensteven.phone.appseam

import org.evensteven.phone.ui.seam.MoonshineBundledFlag

object AppSeamMoonshineStub : MoonshineBundledFlag {
    override fun moonshineEngineBundled(): Boolean = org.evensteven.phone.service.moonshineEngineBundled()
}
