package com.aistra.hail.xposed

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.aistra.hail.BuildConfig
import com.aistra.hail.utils.AutoFreezeProto
import org.json.JSONObject
import java.util.concurrent.Executors

@SuppressLint("PrivateApi")
internal object LockFreezeHook {
    private const val TAG = "HailLockFreeze"
    private const val MAX_ATTEMPTS = 240
    private const val REQUEST_CODE = 0x4841494C

    private class Config(
        val enabled: Boolean,
        val delaySeconds: Int,
        val mode: String,
        val skipCharging: Boolean,
        val skipForeground: Boolean,
        val skipNotifying: Boolean,
        val apps: List<String>
    )

    private var installed = false
    private var screenRegistered = false
    private var alarmRegistered = false
    private var syncRegistered = false
    private lateinit var context: Context
    private lateinit var handler: Handler
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hail-lock-freeze").apply { isDaemon = true }
    }
    @Volatile private var config: Config? = null
    @Volatile private var locked = false
    @Volatile private var foregroundOnLock: String? = null
    @Volatile private var hailUid = -1

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenOff()
                Intent.ACTION_USER_PRESENT -> onUnlocked()
            }
        }
    }

    private val alarmReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action != AutoFreezeProto.ACTION_ALARM) return
            if (!trustedSender(this)) {
                Log.w(TAG, "ignore untrusted alarm broadcast")
                return
            }
            onAlarmFired()
        }
    }

    private val syncReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action != AutoFreezeProto.ACTION_SYNC) return
            if (hailUid <= 0) hailUid = runCatching {
                context.packageManager.getPackageUid(BuildConfig.APPLICATION_ID, 0)
            }.getOrDefault(-1)
            if (!trustedSender(this)) {
                Log.w(TAG, "ignore untrusted config broadcast")
                return
            }
            val raw = intent.getStringExtra(AutoFreezeProto.EXTRA_CONFIG) ?: return
            val parsed = runCatching { parseConfig(JSONObject(raw)) }.getOrElse {
                Log.w(TAG, "parse config failed", it)
                return
            }
            config = parsed
            if (!parsed.enabled) cancelAlarm()
        }
    }

    fun install() {
        if (installed) return
        val ctx = systemContext() ?: run {
            Log.w(TAG, "system context unavailable")
            return
        }
        context = ctx
        handler = Handler(Looper.getMainLooper())
        hailUid = runCatching {
            ctx.packageManager.getPackageUid(BuildConfig.APPLICATION_ID, 0)
        }.getOrDefault(-1)
        installed = true
        registerWhenReady(0)
    }

    private fun registerWhenReady(attempt: Int) {
        if (amsPublished() && tryRegister()) {
            Log.i(TAG, "lock freeze registered")
            return
        }
        if (attempt >= MAX_ATTEMPTS) {
            Log.w(TAG, "wait for AMS timeout")
            return
        }
        handler.postDelayed({ registerWhenReady(attempt + 1) }, 500)
    }

    private fun tryRegister(): Boolean {
        if (!screenRegistered) screenRegistered = register(
            screenReceiver, Intent.ACTION_SCREEN_OFF, Intent.ACTION_USER_PRESENT
        )
        if (!alarmRegistered) alarmRegistered = register(alarmReceiver, AutoFreezeProto.ACTION_ALARM)
        if (!syncRegistered) syncRegistered = register(syncReceiver, AutoFreezeProto.ACTION_SYNC)
        return screenRegistered && alarmRegistered && syncRegistered
    }

    private fun register(receiver: BroadcastReceiver, vararg actions: String): Boolean = runCatching {
        val filter = IntentFilter().apply { actions.forEach(::addAction) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter, null, handler)
        }
        true
    }.getOrElse {
        Log.w(TAG, "register receiver failed", it)
        false
    }

    private fun onScreenOff() {
        locked = true
        val c = config
        if (c == null || !c.enabled) {
            cancelAlarm()
            return
        }
        foregroundOnLock = topPackage()
        if (c.delaySeconds <= 0) {
            cancelAlarm()
            freezeAll(c)
        } else {
            scheduleAlarm(c.delaySeconds)
        }
    }

    private fun onUnlocked() {
        locked = false
        foregroundOnLock = null
        cancelAlarm()
    }

    private fun onAlarmFired() {
        if (!locked) return
        val c = config ?: return
        if (!c.enabled) return
        freezeAll(c)
    }

    private fun freezeAll(c: Config) {
        executor.execute {
            if (!locked) return@execute
            if (c.skipCharging && isCharging()) return@execute
            val fg = foregroundOnLock ?: topPackage()
            val ctx = context
            for (pkg in c.apps) {
                if (!locked) break
                if (pkg == BuildConfig.APPLICATION_ID) continue
                if (runCatching { SystemFreeze.isFrozen(ctx, c.mode, pkg) }.getOrDefault(false)) continue
                if (c.skipForeground && pkg == fg) continue
                if (c.skipNotifying && hasNotification(pkg)) continue
                runCatching { SystemFreeze.freeze(ctx, c.mode, pkg) }
                    .onFailure { Log.w(TAG, "freeze $pkg failed", it) }
            }
            killSelf()
        }
    }

    private fun killSelf() {
        runCatching { SystemFreeze.forceStop(BuildConfig.APPLICATION_ID) }
            .onFailure { Log.w(TAG, "kill self failed", it) }
    }

    private fun scheduleAlarm(seconds: Int) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = SystemClock.elapsedRealtime() + seconds * 1000L
        runCatching {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, alarmPendingIntent())
        }.onFailure { Log.w(TAG, "schedule alarm failed", it) }
    }

    private fun cancelAlarm() {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(alarmPendingIntent()) }
            .onFailure { Log.w(TAG, "cancel alarm failed", it) }
    }

    private fun alarmPendingIntent(): PendingIntent {
        val intent = Intent(AutoFreezeProto.ACTION_ALARM).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun parseConfig(json: JSONObject): Config {
        val apps = json.optJSONArray("apps")
        val list = ArrayList<String>(apps?.length() ?: 0)
        if (apps != null) for (i in 0 until apps.length()) {
            val pkg = apps.optString(i)
            if (pkg.isNotEmpty()) list.add(pkg)
        }
        return Config(
            enabled = json.optBoolean("enabled"),
            delaySeconds = json.optInt("delaySeconds"),
            mode = json.optString("mode"),
            skipCharging = json.optBoolean("skipCharging"),
            skipForeground = json.optBoolean("skipForeground"),
            skipNotifying = json.optBoolean("skipNotifying"),
            apps = list
        )
    }

    private fun trustedSender(receiver: BroadcastReceiver): Boolean = runCatching {
        val uid = BroadcastReceiver::class.java.getMethod("getSendingUid").invoke(receiver) as? Int
            ?: return true
        uid < 0 || uid == Process.SYSTEM_UID || uid == Process.myUid() || hailUid <= 0 || uid == hailUid
    }.getOrDefault(true)

    private fun isCharging(): Boolean = runCatching {
        (context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)?.isCharging == true
    }.getOrDefault(false)

    private fun hasNotification(pkg: String): Boolean = runCatching {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
        if (nm == null) return false
        val list = runCatching {
            nm.javaClass.getMethod("getAppActiveNotifications", String::class.java, Int::class.javaPrimitiveType)
                .invoke(nm, pkg, 0)
        }.getOrNull() ?: return false
        !isEmpty(list)
    }.getOrDefault(false)

    private fun isEmpty(value: Any?): Boolean = when {
        value == null -> true
        value is List<*> -> value.isEmpty()
        else -> runCatching {
            (value.javaClass.getMethod("getList").invoke(value) as? List<*>)?.isEmpty() ?: true
        }.getOrDefault(true)
    }

    private fun topPackage(): String? = runCatching {
        val am = ams() ?: return null
        val method = am.javaClass.methods.firstOrNull {
            it.name == "getRunningTasks" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: return null
        val task = (method.invoke(am, 1) as? List<*>)?.firstOrNull() ?: return null
        val activity = runCatching { task.javaClass.getMethod("getTopActivity").invoke(task) }.getOrNull()
            ?: runCatching { task.javaClass.getField("topActivity").get(task) }.getOrNull()
            ?: runCatching { task.javaClass.getField("baseActivity").get(task) }.getOrNull()
        (activity as? ComponentName)?.packageName
    }.getOrNull()

    private fun ams(): Any? = runCatching {
        Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
    }.getOrNull()

    private fun amsPublished(): Boolean = ams() != null

    private fun systemContext(): Context? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getMethod("currentActivityThread").invoke(null)
        val method = at.getDeclaredMethod("getSystemContext").apply { isAccessible = true }
        method.invoke(current) as? Context
    }.getOrNull()
}
