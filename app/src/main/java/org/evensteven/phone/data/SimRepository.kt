package org.evensteven.phone.data

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.PhoneAccountHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor

data class BoundSimLine<T>(val descriptor: SimLineDescriptor, val handle: T, val subscriptionId: Int? = null)

// A handle can be reassigned without changing its ID. Slot and display labels can move.
internal fun <T> BoundSimLine<T>.revalidate(read: () -> List<BoundSimLine<T>>): T? {
    val fresh = read().singleOrNull { it.descriptor.id == descriptor.id } ?: return null
    return fresh.handle.takeIf { it == handle && fresh.subscriptionId == subscriptionId }
}

enum class SimStatus { READY, EMPTY, RESTRICTED, UNAVAILABLE }

data class SimInventory(val status: SimStatus, val bindings: List<BoundSimLine<PhoneAccountHandle>> = emptyList()) {
    val lines = bindings.map { it.descriptor }
}

class SimRepository(context: Context) {
    private val app = context.applicationContext
    private val discovery = SimDiscovery(app)
    private val prefs = app.getSharedPreferences("evensteven_sim_prefs", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(load())
    val inventory = current.asStateFlow()

    @Synchronized
    fun refreshSims(): SimInventory = load().also { current.value = it }

    private fun canRead() =
        app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    private fun load(): SimInventory {
        if (!canRead()) return SimInventory(SimStatus.RESTRICTED)
        return try {
            val bindings = discovery.read().map { line ->
                val name = getCustomName(line.descriptor.id)
                line.copy(descriptor = line.descriptor.copy(customName = name))
            }
            when {
                !canRead() -> SimInventory(SimStatus.RESTRICTED)
                bindings.isEmpty() -> SimInventory(SimStatus.EMPTY)
                bindings.distinctBy { it.descriptor.id }.size != bindings.size -> SimInventory(SimStatus.UNAVAILABLE)
                else -> SimInventory(SimStatus.READY, bindings)
            }
        } catch (_: SecurityException) {
            SimInventory(SimStatus.RESTRICTED)
        } catch (_: RuntimeException) {
            SimInventory(SimStatus.UNAVAILABLE)
        }
    }

    fun getCustomName(id: CallLineId.Sim): String =
        prefs.getString(customNameKey(id), "").orEmpty()

    fun setCustomName(id: CallLineId.Sim, customName: String) {
        val cleaned = customName.trim()
        prefs.edit().apply {
            if (cleaned.isEmpty()) remove(customNameKey(id))
            else putString(customNameKey(id), cleaned)
        }.apply()
        refreshSims()
    }

    fun revalidateHandle(selected: SimInventory, id: CallLineId.Sim): PhoneAccountHandle? =
        selected.bindings.singleOrNull { it.descriptor.id == id }
            ?.revalidate { refreshSims().bindings }

    fun findHandle(id: CallLineId.Sim): PhoneAccountHandle? {
        if (!canRead()) return null
        return current.value.bindings.singleOrNull { it.descriptor.id == id }?.handle
    }

    fun resolveLabelForHandle(handle: PhoneAccountHandle?): String {
        if (handle == null || !canRead()) return "SIM"
        return current.value.bindings.singleOrNull { it.handle == handle }?.descriptor?.effectiveLabel
            ?: getCustomName(handle.lineId()).ifBlank { "SIM" }
    }

    fun resolveBySystemLogIds(componentName: String?, accountId: String?): Pair<CallLineId.Sim?, String> {
        if (accountId.isNullOrBlank() || !canRead()) return null to "SIM"
        val component = componentName?.let(ComponentName::unflattenFromString)
        val className = component?.className ?: componentName
        val match = current.value.bindings.singleOrNull {
            it.handle.id == accountId && when {
                component != null -> it.handle.componentName == component
                className.isNullOrBlank() -> true
                else -> it.handle.componentName.className == className
            }
        }
        if (match != null) return match.descriptor.id to match.descriptor.effectiveLabel
        if (className.isNullOrBlank()) return null to "SIM"
        val id = CallLineId.Sim(className, accountId)
        return id to getCustomName(id).ifBlank { "SIM" }
    }

    private fun customNameKey(id: CallLineId.Sim) = "sim_name_${id.storageKey}"
}
