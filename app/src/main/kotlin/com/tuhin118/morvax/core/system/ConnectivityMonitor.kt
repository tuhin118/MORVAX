package com.tuhin118.morvax.core.system

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.tuhin118.morvax.core.state.ConnectionMode
import com.tuhin118.morvax.logs.manager.SystemLogManager
import com.tuhin118.morvax.logs.model.LogMetadataKey
import com.tuhin118.morvax.logs.model.LogScalar
import com.tuhin118.morvax.logs.model.SystemLogEventCode
import com.tuhin118.morvax.logs.model.SystemLogSeverity
import com.tuhin118.morvax.logs.model.SystemLogSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ConnectivityMonitor(
    context: Context,
    private val systemLogManager: SystemLogManager? = null
) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val logLock = Any()
    private var lastLoggedMode: ConnectionMode? = null

    private val _connectionMode = MutableStateFlow(evaluateCurrentMode())
    val connectionMode: StateFlow<ConnectionMode> = _connectionMode.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refresh()
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            applyMode(mapCapabilities(networkCapabilities))
        }

        override fun onLost(network: Network) {
            refresh()
        }

        override fun onUnavailable() {
            applyMode(ConnectionMode.OFFLINE)
        }
    }

    init {
        runCatching {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        }
        refresh()
    }

    fun refresh() {
        applyMode(evaluateCurrentMode())
    }

    private fun applyMode(newMode: ConnectionMode) {
        _connectionMode.value = newMode
        val logMgr = systemLogManager ?: return

        val transition = synchronized(logLock) {
            val prev = lastLoggedMode
            if (prev == newMode) {
                null
            } else {
                lastLoggedMode = newMode
                prev to newMode
            }
        } ?: return

        val (prevMode, currentMode) = transition
        val severity = when (currentMode) {
            ConnectionMode.ONLINE -> SystemLogSeverity.INFO
            ConnectionMode.DEGRADED,
            ConnectionMode.OFFLINE -> SystemLogSeverity.WARN
        }
        val metadata = buildMap {
            put(LogMetadataKey.CONNECTION_MODE, LogScalar.Text(currentMode.name))
            if (prevMode != null) {
                put(LogMetadataKey.PREVIOUS_MODE, LogScalar.Text(prevMode.name))
            }
        }
        logMgr.log(
            eventCode = SystemLogEventCode.NETWORK_STATE_CHANGED,
            source = SystemLogSource.CONNECTIVITY_MONITOR,
            metadata = metadata,
            severityOverride = severity
        )
    }

    private fun evaluateCurrentMode(): ConnectionMode {
        val cm = connectivityManager ?: return ConnectionMode.OFFLINE
        val activeNetwork = cm.activeNetwork ?: return ConnectionMode.OFFLINE
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return ConnectionMode.OFFLINE
        return mapCapabilities(capabilities)
    }

    private fun mapCapabilities(capabilities: NetworkCapabilities): ConnectionMode {
        val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (!hasInternet) {
            return ConnectionMode.OFFLINE
        }
        val isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return if (isValidated) {
            ConnectionMode.ONLINE
        } else {
            ConnectionMode.DEGRADED
        }
    }
}