package tw.roadguard.aegis.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import tw.roadguard.aegis.ui.MainActivity

/**
 * M3：車用藍牙雙軌自動喚醒與斷線自動停止接收器。
 * 1. 偵測到指定車用藍牙連線時，先嘗試背景啟動前景定位服務（FGS）；
 *    若遭 Android 12+ 系統攔截，立即推送高優先通知讓駕駛點一下啟動。
 * 2. 偵測到斷線時通知 RoadGuardService 延遲 2 分鐘自動停止省電。
 */
class BluetoothAutoStartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        } ?: return

        val prefs = BluetoothAutoStartPrefs(context)
        if (!shouldTriggerForDevice(prefs.isEnabled, prefs.targetAddress, device.address)) {
            return
        }

        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> handleConnected(context, prefs.targetName ?: "車用藍牙")
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> handleDisconnected(context)
        }
    }

    private fun handleConnected(context: Context, deviceName: String) {
        val svcIntent = Intent(context, RoadGuardService::class.java).apply {
            action = RoadGuardService.ACTION_BT_AUTO_START
        }
        try {
            context.startForegroundService(svcIntent)
        } catch (e: Throwable) {
            val isFgsBlocked = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) ||
                e is IllegalStateException || e is SecurityException
            if (isFgsBlocked) {
                showTapToStartNotification(context, deviceName)
            }
        }
    }

    private fun handleDisconnected(context: Context) {
        val svcIntent = Intent(context, RoadGuardService::class.java).apply {
            action = RoadGuardService.ACTION_BT_DISCONNECTED
        }
        try {
            context.startService(svcIntent)
        } catch (_: Throwable) {
            // 若服務本來就未啟動，忽略即可
        }
    }

    private fun showTapToStartNotification(context: Context, deviceName: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channelId = "tw_roadguard_bt_wake"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "車用藍牙自動啟動通知",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "當系統限制背景啟動服務時，提供一鍵啟動測速與路況監控"
            }
            nm.createNotificationChannel(ch)
        }

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("from_bt_wake", true)
        }
        val pi = PendingIntent.getActivity(
            context,
            2001,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        val notification = builder
            .setContentTitle("🚗 已連線至「$deviceName」")
            .setContentText("點一下立即啟動測速照相與路況雷達")
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        nm.notify(2001, notification)
    }

    companion object {
        const val DISCONNECT_STOP_DELAY_MS = 120_000L

        fun shouldTriggerForDevice(enabled: Boolean, targetAddress: String?, eventAddress: String?): Boolean {
            if (!enabled) return false
            if (targetAddress.isNullOrBlank() || eventAddress.isNullOrBlank()) return false
            return targetAddress.equals(eventAddress, ignoreCase = true)
        }
    }
}

class BluetoothAutoStartPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("roadguard_bluetooth_prefs", Context.MODE_PRIVATE)

    var isEnabled: Boolean
        get() = prefs.getBoolean("bt_auto_start_enabled", false)
        set(value) = prefs.edit().putBoolean("bt_auto_start_enabled", value).apply()

    var targetAddress: String?
        get() = prefs.getString("bt_target_address", null)
        set(value) = prefs.edit().putString("bt_target_address", value).apply()

    var targetName: String?
        get() = prefs.getString("bt_target_name", null)
        set(value) = prefs.edit().putString("bt_target_name", value).apply()
}
