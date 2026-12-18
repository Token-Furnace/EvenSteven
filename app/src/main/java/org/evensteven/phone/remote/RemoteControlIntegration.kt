package org.evensteven.phone.remote

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.remotecontrol.RemoteControlActionKind
import org.evensteven.remotecontrol.RemoteControlActionPayload
import org.evensteven.remotecontrol.RemoteControlHandlerResult
import org.evensteven.remotecontrol.RemoteControlRequestContext
import org.evensteven.remotecontrol.RemoteControlRequestHandler
import org.evensteven.remotecontrol.RemoteControlTransport

/**
 * #489 W6 integration glue: real handler + W4-backed hooks for the W1
 * loopback server. Replaces RemoteControlStubHandler at the single
 * SipForegroundService start site; the stub stays for tests/callers that
 * want transport-only behaviour.
 *
 * Action names follow the PR #502 schema (`seen.get`, `action.*`,
 * `session.status|stop`); the signed payload is the W3 canonical
 * RemoteControlActionRequest JSON. Results/rejections map onto the
 * schema error-code enum the W1 pipeline sanitizes against.
 */
object RemoteControlIntegration {

    fun startServer(context: Context): Boolean {
        val app = EvenStevenApp.instance
        return RemoteControlAppServer.start(
            filesDir = context.applicationContext.filesDir,
            handler = RegistryRequestHandler(app),
            hooks = ManagerHooks(app),
        )
    }

    fun stopServer() = RemoteControlAppServer.stop()

    /** Marker written by the settings kill-switch so SFS keep-alive sees it. */
    fun enabledMarker(context: Context) =
        java.io.File(
            RemoteControlKeyLoader.remoteControlDir(context.applicationContext.filesDir),
            RemoteControlKeyLoader.ENABLED_MARKER_NAME
        )
}

/**
 * W4-backed hooks: enablement = session manager OR the settings marker
 * file; keys = RemoteControlKeyStore (fail-closed); first authenticated
 * request per transport opens a session (banner + idle timer), later
 * ones refresh the idle timer.
 */
private class ManagerHooks(private val app: EvenStevenApp) : RemoteControlAppServer.Hooks {

    private val manager get() = app.remoteControlSessionManager

    override fun isEnabled(): Boolean =
        runCatching { manager.state.value.isEnabled }.getOrDefault(false) ||
            RemoteControlKeyLoader.isEnabled(app.applicationContext.filesDir)

    override fun enrolledKeysX509(): Map<String, ByteArray> =
        runCatching { app.remoteControlKeyStore.loadVerifierKeys() }
            .getOrDefault(emptyMap())

    override fun onAuthenticatedRequest(transport: RemoteControlTransport, peerLabel: String) {
        val state = manager.state.value
        if (transport in state.activeTransports) {
            manager.onRequestObserved()
        } else {
            manager.onSessionOpened(transport)
        }
    }
}

