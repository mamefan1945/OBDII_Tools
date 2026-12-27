package com.obdiitools.bluetooth

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.obdiitools.MainActivity
import com.obdiitools.R
import com.obdiitools.data.PreferencesRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
@RequiresApi(Build.VERSION_CODES.S)
class OBDAdapterPresenceService : CompanionDeviceService() {
    @Inject lateinit var preferencesRepository: PreferencesRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Suppress("DEPRECATION")
    override fun onDeviceAppeared(address: String) = launchAppIfEnabled()

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) = launchAppIfEnabled()

    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED ||
            event.event == DevicePresenceEvent.EVENT_BT_CONNECTED) {
            launchAppIfEnabled()
        }
    }

    private fun launchAppIfEnabled() {
        scope.launch {
            val prefs = runCatching { preferencesRepository.userPreferences.first() }.getOrNull() ?: return@launch
            if (!prefs.autoLaunchOnAdapterPresence) return@launch
            withContext(Dispatchers.Main) {
                showLaunchNotification()
                val intent = Intent(this@OBDAdapterPresenceService, MainActivity::class.java).apply {
                    action = ACTION_ADAPTER_DETECTED
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                try {
                    startActivity(intent)
                } catch (_: Exception) {
                    showLaunchNotification()
                }
            }
        }
    }

    private fun showLaunchNotification() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "adapter_presence"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "OBD adapter detected", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 4102,
            Intent(this, MainActivity::class.java).apply {
                action = ACTION_ADAPTER_DETECTED
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            4102,
            NotificationCompat.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("OBD adapter nearby")
                .setContentText("Tap to open OBDII Tools and connect.")
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build(),
        )
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_ADAPTER_DETECTED = "com.obdiitools.ACTION_ADAPTER_DETECTED"
    }
}