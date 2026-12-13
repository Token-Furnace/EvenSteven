package org.evensteven.phone.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.telecom.SipTelecomHelper

data class BoundSimLine(
    val descriptor: SimLineDescriptor,
    val handle: PhoneAccountHandle
)

/**
 * Discovers active cellular SIM accounts (GSM / VoLTE / VoWiFi / CDMA) via TelecomManager,
 * strictly excluding self-managed / VoIP accounts, and persists user-assigned custom SIM names.
 */
class SimRepository(private val context: Context) {

    private val appContext = context.applicationContext
    private val telecomManager = appContext.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _boundSims = MutableStateFlow<List<BoundSimLine>>(emptyList())
    val boundSims: StateFlow<List<BoundSimLine>> = _boundSims.asStateFlow()

    private val _sims = MutableStateFlow<List<SimLineDescriptor>>(emptyList())
    val sims: StateFlow<List<SimLineDescriptor>> = _sims.asStateFlow()

    init {
        refreshSims()
    }

    @SuppressLint("MissingPermission")
    fun refreshSims() {
        val hasPhoneState = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPhoneState) {
            _boundSims.value = emptyList()
            _sims.value = emptyList()
            return
        }

        val discovered = mutableListOf<BoundSimLine>()
        runCatching {
            val handles = telecomManager.callCapablePhoneAccounts.orEmpty()
            var slot = 0
            for (handle in handles) {
                // Strictly filter out our own VoIP account and any self-managed / SIP-only account
                if (handle.componentName.packageName == appContext.packageName) continue
                if (handle.id == SipTelecomHelper.ACCOUNT_ID) continue

                val phoneAccount = runCatching { telecomManager.getPhoneAccount(handle) }.getOrNull()
                    ?: continue
                val caps = phoneAccount.capabilities
                if ((caps and PhoneAccount.CAPABILITY_SELF_MANAGED) != 0) continue

                val isSimCapable = (caps and PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) != 0 ||
                    (caps and PhoneAccount.CAPABILITY_CALL_PROVIDER) != 0
                if (!isSimCapable) continue

                val id = CallLineId.Sim(
                    componentClassName = handle.componentName.className,
                    handleId = handle.id
                )
                val systemLabel = phoneAccount.label?.toString()?.trim().orEmpty()
                    .ifBlank { "SIM ${slot + 1}" }
                val rawAddress = phoneAccount.address?.toString().orEmpty()
                val phoneNumber = if (rawAddress.startsWith("tel:", ignoreCase = true)) {
                    Uri.decode(rawAddress.substringAfter(':'))
                } else {
                    ""
                }
                val customName = getCustomName(id)

                discovered.add(
                    BoundSimLine(
                        descriptor = SimLineDescriptor(
                            id = id,
                            slotIndex = slot,
                            systemLabel = systemLabel,
                            customName = customName,
                            phoneNumber = phoneNumber,
                            highlightColor = phoneAccount.highlightColor
                        ),
                        handle = handle
                    )
                )
                slot++
            }
        }

        _boundSims.value = discovered
        _sims.value = discovered.map { it.descriptor }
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

    fun findHandle(id: CallLineId.Sim): PhoneAccountHandle? =
        _boundSims.value.firstOrNull { it.descriptor.id == id }?.handle

    fun findDescriptor(id: CallLineId.Sim): SimLineDescriptor? =
        _sims.value.firstOrNull { it.id == id }

    fun resolveLabelForHandle(handle: PhoneAccountHandle?): String {
        if (handle == null) return "SIM"
        val id = CallLineId.Sim(handle.componentName.className, handle.id)
        findDescriptor(id)?.let { return it.effectiveLabel }
        val savedCustom = getCustomName(id)
        if (savedCustom.isNotBlank()) return savedCustom
        val systemLabel = runCatching {
            telecomManager.getPhoneAccount(handle)?.label?.toString()?.trim()
        }.getOrNull()
        return systemLabel?.ifBlank { null } ?: "SIM"
    }

    fun resolveBySystemLogIds(componentName: String?, accountId: String?): Pair<CallLineId.Sim?, String> {
        if (accountId.isNullOrBlank()) return null to "SIM"
        // Match by exact handleId (and component class name when present)
        val matched = _boundSims.value.firstOrNull { bound ->
            bound.handle.id == accountId &&
                (componentName.isNullOrBlank() ||
                    bound.handle.componentName.flattenToString().contains(componentName) ||
                    componentName.contains(bound.handle.componentName.className))
        } ?: _boundSims.value.firstOrNull { it.handle.id == accountId }

        if (matched != null) {
            return matched.descriptor.id to matched.descriptor.effectiveLabel
        }

        // Check if user previously named this SIM handle even if SIM is currently removed
        val className = componentName?.substringAfter('/')?.takeIf { it.isNotBlank() }
            ?: componentName.orEmpty()
        if (className.isNotBlank()) {
            val id = CallLineId.Sim(className, accountId)
            val saved = getCustomName(id)
            if (saved.isNotBlank()) return id to saved
            return id to "SIM"
        }
        return null to "SIM"
    }

    private fun customNameKey(id: CallLineId.Sim): String = "sim_name_${id.storageKey}"

    companion object {
        private const val PREFS_NAME = "evensteven_sim_prefs"
    }
}
