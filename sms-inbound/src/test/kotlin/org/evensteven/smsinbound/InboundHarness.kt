package org.evensteven.smsinbound

/** Deterministic driver with a fake clock; records notifications. */
class InboundHarness(
    retentionCount: Int = 50,
    retentionBytes: Int = 64 * 1024,
    val config: InboundConfig = InboundConfig(
        retentionCount = retentionCount, retentionBytes = retentionBytes),
) {
    var state: InboundState = InboundAssembly.initial(config)
        private set
    val notifications = mutableListOf<AssembledMessage>()
    var now: Long = 0

    fun part(
        sender: String = "+100",
        reference: Int = 1,
        index: Int = 0,
        total: Int = 2,
        body: String = "x",
        subscription: Int = 1,
        at: Long = now,
        lookup: (String) -> String? = { null },
    ): AssemblyResult {
        now = at
        val result = InboundAssembly.onPart(
            state,
            IncomingPart(subscription, sender, reference, index, total, body, at),
            at,
            lookup)
        state = result.state
        result.notified?.let { notifications += it }
        return result
    }

    fun roleLost() {
        state = InboundAssembly.onRoleLost(state)
    }
}
