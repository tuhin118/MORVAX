package com.tuhin118.morvax.core.system

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.tuhin118.morvax.core.state.ConnectionMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ConnectivityMonitor(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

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
            _connectionMode.value = mapCapabilities(networkCapabilities)
        }

        override fun onLost(network: Network) {
            refresh()
        }

        override fun onUnavailable() {
            _connectionMode.value = ConnectionMode.OFFLINE
        }
    }

    init {
        runCatching {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        }
        refresh()
    }

    fun refresh() {
        _connectionMode.value = evaluateCurrentMode()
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
