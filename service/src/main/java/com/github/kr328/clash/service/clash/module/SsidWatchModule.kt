package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.WifiSsid
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class SsidWatchModule(service: Service) : Module<SsidWatchModule.State>(service) {
    sealed class State {
        data class Matched(val ssid: String) : State()
        object Unmatched : State()
    }

    private sealed class Signal {
        data class Changed(val network: Network, val capabilities: NetworkCapabilities?) : Signal()
        data class Lost(val network: Network) : Signal()
        object Refresh : Signal()
    }

    private val targets: Set<String> = ServiceStore(service).let { store ->
        if (!store.ssidAutoStopEnabled) emptySet()
        else store.ssidAutoStopList.orEmpty().mapNotNull(WifiSsid::normalize).toSet()
    }

    fun initialMatchedSsid(): String? {
        if (targets.isEmpty())
            return null

        return WifiSsid.current(service)?.takeIf(targets::contains)
    }

    private fun createCallback(signals: Channel<Signal>): ConnectivityManager.NetworkCallback {
        fun onChanged(network: Network, capabilities: NetworkCapabilities?) {
            signals.trySend(Signal.Changed(network, capabilities))
        }

        fun onLostNetwork(network: Network) {
            signals.trySend(Signal.Lost(network))
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) = onChanged(network, null)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onChanged(network, caps)
                override fun onLost(network: Network) = onLostNetwork(network)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onChanged(network, null)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onChanged(network, caps)
                override fun onLost(network: Network) = onLostNetwork(network)
            }
        }
    }

    override suspend fun run() = coroutineScope {
        if (targets.isEmpty()) {
            Log.d("SsidWatchModule: disabled or empty target list")
            return@coroutineScope
        }

        Log.i("SsidWatchModule: watching targets=$targets")

        val connectivity = service.getSystemService<ConnectivityManager>() ?: return@coroutineScope
        val signals = Channel<Signal>(Channel.UNLIMITED)
        val callback = createCallback(signals)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        try {
            connectivity.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w("SsidWatchModule: register callback failed", e)
            return@coroutineScope
        }

        @Suppress("DEPRECATION")
        val broadcasts = receiveBroadcast(requireSelf = false, capacity = Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(ConnectivityManager.CONNECTIVITY_ACTION)
        }

        val broadcastJob = launch {
            for (intent in broadcasts) {
                signals.trySend(Signal.Refresh)
            }
        }

        val activeWifiNetworks = mutableMapOf<Network, String?>()
        var currentState: State = initialMatchedSsid()?.let { State.Matched(it) } ?: State.Unmatched
        var pendingState: State? = null
        var pendingDeadline = 0L

        fun pruneStaleNetworks() {
            val iterator = activeWifiNetworks.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val caps = runCatching { connectivity.getNetworkCapabilities(entry.key) }.getOrNull()
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    iterator.remove()
                } else {
                    WifiSsid.fromCapabilities(caps)?.let { entry.setValue(it) }
                }
            }
        }

        fun evaluateDesired(allowDirectQuery: Boolean): State? {
            activeWifiNetworks.values.firstOrNull { it != null && it in targets }?.let {
                return State.Matched(it)
            }

            if (activeWifiNetworks.isEmpty()) {
                if (allowDirectQuery) {
                    WifiSsid.current(service)?.takeIf(targets::contains)?.let {
                        return State.Matched(it)
                    }
                }
                return State.Unmatched
            }

            if (activeWifiNetworks.values.all { it != null }) {
                return State.Unmatched
            }

            if (allowDirectQuery) {
                val current = WifiSsid.current(service)
                if (current != null) {
                    return if (current in targets) State.Matched(current) else State.Unmatched
                }
            }

            return null
        }

        suspend fun emitIfChanged(next: State) {
            if (next != currentState) {
                currentState = next
                Log.i("SsidWatchModule: state -> $next")
                enqueueEvent(next)
            }
        }

        try {
            while (true) {
                val signal: Signal? = if (pendingState == null) {
                    signals.receive()
                } else {
                    val remaining = pendingDeadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) {
                        null
                    } else {
                        withTimeoutOrNull(remaining) { signals.receive() }
                    }
                }

                if (signal == null) {
                    val ready = pendingState
                    pendingState = null
                    pendingDeadline = 0L

                    if (ready != null) {
                        emitIfChanged(ready)
                    }
                    continue
                }

                var immediate = false
                when (signal) {
                    is Signal.Changed -> {
                        val ssid = WifiSsid.fromCapabilities(service, signal.capabilities)
                        if (ssid != null) {
                            activeWifiNetworks[signal.network] = ssid
                        } else if (!activeWifiNetworks.containsKey(signal.network)) {
                            activeWifiNetworks[signal.network] = null
                        }
                    }
                    is Signal.Lost -> {
                        activeWifiNetworks.remove(signal.network)
                    }
                    Signal.Refresh -> {
                        pruneStaleNetworks()
                        immediate = true
                    }
                }

                val desired = evaluateDesired(allowDirectQuery = immediate) ?: continue

                if (desired == currentState) {
                    pendingState = null
                    pendingDeadline = 0L
                } else if (immediate) {
                    pendingState = null
                    pendingDeadline = 0L
                    emitIfChanged(desired)
                } else if (desired != pendingState) {
                    pendingState = desired
                    val debounceMs = if (desired is State.Unmatched) LEAVE_DEBOUNCE_MS else JOIN_DEBOUNCE_MS
                    pendingDeadline = SystemClock.elapsedRealtime() + debounceMs
                }
            }
        } finally {
            withContext(NonCancellable) {
                broadcastJob.cancel()
                runCatching { connectivity.unregisterNetworkCallback(callback) }
                signals.close()
            }
        }
    }

    companion object {
        private const val JOIN_DEBOUNCE_MS = 1000L
        private const val LEAVE_DEBOUNCE_MS = 800L
    }
}
