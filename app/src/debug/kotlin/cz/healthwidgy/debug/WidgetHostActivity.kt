package cz.healthwidgy.debug

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.activity.ComponentActivity

/**
 * A small home screen of its own for testing widgets without the real launcher, whose home screen holds
 * personal content (adb only). It places a widget in this app's own AppWidgetHost, opens the widget's
 * settings the way a launcher does after placement, shows the widget and sends it new size options. The
 * host listens for as long as this screen exists, also while the settings cover it, and logs the texts of
 * every frame the widget receives (`adb logcat -s WidgetHost`), so a frame replaced a moment later is not
 * missed.
 *
 * Binding needs a one-time grant: `adb shell appwidget grantbind --package <applicationId>` (revoke it
 * afterwards with `revokebind`).
 * - Place: `adb shell am start -n <applicationId>/cz.healthwidgy.debug.WidgetHostActivity --es provider SingleValueWidgetReceiver`.
 *   Frames before the settings are saved show the defaults. Saving draws the choice; "settings saved"
 *   follows when this screen gets the result, then a resize, as a launcher reports the size. To see where
 *   saving starts, mark it before tapping Save: `adb shell log -t WidgetHost saving`.
 * - Resize again: `... --ez resize true`. Remove the test widget: `... --ez clear true`.
 * - Glance's job stopped by One UI and run again later cannot be forced on demand: WorkManager backs a
 *   stopped job off and skips a forced run before that time ("executed before schedule").
 */
class WidgetHostActivity : ComponentActivity() {
  private lateinit var host: AppWidgetHost
  private lateinit var frame: FrameLayout
  private lateinit var status: TextView
  private var hostView: AppWidgetHostView? = null

  private val prefs get() = getSharedPreferences("widget_host", MODE_PRIVATE)
  private val manager get() = AppWidgetManager.getInstance(this)
  private val storedId get() = prefs.getInt(KEY_ID, AppWidgetManager.INVALID_APPWIDGET_ID)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    host = LoggingHost(applicationContext)
    status = TextView(this).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
    frame = FrameLayout(this)
    val root =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = dp(16)
        setPadding(pad, pad * 3, pad, pad)
        addView(status)
        addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260)))
      }
    setContentView(root)
    // Listen for the whole life of this screen, so frames drawn while the settings cover it are seen too.
    host.startListening()
    // A recreated screen shows the widget again instead of repeating the last command.
    if (savedInstanceState == null) handle(intent) else show(storedId)
  }

  override fun onDestroy() {
    host.stopListening()
    super.onDestroy()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handle(intent)
  }

  @Deprecated("The widget settings report back through the activity result, as they do to a launcher.")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    @Suppress("DEPRECATION")
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode != REQUEST_CONFIGURE) return
    if (resultCode == RESULT_OK) {
      Log.i(TAG, "settings saved")
      // A launcher reports the widget's size once the widget lands on the home screen.
      resize()
    } else {
      Log.i(TAG, "settings cancelled, widget removed")
      clear()
    }
  }

  private fun handle(intent: Intent) {
    val provider = intent.getStringExtra("provider")
    when {
      intent.getBooleanExtra("clear", false) -> clear()
      intent.getBooleanExtra("resize", false) -> resize()
      provider != null -> place(provider)
      else -> show(storedId)
    }
  }

  private fun place(provider: String) {
    removeTestWidgets()
    val id = host.allocateAppWidgetId()
    val component = ComponentName(packageName, "cz.healthwidgy.widget.$provider")
    if (!manager.bindAppWidgetIdIfAllowed(id, component)) {
      host.deleteAppWidgetId(id)
      report("Binding refused. Run: adb shell appwidget grantbind --package $packageName")
      return
    }
    prefs.edit().putInt(KEY_ID, id).putBoolean(KEY_TALL, false).apply()
    Log.i(TAG, "widget $id placed: $provider")
    show(id)
    // Like a launcher: the widget's settings open right after placement.
    if (manager.getAppWidgetInfo(id)?.configure != null) {
      host.startAppWidgetConfigureActivityForResult(this, id, 0, REQUEST_CONFIGURE, null)
    }
  }

  private fun show(id: Int): Boolean {
    val info = manager.getAppWidgetInfo(id)
    if (info == null) {
      report("No test widget placed.")
      return false
    }
    val view = host.createView(applicationContext, id, info)
    frame.removeAllViews()
    frame.addView(view, FrameLayout.LayoutParams(dp(WIDTH_DP), dp(HEIGHT_DP)))
    hostView = view
    report("Widget $id: ${info.provider.className.substringAfterLast('.')}")
    return true
  }

  /** Sends new size options to the widget, alternating between two heights so each call is a real change. */
  private fun resize() {
    val view = hostView ?: if (show(storedId)) hostView!! else return
    val tall = !prefs.getBoolean(KEY_TALL, false)
    prefs.edit().putBoolean(KEY_TALL, tall).apply()
    val height = if (tall) HEIGHT_DP + 14f else HEIGHT_DP.toFloat()
    view.updateAppWidgetSize(Bundle(), listOf(SizeF(WIDTH_DP.toFloat(), height)))
    Log.i(TAG, "widget ${view.appWidgetId} resized to ${WIDTH_DP}x${height.toInt()} dp")
    report("Widget ${view.appWidgetId}: ${WIDTH_DP}×${height.toInt()} dp")
  }

  /** Removes this host's test widgets but keeps the host registered, so updates keep arriving. */
  private fun removeTestWidgets() {
    host.appWidgetIds.forEach(host::deleteAppWidgetId)
    prefs.edit().clear().apply()
    frame.removeAllViews()
    hostView = null
  }

  private fun clear() {
    removeTestWidgets()
    report("No test widget placed.")
  }

  private fun report(text: String) {
    status.text = text
  }

  private fun dp(value: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

  /** Logs the texts of every frame the hosted widget receives. */
  private class LoggingHost(context: Context) : AppWidgetHost(context, HOST_ID) {
    override fun onCreateView(context: Context, appWidgetId: Int, appWidget: AppWidgetProviderInfo?): AppWidgetHostView =
      object : AppWidgetHostView(context) {
        override fun updateAppWidget(remoteViews: RemoteViews?) {
          super.updateAppWidget(remoteViews)
          Log.i(TAG, "frame for widget $appWidgetId: ${texts(this).joinToString(" | ")}")
        }
      }

    private fun texts(view: View): List<String> =
      when (view) {
        is TextView -> listOfNotNull(view.text?.toString()?.takeIf { it.isNotBlank() })
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
      }
  }

  private companion object {
    const val TAG = "WidgetHost"
    const val HOST_ID = 4711
    const val KEY_ID = "id"
    const val KEY_TALL = "tall"
    const val REQUEST_CONFIGURE = 1
    // One UI's 2×1 cell size.
    const val WIDTH_DP = 187
    const val HEIGHT_DP = 96
  }
}