/** W2/W3 registry dispatcher behind the W1 pipeline handler interface. */
private class RegistryRequestHandler(
    private val app: EvenStevenApp,
) : RemoteControlRequestHandler {

    override fun handle(context: RemoteControlRequestContext): RemoteControlHandlerResult =
        when (context.envelope.action) {
            "session.status", "ping" -> sessionStatus(context)
            "session.stop" -> {
                // Respond first, stop shortly after (listener close must
                // not eat this response).
                Thread {
                    Thread.sleep(100)
                    app.remoteControlSessionManager.stopAll()
                }.start()
                RemoteControlHandlerResult.Result("{\"stopped\":true}")
            }
            "seen.get", "seen" -> seen()
            "action.tap", "action.text", "action.key", "act" -> act(context)
            else -> RemoteControlHandlerResult.Error(
                code = "UNSUPPORTED_ACTION",
                message = "unknown action: ${context.envelope.action}"
            )
        }

    private fun sessionStatus(context: RemoteControlRequestContext): RemoteControlHandlerResult {
        val state = app.remoteControlSessionManager.state.value
        val transportName = when (context.transport) {
            RemoteControlTransport.TSNET -> "tsnet"
            RemoteControlTransport.ADB_LOOPBACK -> "loopback"
        }
        return RemoteControlHandlerResult.Result(
            "{\"active\":${state.activeSessionCount > 0}," +
                "\"controllerLabel\":\"${escapeJson(context.peerLabel)}\"," +
                "\"transport\":\"$transportName\"," +
                "\"idleTimeoutSec\":${RemoteControlSessionManager.DEFAULT_IDLE_TIMEOUT_MS / 1000}}"
        )
    }

    private fun seen(): RemoteControlHandlerResult {
        val snapshot = RemoteControlRegistry.captureSeenOnMain()
            ?: return RemoteControlHandlerResult.Error(
                code = "INTERNAL",
                message = "no host registered or semantics root unavailable"
            )
        return RemoteControlHandlerResult.Result(snapshot.toCanonicalJson())
    }

    private fun act(context: RemoteControlRequestContext): RemoteControlHandlerResult {
        val parsed = RemoteControlActionPayload.parse(context.envelope.payloadCanonicalJson)
            ?: return RemoteControlHandlerResult.Error(
                code = "INVALID_PAYLOAD",
                message = "payload is not a canonical action request"
            )
        // Envelope target wins (guard already emergency-checked it);
        // planner re-checks as defense in depth.
        val request = parsed.copy(
            kind = kindFor(context.envelope.action, parsed.kind),
            targetNumber = context.envelope.targetNumber ?: parsed.targetNumber,
        )
        return when (val exec = RemoteControlRegistry.executeOnMain(request)) {
            is RemoteControlExecution.SeenCaptured ->
                RemoteControlHandlerResult.Result(exec.snapshot.toCanonicalJson())
            is RemoteControlExecution.TapPerformed ->
                RemoteControlHandlerResult.Result(
                    "{\"performed\":\"tap\",\"nodeId\":\"${escapeJson(exec.nodeId)}\"}"
                )
            is RemoteControlExecution.TextPerformed ->
                RemoteControlHandlerResult.Result(
                    "{\"performed\":\"text\",\"nodeId\":\"${escapeJson(exec.nodeId)}\"}"
                )
            is RemoteControlExecution.KeyPerformed ->
                RemoteControlHandlerResult.Result(
                    "{\"performed\":\"key\",\"key\":\"${escapeJson(exec.key)}\"}"
                )
            is RemoteControlExecution.DtmfPerformed ->
                RemoteControlHandlerResult.Result(
                    "{\"performed\":\"dtmf\",\"nodeId\":\"${escapeJson(exec.nodeId)}\"}"
                )
            is RemoteControlExecution.Rejected -> RemoteControlHandlerResult.Error(
                code = errorCodeFor(exec.reason),
                message = "action rejected: ${exec.reason}"
            )
            RemoteControlExecution.Unavailable -> RemoteControlHandlerResult.Error(
                code = "INTERNAL",
                message = "no host registered, semantics root unavailable, or main-thread timeout"
            )
        }
    }

    private fun kindFor(envelopeAction: String, payloadKind: RemoteControlActionKind) =
        when (envelopeAction) {
            "action.tap" -> RemoteControlActionKind.TAP
            "action.text" -> RemoteControlActionKind.TEXT
            "action.key" -> RemoteControlActionKind.KEY
            else -> payloadKind
        }

    private fun errorCodeFor(reason: String): String = when (reason) {
        "EMERGENCY_NUMBER" -> "EMERGENCY_NUMBER_BLOCKED"
        "TARGET_NOT_FOUND" -> "REF_NOT_FOUND"
        "TARGET_NOT_CLICKABLE", "TARGET_NOT_EDITABLE" -> "NOT_ENABLED"
        "INVALID_REQUEST" -> "INVALID_PAYLOAD"
        else -> "INVALID_PAYLOAD"
    }

    private fun escapeJson(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")
}
