package dev.synatools.app.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import dev.synatools.app.R

/** Optional floating status chip. It never changes the target app or graphics driver itself. */
class PatchStatusOverlayService : Service() {
  private var windowManager: WindowManager? = null
  private var overlayView: LinearLayout? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("overlay_enabled", false).apply()
        removeOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_UPDATE, null -> {
        val packageName = intent?.getStringExtra(EXTRA_PACKAGE)
          ?: getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("active_package", "")
          .orEmpty()
        val appName = intent?.getStringExtra(EXTRA_APP)
          ?: getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("active_app", "Patched app")
          .orEmpty()
        val driverName = intent?.getStringExtra(EXTRA_DRIVER)
          ?: getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("active_driver", "Driver")
          .orEmpty()
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "PATCHED"
        val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1
        if (packageName.isBlank()) {
          stopSelf()
          return START_NOT_STICKY
        }
        startStatusForeground()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)) {
          showOverlay(appName, driverName, packageName, status, progress)
        } else {
          stopForeground(STOP_FOREGROUND_REMOVE)
          stopSelf()
        }
      }
    }
    return START_STICKY
  }

  private fun startStatusForeground() {
    val manager = getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      manager.createNotificationChannel(
        NotificationChannel(CHANNEL_ID, "SynaTools patch status", NotificationManager.IMPORTANCE_LOW)
      )
    }
    val openApp = PendingIntent.getActivity(
      this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_launcher_foreground)
      .setContentTitle("SynaTools patch status")
      .setContentText("Floating status is active")
      .setContentIntent(openApp)
      .setOngoing(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .build()
    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun showOverlay(appName: String, driverName: String, packageName: String, status: String, progress: Int) {
    removeOverlay()
    val wm = getSystemService(WINDOW_SERVICE) as WindowManager
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), dp(8), dp(6), dp(8))
      background = GradientDrawable().apply {
        setColor(Color.rgb(24, 29, 42))
        cornerRadius = dp(18).toFloat()
        setStroke(dp(1), Color.rgb(0, 210, 170))
      }
    }
    val label = TextView(this).apply {
      text = buildString {
        append("SYN  •  $status")
        if (progress in 0..100) append("  $progress%")
        append("\\n$appName  •  $driverName")
        append("\\n$packageName")
      }
      setTextColor(Color.WHITE)
      textSize = 11f
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      maxLines = 2
      setPadding(dp(2), 0, dp(8), 0)
    }
    val close = Button(this).apply {
      text = "×"
      textSize = 16f
      minWidth = dp(36)
      minimumWidth = dp(36)
      setPadding(0, 0, 0, 0)
      setOnClickListener {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("overlay_enabled", false).apply()
        removeOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
    root.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    root.addView(close, LinearLayout.LayoutParams(dp(36), dp(36)))
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.WRAP_CONTENT,
      WindowManager.LayoutParams.WRAP_CONTENT,
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
      PixelFormat.TRANSLUCENT
    ).apply {
      gravity = Gravity.TOP or Gravity.END
      x = dp(12)
      y = dp(72)
    }
    try {
      wm.addView(root, params)
      windowManager = wm
      overlayView = root
    } catch (_: SecurityException) {
      stopSelf()
    } catch (_: Exception) {
      stopSelf()
    }
  }

  private fun removeOverlay() {
    val view = overlayView ?: return
    runCatching { windowManager?.removeView(view) }
    overlayView = null
    windowManager = null
  }

  private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

  override fun onDestroy() {
    removeOverlay()
    super.onDestroy()
  }

  companion object {
    const val ACTION_UPDATE = "dev.synatools.app.action.UPDATE_PATCH_OVERLAY"
    const val ACTION_STOP = "dev.synatools.app.action.STOP_PATCH_OVERLAY"
    const val EXTRA_PACKAGE = "package_name"
    const val EXTRA_APP = "app_name"
    const val EXTRA_DRIVER = "driver_name"
    const val EXTRA_STATUS = "patch_status"
    const val EXTRA_PROGRESS = "patch_progress"
    private const val CHANNEL_ID = "synatools_patch_status"
    private const val NOTIFICATION_ID = 7201
    private const val PREFS = "synatools_patch_status"

    fun update(
      context: Context,
      packageName: String,
      appName: String,
      driverName: String,
      status: String = "PATCHED",
      progress: Int = -1
    ) {
      val intent = Intent(context, PatchStatusOverlayService::class.java).apply {
        action = ACTION_UPDATE
        putExtra(EXTRA_PACKAGE, packageName)
        putExtra(EXTRA_APP, appName)
        putExtra(EXTRA_DRIVER, driverName)
        putExtra(EXTRA_STATUS, status)
        putExtra(EXTRA_PROGRESS, progress)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
      else context.startService(intent)
    }

    fun stop(context: Context) {
      context.startService(Intent(context, PatchStatusOverlayService::class.java).setAction(ACTION_STOP))
    }
  }
}
