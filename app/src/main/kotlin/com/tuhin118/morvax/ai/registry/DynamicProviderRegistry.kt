package com.tuhin118.morvax.ai.registry

import com.tuhin118.morvax.ai.contract.AiProvider
import com.tuhin118.morvax.ai.model.AdapterImplementationStatus
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.ApiKeySlot
import com.tuhin118.morvax.ai.model.BuiltInProviderCatalog
import com.tuhin118.morvax.ai.model.OverallProviderAvailability
import com.tuhin118.morvax.ai.model.ProviderAvailabilityBreakdown
import com.tuhin118.morvax.ai.model.ProviderDescriptor
import com.tuhin118.morvax.ai.model.ProviderVaultHealth
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.core.state.ConnectionMode
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class DynamicProviderRegistry(
    initialDescriptors: List<ProviderDescriptor> = BuiltInProviderCatalog.defaultDescriptors,
    initialAdapters: List<AiProvider> = emptyList()
) {

    private val baseDescriptors = ConcurrentHashMap<String, ProviderDescriptor>()
    private val registeredAdapters = ConcurrentHashMap<String, AiProvider>()

    init {
        for (descriptor in initialDescriptors) {
            val normalizedId = normalizeProviderId(descriptor.providerId) ?: continue
            baseDescriptors[normalizedId] = descriptor.copy(
                providerId = normalizedId,
                isImplemented = false
            )
        }
        for (adapter in initialAdapters) {
            registerAdapter(adapter)
        }
    }

    fun registerDescriptor(descriptor: ProviderDescriptor): Boolean {
        val normalizedId = normalizeProviderId(descriptor.providerId) ?: return false
        baseDescriptors[normalizedId] = descriptor.copy(
            providerId = normalizedId,
            isImplemented = false
        )
        return true
    }

    fun registerAdapter(adapter: AiProvider): Boolean {
        val normalizedId = normalizeProviderId(adapter.providerKey) ?: return false
        registeredAdapters[normalizedId] = adapter
        if (!baseDescriptors.containsKey(normalizedId)) {
            baseDescriptors[normalizedId] = ProviderDescriptor(
                providerId = normalizedId,
                displayName = adapter.id.displayName,
                defaultModelId = adapter.id.defaultModelId,
                supportsCustomEndpoint = normalizedId == "CUSTOM_OPENAI",
                protocolVersion = adapter.protocolVersion,
                capabilities = adapter.capabilities,
                isImplemented = false
            )
        }
        return true
    }

    fun getCompatibleAdapter(providerId: String): AiProvider? {
        val normalizedId = normalizeProviderId(providerId) ?: return null
        val adapter = registeredAdapters[normalizedId] ?: return null
        return if (isAdapterCompatible(adapter)) adapter else null
    }

    fun getImplementationStatus(providerId: String): AdapterImplementationStatus {
        val normalizedId = normalizeProviderId(providerId)
            ?: return AdapterImplementationStatus.NOT_IMPLEMENTED
        val adapter = registeredAdapters[normalizedId]
            ?: return AdapterImplementationStatus.NOT_IMPLEMENTED
        return if (isAdapterCompatible(adapter)) {
            AdapterImplementationStatus.IMPLEMENTED_COMPATIBLE
        } else {
            AdapterImplementationStatus.INCOMPATIBLE_ADAPTER
        }
    }

    fun getDescriptor(providerId: String): ProviderDescriptor? {
        val normalizedId = normalizeProviderId(providerId) ?: return null
        val base = baseDescriptors[normalizedId] ?: return null
        val adapter = registeredAdapters[normalizedId]
        val compatible = adapter != null && isAdapterCompatible(adapter)
        return base.copy(
            protocolVersion = adapter?.protocolVersion ?: base.protocolVersion,
            capabilities = adapter?.capabilities ?: base.capabilities,
            isImplemented = compatible
        )
    }

    fun getAllDescriptors(): List<ProviderDescriptor> {
        return baseDescriptors.keys
            .sortedWith(compareBy<String> { it != "GEMINI" }.thenBy { it })
            .mapNotNull { getDescriptor(it) }
    }

    fun evaluateAvailability(
        providerId: String,
        slotStatuses: Map<ApiKeySlot, VaultKeyStatus>,
        connectionMode: ConnectionMode
    ): ProviderAvailabilityBreakdown {
        val adapterStatus = getImplementationStatus(providerId)
        val vaultHealth = classifyVaultHealth(slotStatuses)

        val overall = when {
            adapterStatus == AdapterImplementationStatus.NOT_IMPLEMENTED ->
                OverallProviderAvailability.UNAVAILABLE_NOT_IMPLEMENTED
            adapterStatus == AdapterImplementationStatus.INCOMPATIBLE_ADAPTER ->
                OverallProviderAvailability.UNAVAILABLE_INCOMPATIBLE_ADAPTER
            vaultHealth == ProviderVaultHealth.ALL_SLOTS_MISSING ->
                OverallProviderAvailability.UNAVAILABLE_NO_KEYS
            vaultHealth == ProviderVaultHealth.MASTER_KEY_UNRECOVERABLE ||
                vaultHealth == ProviderVaultHealth.ALL_CONFIGURED_CORRUPTED ||
                vaultHealth == ProviderVaultHealth.TEMPORARY_UNAVAILABLE ->
                OverallProviderAvailability.UNAVAILABLE_VAULT_ERROR
            connectionMode != ConnectionMode.ONLINE ->
                OverallProviderAvailability.UNAVAILABLE_OFFLINE_OR_DEGRADED
            else ->
                OverallProviderAvailability.READY
        }

        return ProviderAvailabilityBreakdown(
            adapterStatus = adapterStatus,
            vaultHealth = vaultHealth,
            connectivityStatus = connectionMode,
            overallAvailability = overall
        )
    }

    fun isAdapterCompatible(adapter: AiProvider): Boolean {
        val normalizedId = normalizeProviderId(adapter.providerKey) ?: return false
        if (normalizedId.isEmpty()) return false
        if (adapter.protocolVersion != AiBounds.SUPPORTED_PROTOCOL_VERSION) return false
        val caps = adapter.capabilities
        if (caps.maxContextMessages <= 0) return false
        if (caps.maxOutputTokensLimit < AiBounds.MIN_OUTPUT_TOKENS) return false
        return true
    }

    private fun classifyVaultHealth(
        slotStatuses: Map<ApiKeySlot, VaultKeyStatus>
    ): ProviderVaultHealth {
        val statuses = ApiKeySlot.entries.map { slotStatuses[it] ?: VaultKeyStatus.MISSING }
        if (statuses.any { it == VaultKeyStatus.PRESENT }) {
            return ProviderVaultHealth.HAS_PRESENT_KEY
        }
        if (statuses.all { it == VaultKeyStatus.MISSING }) {
            return ProviderVaultHealth.ALL_SLOTS_MISSING
        }
        if (statuses.any { it == VaultKeyStatus.UNRECOVERABLE }) {
            return ProviderVaultHealth.MASTER_KEY_UNRECOVERABLE
        }
        if (statuses.any { it == VaultKeyStatus.TEMPORARY_UNAVAILABLE || it == VaultKeyStatus.STORAGE_UNCERTAIN }) {
            return ProviderVaultHealth.TEMPORARY_UNAVAILABLE
        }
        return ProviderVaultHealth.ALL_CONFIGURED_CORRUPTED
    }

    companion object {
        fun normalizeProviderId(rawId: String): String? {
            val normalized = rawId.trim().uppercase(Locale.US)
            return if (AiBounds.PROVIDER_ID_REGEX.matches(normalized)) normalized else null
        }
    }
}
