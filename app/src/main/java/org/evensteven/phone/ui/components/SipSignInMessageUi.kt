package org.evensteven.phone.ui.components

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.calls.FailureBlame
import org.evensteven.phone.calls.FailureVerdict
import org.evensteven.phone.calls.RetryAdvice
import org.evensteven.phone.model.SipSignInKind
import org.evensteven.phone.model.SipSignInMessage

/**
 * #864 part 1: connectivity read for the sign-in messages. [hasInternet] is the
 * device's own verdict (a default network with the INTERNET capability);
 * [internetDetail] is what Android reports about its transports, lowercase,
 * joined — or null when no default network is readable at all.
 */
object SipSignInConnectivity {

    fun hasInternet(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    fun internetDetail(context: Context): String? = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        TRANSPORT_NAMES.filter { caps.hasTransport(it.first) }
            .joinToString(", ") { it.second }
            .takeIf { it.isNotBlank() }
    }.getOrNull()

    private val TRANSPORT_NAMES = listOf(
        NetworkCapabilities.TRANSPORT_WIFI to "wifi",
        NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
        NetworkCapabilities.TRANSPORT_VPN to "vpn",
        NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet",
        NetworkCapabilities.TRANSPORT_BLUETOOTH to "bluetooth",
    )
}

/** The rendered sign-in message: one main line plus the small lines under it. */
data class SipSignInUiText(
    val main: String,
    val smallLines: List<String>,
)

/**
 * #864 part 1 wording (issue final): resolves the strings for one sign-in
 * message. smallLines carries only non-blank lines, in order.
 */
@Composable
fun sipSignInUiText(message: SipSignInMessage): SipSignInUiText {
    val main = when (message.kind) {
        SipSignInKind.REFUSED_WITH_REASON ->
            stringResource(R.string.sip_signin_failed_server_said, message.serverPhrase.orEmpty())
        SipSignInKind.REFUSED_NO_REASON -> stringResource(R.string.sip_signin_failed_no_reason)
        SipSignInKind.NO_ANSWER -> stringResource(R.string.sip_signin_no_answer)
        SipSignInKind.NO_INTERNET -> stringResource(R.string.sip_signin_no_internet)
    }
    val smallLines = when (message.kind) {
        SipSignInKind.REFUSED_WITH_REASON, SipSignInKind.REFUSED_NO_REASON -> buildList {
            message.sipCode?.let { add(stringResource(R.string.sip_signin_code, it)) }
            message.meaningCode?.let { code -> meaningRes(code)?.let { add(stringResource(it)) } }
        }
        SipSignInKind.NO_ANSWER, SipSignInKind.NO_INTERNET -> buildList {
            message.technicalDetail?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }
    return SipSignInUiText(main = main, smallLines = smallLines)
}

/** The meaning line resource for a SIP code that has one, else null. */
private fun meaningRes(code: Int): Int? = when (code) {
    401 -> R.string.sip_signin_meaning_401
    403 -> R.string.sip_signin_meaning_403
    404 -> R.string.sip_signin_meaning_404
    503 -> R.string.sip_signin_meaning_503
    else -> null
}

/**
 * #864 part 1: the failure verdict for the sign-in dialog. blame is the network
 * (the line never signed in), retry advice unknown (nothing suggested), and
 * the echo names the kind for the codes-only log.
 */
fun failureVerdictForSignIn(uiText: SipSignInUiText, message: SipSignInMessage): FailureVerdict =
    FailureVerdict(
        plainMessage = uiText.main,
        exactCode = uiText.smallLines.joinToString("\n"),
        retryAdvice = RetryAdvice.unknown,
        blame = FailureBlame.network,
        rawChainEcho = "sipSignIn kind=" + message.kind.name + " code=" + (message.sipCode?.toString() ?: "-"),
        serverSaid = if (message.kind == SipSignInKind.REFUSED_WITH_REASON) message.serverPhrase else null,
    )

/**
 * #864 part 1: the card lines for one sign-in message: the main line then each
 * small line, tagged for tests.
 */
@Composable
fun SipSignInLines(
    message: SipSignInMessage,
    modifier: Modifier = Modifier,
    color: Color? = null,
) {
    val ui = sipSignInUiText(message)
    Column(modifier = modifier) {
        Text(
            text = ui.main,
            style = MaterialTheme.typography.labelSmall,
            color = color ?: MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("sip_signin_main"),
        )
        ui.smallLines.forEachIndexed { index, line ->
            val tag = when {
                message.kind == SipSignInKind.REFUSED_WITH_REASON ||
                    message.kind == SipSignInKind.REFUSED_NO_REASON -> if (index == 0) "sip_signin_code" else "sip_signin_meaning"
                else -> "sip_signin_detail"
            }
            Text(
                text = line,
                style = MaterialTheme.typography.labelSmall,
                color = color ?: MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag(tag),
            )
        }
    }
}
