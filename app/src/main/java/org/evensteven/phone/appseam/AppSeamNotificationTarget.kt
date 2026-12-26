package org.evensteven.phone.appseam

import android.content.Intent
import org.evensteven.phone.service.notificationTarget
import org.evensteven.phone.ui.seam.NotificationTarget
import org.evensteven.phone.ui.seam.NotificationTargetSeam

object AppSeamNotificationTarget : NotificationTargetSeam {
    override fun notificationTarget(intent: Intent): NotificationTarget? = intent.notificationTarget()
}
