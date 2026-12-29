package org.evensteven.voicemail.omtp

/** What the carrier's STATUS text means for this line. */
sealed interface ActivationReply {
    /** Mailbox is ready and the text carried a usable login. */
    data class Ready(
        val host: String,
        val port: Int,
        val userName: String,
        val password: String,
    ) : ActivationReply {
        override fun toString() = "Ready(host=$host, port=$port, login hidden)"
    }

    data class Refused(val reason: Reason) : ActivationReply

    enum class Reason {
        NOT_SUBSCRIBED,
        BLOCKED,
        CLIENT_NOT_ACCEPTED,
        MAILBOX_NOT_SET_UP,
        CARRIER_ERROR,
        INCOMPLETE_REPLY,
    }
}

/**
 * Reads the fields of a STATUS text.
 *
 * GSMA TS.46 section 2.8.4.2: `st` is the provisioning status (N new, R ready, P provisioned but
 * not active, U unknown, B blocked) and `rc` the return code, where 0 means success. Only N and R
 * with `rc=0` and a complete login are usable. Every other pair stops here; nothing is retried and
 * nothing is bought for the user.
 */
fun activationReply(fields: Map<String, String>): ActivationReply {
    val status = StatusMessage(fields)
    val reason = when (status.returnCode) {
        OmtpConstants.SUCCESS -> null
        OmtpConstants.VVM_CLIENT_UNKNOWN -> ActivationReply.Reason.CLIENT_NOT_ACCEPTED
        OmtpConstants.VVM_NOT_PROVISIONED,
        OmtpConstants.VVM_NOT_ACTIVATED -> ActivationReply.Reason.NOT_SUBSCRIBED
        OmtpConstants.MAILBOX_UNKNOWN,
        OmtpConstants.VVM_MAILBOX_NOT_INITIALIZED -> ActivationReply.Reason.MAILBOX_NOT_SET_UP
        OmtpConstants.SYSTEM_ERROR,
        OmtpConstants.SUBSCRIBER_ERROR -> ActivationReply.Reason.CARRIER_ERROR
        else -> ActivationReply.Reason.INCOMPLETE_REPLY
    } ?: when (status.provisioningStatus) {
        OmtpConstants.SUBSCRIBER_NEW, OmtpConstants.SUBSCRIBER_READY -> null
        OmtpConstants.SUBSCRIBER_PROVISIONED,
        OmtpConstants.SUBSCRIBER_UNKNOWN -> ActivationReply.Reason.NOT_SUBSCRIBED
        OmtpConstants.SUBSCRIBER_BLOCKED -> ActivationReply.Reason.BLOCKED
        else -> ActivationReply.Reason.INCOMPLETE_REPLY
    }
    if (reason != null) return ActivationReply.Refused(reason)
    if (!status.hasValidImapCredentials()) {
        return ActivationReply.Refused(ActivationReply.Reason.INCOMPLETE_REPLY)
    }
    return ActivationReply.Ready(
        host = status.parsedServerHost,
        port = status.imapPortInt,
        userName = status.imapUserName,
        password = status.imapPassword,
    )
}

/**
 * Whether the server says a message was heard.
 *
 * `\Seen` is the standard flag (RFC 3501 section 2.3.2). Telus also sets its own `\UNHEARD` on new
 * messages; when a server uses that flag at all, its absence means heard as well.
 */
fun isHeard(flags: Set<String>, serverUsesUnheardFlag: Boolean): Boolean =
    VvmImapClient.hasFlag(flags, OmtpConstants.FLAG_SEEN) ||
        (serverUsesUnheardFlag && !VvmImapClient.hasFlag(flags, "\\UNHEARD"))
