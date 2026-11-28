package com.github.kr328.clash.common.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build

object WifiSsid {
    private const val UNKNOWN_SSID = "<unknown ssid>"

    fun normalize(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty())
            return null

        val unquoted = if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\""))
            value.substring(1, value.length - 1)
        else
            value

        val normalized = unquoted.trim()
        if (normalized.isEmpty() || normalized.equals(UNKNOWN_SSID, ignoreCase = true))
            return null

        return normalized
    }

    fun fromCapabilities(capabilities: NetworkCapabilities?): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val info = runCatching { capabilities?.transportInfo as? WifiInfo }.getOrNull()
            normalize(info?.ssid)?.let { return it }
        }

        return null
    }

    fun current(context: Context): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            fromCapabilities(caps)?.let { return it }
        }

        val info = runCatching {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo
        }.getOrNull()

        return normalize(info?.ssid)
    }

    fun fromCapabilities(context: Context, capabilities: NetworkCapabilities?): String? {
        return fromCapabilities(capabilities) ?: current(context)
    }
}
