package org.evensteven.phone.sip

import android.content.Context
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineFactoryContext
import org.evensteven.phone.sip.SipEngineFactoryProvider
import org.evensteven.phone.sip.SipEngineKind

/**
 * Issue #25: Linphone adapter discovered through ServiceLoader.
 *
 * Lives in the `:engine-linphone` module with the adapter itself, so an
 * engine-free build (`-PengineFree`) compiles no Linphone class and this
 * registration is not packaged. Registered in
 * `META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider`.
 */
class LinphoneSipEngineFactoryProvider : SipEngineFactoryProvider {

    override val kind: SipEngineKind = SipEngineKind.LINPHONE

    override fun create(context: SipEngineFactoryContext): SipEngine =
        LinphoneEngine(
            context = context.applicationContext as Context,
            listener = context.listener,
            embeddedTailscaleRelayProvider = context.embeddedTailscaleRelayProvider,
            socksRelayProvider = context.socksRelayProvider,
            socksTurnRelayProvider = context.socksTurnRelayProvider,
            relayTokenProvider = context.relayTokenProvider,
            onTransportRecovery = context.onTransportRecovery,
            pushContactParamsProvider = context.pushContactParamsProvider,
            embeddedTailscaleRunningProvider = context.embeddedTailscaleRunningProvider,
            cellularCallRingingProvider = context.cellularCallRingingProvider,
            diagnostics = context.diagnostics,
            isTailscaleAddress = context.isTailscaleAddress,
            sipTrustRoots = context.sipTrustRoots,
            debugBuild = context.debugBuild,
            fdroidWithoutAmr = context.fdroidWithoutAmr,
            smsRoleProof = context.smsRoleProof,
        )
}
