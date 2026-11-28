package com.github.kr328.clash

import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.design.NetworkSettingsDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

class NetworkSettingsActivity : BaseActivity<NetworkSettingsDesign>() {
    override suspend fun main() {
        val design = NetworkSettingsDesign(
            this,
            uiStore,
            ServiceStore(this),
            clashRunning,
        )

        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated ->
                            recreate()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        NetworkSettingsDesign.Request.StartAccessControlList ->
                            startActivity(AccessControlActivity::class.intent)
                        NetworkSettingsDesign.Request.WifiAutoSwitchEnabled ->
                            design.ensureWifiPermissions()
                    }
                }
            }
        }
    }

    private suspend fun NetworkSettingsDesign.ensureWifiPermissions() {
        val fineGranted = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
            startActivityForResult(
                ActivityResultContracts.RequestPermission(),
                Manifest.permission.ACCESS_FINE_LOCATION
            )

        if (!fineGranted) {
            ServiceStore(this@NetworkSettingsActivity).ssidAutoStopEnabled = false
            showToast(R.string.wifi_auto_stop_permission_required, ToastDuration.Long)
            recreate()
            return
        }

        if (!isLocationEnabled()) {
            showToast(R.string.wifi_auto_stop_location_disabled, ToastDuration.Long)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        ) {
            showToast(R.string.wifi_auto_stop_background_permission, ToastDuration.Long) {
                setAction(R.string.grant) {
                    launch {
                        startActivityForResult(
                            ActivityResultContracts.RequestPermission(),
                            Manifest.permission.ACCESS_BACKGROUND_LOCATION
                        )
                    }
                }
            }
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun isLocationEnabled(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getSystemService(LocationManager::class.java)?.isLocationEnabled == true
        } else {
            @Suppress("DEPRECATION")
            Settings.Secure.getInt(
                contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF
            ) != Settings.Secure.LOCATION_MODE_OFF
        }
    }
}
