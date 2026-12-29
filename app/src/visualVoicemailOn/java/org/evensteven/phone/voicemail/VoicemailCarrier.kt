package org.evensteven.phone.voicemail

/**
 * What a carrier's visual voicemail service needs. Android's own carrier configuration has no
 * values for Telus, so the app ships them.
 *
 * @property activationNumber where the activation text goes.
 * @property activationText exact body. GSMA TS.46 section 2.8.6 defines the fields: `pv` protocol
 * version, `ct` client type, `pt` the port the carrier sends its replies to (also in the manifest).
 * @property mailServers the servers that hold the same mailbox, so that a move between them needs no new consent.
 */
data class VoicemailCarrier(
    val activationNumber: String,
    val activationText: String,
    val deactivationText: String,
    val warnBeforeActivation: Boolean = false,
    val mailServers: Set<String> = emptySet(),
)

/**
 * Finds the entry by Android's carrier id, which tells a brand apart from resellers on the same
 * network (they share the 302-220 network code but may not have the service).
 */
fun voicemailCarrierFor(simCarrierId: Int): VoicemailCarrier? = CARRIERS[simCarrierId]

private const val TELUS_CARRIER_ID = 1404

private val CARRIERS = mapOf(
    TELUS_CARRIER_ID to VoicemailCarrier(
        warnBeforeActivation = true,
        activationNumber = "7723",
        // The form Telus is known to accept (observed 2026-12-27).
        activationText = "Activate:pv=11;ct=;pt=5499;",
        deactivationText = "Deactivate:pv=11;ct=",
        // Both seen on one line within an hour (2026-12-29).
        mailServers = setOf("vvmvwest.mobility.ca", "vvmveast.mobility.ca"),
    ),
)
