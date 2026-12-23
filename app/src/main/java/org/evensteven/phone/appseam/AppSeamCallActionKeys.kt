package org.evensteven.phone.appseam

import org.evensteven.phone.service.CallActionReceiver
import org.evensteven.phone.ui.seam.CallActionKeys

object AppSeamCallActionKeys : CallActionKeys {
    override val actionAnswer: String get() = CallActionReceiver.ACTION_ANSWER
    override val actionAnswerWithVideo: String get() = CallActionReceiver.ACTION_ANSWER_WITH_VIDEO
}
