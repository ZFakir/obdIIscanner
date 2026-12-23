package com.swift.obd

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Automatically brings Swift 1.2 OBD to the foreground whenever a configured
 * car Bluetooth device (default: DEH-S4250BT) connects via ACL, A2DP, or HFP.
 */
class BluetoothAutoLaunchReceiver : BroadcastReceiver() {

    companion object {
        const val EXTRA_AUTO_LAUNCH_DEVICE = "auto_launched_by_bt"
        private const val CHANNEL_ID = "swift_obd_auto_launch"
        private const val NOTIF_ID = 4250
    }

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val isConnectEvent = when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED
            }
            else -> false
        }
        if (!isConnectEvent) return

        val device: BluetoothDevice = extractBluetoothDevice(intent) ?: return
        val deviceAddress = device.address
        val deviceName = try {
            device.name
        } catch (_: SecurityException) {
            null
        }

        if (!AutoLaunchPreferences.matchesDevice(context, deviceName, deviceAddress)) return
        if (!AutoLaunchPreferences.consumeLaunchDebounce(context)) return

        val label = deviceName?.takeIf { it.isNotBlank() } ?: deviceAddress ?: "Car Bluetooth"
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra(EXTRA_AUTO_LAUNCH_DEVICE, label)
        }

        val canDirectLaunch = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            Settings.canDrawOverlays(context)

        if (canDirectLaunch) {
            try {
                context.startActivity(launchIntent)
                return
            } catch (_: Exception) {
                // Fall through to full-screen/heads-up notification fallback
            }
        }

        postAutoLaunchNotification(context, label, launchIntent)
    }

    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    @SuppressLint("MissingPermission")
    private fun postAutoLaunchNotification(context: Context, deviceLabel: String, launchIntent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Car Bluetooth Auto-Launch",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Launches Swift 1.2 OBD when your car stereo connects"
            }
            nm.createNotificationChannel(channel)
        }

        val pending = PendingIntent.getActivity(
            context,
            NOTIF_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Connected to $deviceLabel")
            .setContentText("Tap to open Swift 1.2 OBD (enable Display over apps for hands-free launch)")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(NOTIF_ID, notification)
        } catch (_: Exception) {
        }
    }
}
