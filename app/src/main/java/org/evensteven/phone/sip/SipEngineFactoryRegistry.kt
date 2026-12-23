package org.evensteven.phone.sip

/**
 * Injectable SIP engine factory map + explicit selection resolution (issue #47).
 *
 * Production wires only the engines this build actually bundles (both
 * providers register today: Linphone in :engine-linphone and BARESIP fail-closed
 * — see EvenStevenApp discovery). A second engine joins [factories] only
 * together with a real implementation and factory; merely knowing its
 * [SipEngineKind] never makes it available. [EngineSelection] decides
 * which kind a persisted choice selects; this registry is the only place
 * that turns a selection into a constructed instance, and it constructs
 * at most the selected kind's factory:
 *
 * - unavailable/absent selection -> [CreateResult.Unavailable], no factory
 *   is called and there is no implicit fallback to another engine;
 * - selected factory throws -> [CreateResult.Failed] (sanitized exception
 *   simple name only, never the throwable message), no other factory is
 *   called, so no second engine starts and no account registers on it;
 * - absent persisted choice -> [absentDefault] (Linphone today), so
 *   existing installations are unchanged.
 *
 * Pure JVM like [EngineSelection]: no Android imports, so the counting-
 * factory regression tests run on the host. The coordinator owns when
 * creation happens (including deferring a switch while a call or an
 * outgoing request is pending, via [decideSwitch]) and the #46 disposal
 * boundary; this class owns which factory may run.
 */
class SipEngineFactoryRegistry(
    factories: Map<SipEngineKind, (VoipEngineListener) -> SipEngine>,
    private val absentDefault: SipEngineKind? = EngineSelection.currentKind,
) {
    private val factories: Map<SipEngineKind, (VoipEngineListener) -> SipEngine> =
        factories.toMap()

    /** Kinds this build can actually construct — the availability set. */
    val availableKinds: Set<SipEngineKind> = this.factories.keys.toSet()

    sealed class CreateResult {
        data class Created(val kind: SipEngineKind, val engine: SipEngine) : CreateResult()
        data class Unavailable(val reason: SelectionUnavailableReason) : CreateResult()

        /** [errorCategory] is the throwable's simple class name only. */
        data class Failed(val kind: SipEngineKind, val errorCategory: String) : CreateResult()
    }

    fun resolveSelection(rawPresent: Boolean, raw: String?): Selection =
        EngineSelection.resolve(
            rawPresent = rawPresent,
            raw = raw,
            available = availableKinds,
            absentDefault = absentDefault,
        )

    /** Switch gate for an already-running engine; see [EngineSelection.decideSwitch]. */
    fun decideSwitch(
        rawPresent: Boolean,
        raw: String?,
        currentKind: SipEngineKind,
        hasActiveOrPendingCall: Boolean,
    ): EngineSelection.EngineSwitchDecision =
        EngineSelection.decideSwitch(
            rawPresent = rawPresent,
            raw = raw,
            available = availableKinds,
            absentDefault = absentDefault,
            currentKind = currentKind,
            hasActiveOrPendingCall = hasActiveOrPendingCall,
        )

    /**
     * Construct exactly the selected engine, or refuse without calling any
     * factory. Never substitutes another kind on absence or failure.
     */
    fun createSelected(
        rawPresent: Boolean,
        raw: String?,
        listener: VoipEngineListener,
    ): CreateResult = when (val selection = resolveSelection(rawPresent, raw)) {
        is Selection.Unavailable -> CreateResult.Unavailable(selection.reason)
        is Selection.Selected -> {
            val factory = factories[selection.kind]
                ?: return CreateResult.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE)
            try {
                CreateResult.Created(selection.kind, factory(listener))
            } catch (t: Throwable) {
                CreateResult.Failed(selection.kind, t.javaClass.simpleName)
            }
        }
    }
}
