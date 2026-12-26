package org.evensteven.phone.sms.eligibility

import android.content.Context
import android.content.Intent
import org.evensteven.flightrecorder.SmsRxCode
import org.evensteven.smsinbound.AssembledMessage
import org.evensteven.smsprovider.ContactResult

/**
 * PART C slice 1 (spec B.5): the receiver exit table as data - one scenario per
 * exit, each with the receiver wiring and the intent that drives it. Shared by
 * the mode-on table test (FlightSmsRxReceiverExitTableTest) and the mode-off run
 * (FlightSmsRxModeOffTest): the SAME table runs with the mode off and asserts
 * zero records and zero listener registrations.
 */
object ReceiverExitTable {

    data class Scenario(
        val name: String,
        val receiver: () -> SmsDeliveryEligibilityReceiver,
        val intent: () -> Intent,
    )

    private fun fakeAppContext(): Context = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
    }

    private class FakeIntent(action: String) : Intent(action) {
        private val stored = action
        override fun getAction(): String? = stored
        override fun getExtras(): android.os.Bundle? = null
        override fun getFlags(): Int = 0
        override fun getType(): String? = null
        override fun getData(): android.net.Uri? = null
    }

    private class FakeHeldGate : org.evensteven.smsprovider.SmsRoleGate {
        override fun isSmsRoleHeld(): Boolean = true
    }

    private class ExitIntake(
        private val outcome: IntakeOutcome? = null,
        private val throwIt: Boolean = false,
        private val terminal: SmsRxCode? = null,
    ) : SmsCompleteMessageIntake() {
        override fun accept(intent: Intent, role: org.evensteven.smsprovider.SmsRoleGate,
                           contacts: org.evensteven.smsprovider.ContactLookup, durable: Boolean): IntakeOutcome {
            if (throwIt) throw RuntimeException("worker boom")
            terminal?.let { org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder.emit(it, f = mapOf("probe" to "exit")) }
            return outcome ?: IntakeOutcome.Refused
        }
    }

    private fun completeOutcome(): IntakeOutcome.Complete = IntakeOutcome.Complete(
        message = AssembledMessage(
            key = org.evensteven.smsinbound.MessageKey(1, "+15550001111", 7),
            body = "hello", partCount = 1, completedAt = 100L,
        ),
        contact = ContactResult.Found,
        wireIdentity = "wire-table",
        alertAllowed = true,
    )

    private fun receiverWith(
        intake: SmsCompleteMessageIntake,
        delivery: (Context, IntakeOutcome.Complete) -> Unit = { _, _ -> },
    ): SmsDeliveryEligibilityReceiver =
        SmsDeliveryEligibilityReceiver(intake, {}, delivery) { FakeHeldGate() }

    private fun deliveryEmitting(vararg codes: Pair<SmsRxCode, Map<String, Any?>>): (Context, IntakeOutcome.Complete) -> Unit = { _, _ ->
        codes.forEach { (code, f) ->
            org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder.emit(code, f = f)
        }
    }

    private fun roleLostGate(): org.evensteven.smsprovider.SmsRoleGate = org.evensteven.smsprovider.SmsRoleGate { false }

    val all: List<Scenario> = listOf(
        Scenario(name = "wrong_action", receiver = { SmsDeliveryEligibilityReceiver() }, intent = { FakeIntent("android.provider.Telephony.SMS_RECEIVED") }),
        Scenario(name = "gate_exception", receiver = { SmsDeliveryEligibilityReceiver() }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "decode_failed", receiver = { receiverWith(SmsCompleteMessageIntake()) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "intake_part_mismatch", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.EXIT_PART_MISMATCH)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "worker_exception", receiver = { receiverWith(ExitIntake(throwIt = true)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(
            name = "screening_blocked",
            receiver = {
                receiverWith(
                    ExitIntake(outcome = completeOutcome()),
                    deliveryEmitting(SmsRxCode.EXIT_SCREENING_BLOCKED to mapOf("reason" to "deny", "stage" to "delivery_runtime")),
                )
            },
            intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) },
        ),
        Scenario(name = "role_lost_at_gate", receiver = { SmsDeliveryEligibilityReceiver(ExitIntake(), {}, { _, _ -> }) { roleLostGate() } }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "executor_rejected", receiver = { receiverWith(ExitIntake()) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(
            name = "ack_duplicate",
            receiver = {
                receiverWith(
                    ExitIntake(outcome = completeOutcome()),
                    deliveryEmitting(SmsRxCode.EXIT_ACK_DUPLICATE to mapOf("provider_id" to 7L)),
                )
            },
            intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) },
        ),
        Scenario(
            name = "alert_posted",
            receiver = {
                receiverWith(
                    ExitIntake(outcome = completeOutcome()),
                    deliveryEmitting(
                        SmsRxCode.ALERT_POSTED to mapOf("reason" to "probe"),
                        SmsRxCode.STORED to mapOf("provider_id" to 7L, "total_ms_since_deliver_intent" to 1L, "alerted" to true),
                    ),
                )
            },
            intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) },
        ),
        Scenario(
            name = "alert_suppressed",
            receiver = {
                receiverWith(
                    ExitIntake(outcome = completeOutcome()),
                    deliveryEmitting(
                        SmsRxCode.ALERT_SUPPRESSED to mapOf("reason" to "probe"),
                        SmsRxCode.STORED to mapOf("provider_id" to 7L, "total_ms_since_deliver_intent" to 1L, "alerted" to true),
                    ),
                )
            },
            intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) },
        ),
        Scenario(name = "exit_bad_subscription", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.EXIT_BAD_SUBSCRIPTION)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "exit_no_wire_identity", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.EXIT_NO_WIRE_IDENTITY)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "exit_replay_duplicate", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.EXIT_REPLAY_DUPLICATE)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "exit_part_conflict", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.EXIT_PART_CONFLICT)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "exit_part_aborted", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.EXIT_PART_ABORTED)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "exit_role_lost_midway", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.EXIT_ROLE_LOST_MIDWAY)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "part_pending", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.PART_PENDING)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
        Scenario(name = "exit_gate_exception_midway", receiver = { receiverWith(ExitIntake(terminal = SmsRxCode.EXIT_GATE_EXCEPTION)) }, intent = { FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) }),
    )
}
