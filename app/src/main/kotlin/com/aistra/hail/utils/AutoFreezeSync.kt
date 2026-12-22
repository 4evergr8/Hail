package com.aistra.hail.utils

import android.content.Intent
import com.aistra.hail.HailApp.Companion.app
import com.aistra.hail.app.HailData
import org.json.JSONArray
import org.json.JSONObject

object AutoFreezeProto {
    const val ACTION_SYNC = "com.aistra.hail.action.SYNC_AUTO_FREEZE"
    const val ACTION_ALARM = "com.aistra.hail.action.AUTO_FREEZE_ALARM"
    const val EXTRA_CONFIG = "config"
    const val CONFIG_PATH = "/data/system/hail_auto_freeze.json"
}

object AutoFreezeSync {
    private var lastSignature: Long = Long.MIN_VALUE

    fun sync() {
        val signature = signature()
        if (signature == lastSignature) return
        lastSignature = signature
        app.sendBroadcast(
            Intent(AutoFreezeProto.ACTION_SYNC)
                .setPackage("android")
                .putExtra(AutoFreezeProto.EXTRA_CONFIG, buildConfig().toString())
        )
    }

    private fun signature(): Long {
        var hash = HailData.autoFreezeAfterLock.hashCode().toLong()
        hash = 31 * hash + HailData.autoFreezeDelay
        hash = 31 * hash + HailData.workingMode.hashCode()
        hash = 31 * hash + HailData.skipWhileCharging.hashCode()
        hash = 31 * hash + HailData.skipForegroundApp.hashCode()
        hash = 31 * hash + HailData.skipNotifyingApp.hashCode()
        HailData.checkedList.forEach {
            hash = 31 * hash + it.packageName.hashCode() + (if (it.whitelisted) 1 else 0)
        }
        return hash
    }

    private fun buildConfig(): JSONObject = JSONObject().apply {
        put("enabled", HailData.autoFreezeAfterLock)
        put("delaySeconds", HailData.autoFreezeDelay * 60)
        put("mode", HailData.workingMode)
        put("skipCharging", HailData.skipWhileCharging)
        put("skipForeground", HailData.skipForegroundApp)
        put("skipNotifying", HailData.skipNotifyingApp)
        put("apps", JSONArray().apply {
            HailData.checkedList.forEach {
                if (it.packageName != app.packageName && !it.whitelisted) put(it.packageName)
            }
        })
    }
}
