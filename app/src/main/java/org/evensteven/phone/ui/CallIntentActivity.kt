package org.evensteven.phone.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.activity.ComponentActivity
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.ListTapDecision
import org.evensteven.phone.routing.TapSource
import org.evensteven.phone.service.CallPlacementResult

/**
 * Handles external ACTION_CALL intents (tel: / sip:) using strict fail-closed routing.
 * Never silently dials on an unintended line.
 */
class CallIntentActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleCallIntent(intent)
        finish()
    }

    private fun handleCallIntent(intent: Intent?) {
        val data = intent?.data ?: return
        val scheme = data.scheme?.lowercase().orEmpty()
        val ssp = data.schemeSpecificPart.orEmpty().trim()
        // Do not decode SIP scheme-specific parts: %40 must stay escaped.
        val rawNumber = if (scheme == "sip" || scheme == "sips") ssp else Uri.decode(ssp)
        if (rawNumber.isEmpty()) return

        val app = EvenStevenApp.instance
        val coordinator = app.callCoordinator
        val settings = app.settingsRepository.current
        app.simRepository.refreshSims()

        // 1. Check explicit PhoneAccountHandle passed by Android system / car kit
        val explicitHandle: PhoneAccountHandle? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, PhoneAccountHandle::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE)
        }

        if (explicitHandle != null && scheme == "tel") {
            val simId = CallLineId.Sim(explicitHandle.componentName.className, explicitHandle.id)
            val result = coordinator.placeCall(rawNumber, simId, rawNumber)
            if (result is CallPlacementResult.Blocked) {
                openMain(number = rawNumber, openPicker = false)
            }
            return
        }

        // 2. sip: scheme must NEVER route to a cellular SIM
        if (scheme == "sip" || scheme == "sips") {
            val fullTarget = "$scheme:$rawNumber"
            val selected = settings.selectedLineId
            if (selected is CallLineId.Sip &&
                CallRouter.isLineSelectable(selected, coordinator.currentLinesSnapshot()) &&
                settings.listTapBehavior != org.evensteven.phone.model.ListTapBehavior.ALWAYS_ASK
            ) {
                val res = coordinator.placeCall(fullTarget, selected, rawNumber.substringBefore('@'))
                if (res is CallPlacementResult.Blocked) {
                    openMain(number = fullTarget, openPicker = false)
                }
            } else {
                openMain(number = fullTarget, openPicker = true)
            }
            return
        }

        // 3. tel: scheme — respect strict emergency rule and list tap policy
        val decision = coordinator.resolveListTap(TapSource.Contact(rawNumber, rawNumber))
        when (decision) {
            is ListTapDecision.DialWithLine -> {
                val res = coordinator.placeCall(rawNumber, decision.lineId, rawNumber)
                if (res is CallPlacementResult.Blocked) {
                    openMain(number = rawNumber, openPicker = false)
                }
            }
            ListTapDecision.AskUser -> {
                openMain(number = rawNumber, openPicker = true)
            }
        }
    }

    private fun openMain(number: String, openPicker: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_INITIAL_NUMBER, number)
            putExtra(MainActivity.EXTRA_OPEN_LINE_PICKER, openPicker)
        }
        startActivity(intent)
    }
}
