package app.supeaerial.tv.lite

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * SuperHome's Home Guard, Lite's own: on TVs that will not let a home app be changed, the system
 * answers the Home key and a power-on with its own launcher. This service watches window changes
 * (and, where accessibility events are not raised at all, the running tasks once a second on the
 * Android 4.x firmwares that need it) and sends Home back to SuperHome while SuperHome is not
 * the TV's Home. It also takes the Home key over on Android 11 and lower, so the launcher never
 * gets a chance to come forward in the first place.
 *
 * It reads no screen content: only which app's window came to the front. Like the full app's
 * guard, it stays quiet once SuperHome is the resolved Home — then the system does the work.
 */
class GuardService : AccessibilityService() {

    companion object {
        private const val TAG = "guard"

        /** Whether the TV's accessibility settings list our guard. */
        fun enabled(context: Context): Boolean = runCatching {
            val me = ComponentName(context, GuardService::class.java).flattenToString()
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').any { it == me }
        }.getOrDefault(false)

        /**
         * Turns the guard on or off. Where SuperHome may write its own accessibility setting
         * (granted at install on the 4.x firmwares, or after an adb grant on newer TVs) it does
         * so itself; turning on elsewhere opens the TV's accessibility settings for the manual
         * switch, as every accessibility service must be granted by the TV's owner. Turning off
         * without the write fails too — the row then keeps saying on, as it still is.
         */
        fun setEnabled(context: Context, on: Boolean) {
            if (on) {
                if (!putEnabled(context, add = true)) {
                    Log.i(TAG, "cannot switch the guard on itself; opening the TV's accessibility settings")
                    settingsIntent(context)?.let {
                        runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            .onFailure { Log.w(TAG, "could not open the accessibility settings", it) }
                    }
                }
                return
            }
            putEnabled(context, add = false)
        }

        /** The guard's accessibility settings page, or null where the TV has none. */
        fun settingsIntent(context: Context): Intent? = runCatching {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            if (intent.resolveActivity(context.packageManager) == null) null else intent
        }.getOrNull()

        private fun putEnabled(context: Context, add: Boolean): Boolean {
            val me = ComponentName(context, GuardService::class.java).flattenToString()
            val resolver = context.contentResolver
            val others = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').filter { it.isNotBlank() && it != me }
            return runCatching {
                Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (if (add) others + me else others).joinToString(":"))
                if (add) Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                true
            }.getOrDefault(false).also { ok ->
                if (!ok) Log.w(TAG, "could not ${if (add) "switch on" else "switch off"} the guard itself")
            }
        }
    }

    /** The TV's own launchers: HOME activities that are not SuperHome. */
    private val stockHomes = HashSet<String>()

    /** The package of the window that most recently came to the front. */
    @Volatile private var lastFront: String? = null

    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var started = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        refreshStockHomes()
        info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 0
            // Key filtering is answered by the system only up to Android 11; above that the flag
            // is kept but never used (onKeyEvent is not called there).
            flags = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        started = true
        // Android 4.x firmwares whose launcher raises no window change at all (Xiaomi's PatchWall
        // up to Android 6): the running tasks still name what is in front there.
        if (Build.VERSION.SDK_INT < 21) handler.post(poll)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        started = false
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        lastFront = pkg
        if (pkg in stockHomes && !isDefaultHome()) bringHome("window $pkg")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.keyCode != KeyEvent.KEYCODE_HOME) return false
        // Key filtering reaches only Android 11 and lower; above that the system is asked for the
        // HOME key and nothing for the mouse, so no hang is possible there either way.
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.R) return false
        val front = lastFront
        if (front == null || front == packageName || isDefaultHome()) return false
        // A stock launcher just came forward (or is still there): answer the Home key ourselves
        // instead of letting the launcher open, and bring Home at once.
        if (front !in stockHomes) return false
        Log.i(TAG, "home key answered while stock launcher $front was in front")
        bringHome("home key")
        return true
    }

    /** Once a second, the running tasks on the firmwares that raise no window change. */
    private val poll = object : Runnable {
        override fun run() {
            if (!started) return
            if (!isDefaultHome()) {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
                val pkg = runCatching { am.getRunningTasks(1).firstOrNull()?.topActivity?.packageName }.getOrNull() ?: return
                if (pkg != lastFront && pkg in stockHomes) bringHome("running tasks $pkg")
            }
            handler.postDelayed(this, 1_000L)
        }
    }

    private fun refreshStockHomes() {
        stockHomes.clear()
        for (r in runCatching { packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0) }.getOrNull().orEmpty()) {
            val info = r.activityInfo ?: continue
            if (r.priority < 0 || info.packageName == packageName || !info.exported) continue
            stockHomes += info.packageName
        }
    }

    /** As the full app's guard: while SuperHome is not the TV's Home. */
    private fun isDefaultHome(): Boolean = runCatching {
        packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            ?.activityInfo?.packageName == packageName
    }.getOrDefault(false)

    @Volatile private var broughtBackAt = 0L

    private fun bringHome(why: String) {
        val now = SystemClock.uptimeMillis()
        if (now - broughtBackAt < 3_000) return
        broughtBackAt = now
        Log.i(TAG, "bringing SuperHome back, $why")
        runCatching {
            startActivity(Intent(this, HomeActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        }
    }
}