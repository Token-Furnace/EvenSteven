package org.evensteven.phone.ui.seam

/**
 * Notification action keys screens read to route incoming intents (#20
 * service-package seam). Screens receive this as an injected parameter.
 */
interface CallActionKeys {
    val actionAnswer: String
    val actionAnswerWithVideo: String
}
