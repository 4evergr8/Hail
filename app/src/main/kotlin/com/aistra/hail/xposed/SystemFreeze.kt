package com.aistra.hail.xposed

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.aistra.hail.BuildConfig

@SuppressLint("PrivateApi")
internal object SystemFreeze {
    private const val TAG = "HailLockFreeze"
    private const val CALLER = "com.android.shell"

    private fun service(className: String, stubName: String, name: String): Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder ?: return@runCatching null
        Class.forName(stubName)
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
    }.getOrNull()

    private fun ipm(): Any? = runCatching {
        Class.forName("android.app.AppGlobals").getMethod("getPackageManager").invoke(null)
    }.getOrNull() ?: service("android.content.pm.IPackageManager", "android.content.pm.IPackageManager\$Stub", "package")

    private fun iam(): Any? = runCatching {
        Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
    }.getOrNull() ?: service("android.app.IActivityManager", "android.app.IActivityManager\$Stub", "activity")

    fun isFrozen(context: Context, mode: String, pkg: String): Boolean = when {
        mode.endsWith("hide") -> isHidden(pkg)
        mode.endsWith("suspend") -> hasFlag(context, pkg, ApplicationInfo.FLAG_SUSPENDED)
        mode.endsWith("stop") -> hasFlag(context, pkg, ApplicationInfo.FLAG_STOPPED)
        else -> isDisabled(context, pkg)
    }

    fun freeze(context: Context, mode: String, pkg: String) {
        when {
            mode.endsWith("stop") -> forceStop(pkg)
            mode.endsWith("hide") -> {
                forceStop(pkg)
                setHidden(pkg)
            }

            mode.endsWith("suspend") -> {
                forceStop(pkg)
                suspend(pkg)
            }

            else -> setDisabled(pkg)
        }
    }

    private fun isDisabled(context: Context, pkg: String): Boolean = runCatching {
        val state = context.packageManager.getApplicationEnabledSetting(pkg)
        state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
    }.getOrDefault(false)

    private fun hasFlag(context: Context, pkg: String, flag: Int): Boolean = runCatching {
        context.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES).flags and flag != 0
    }.getOrDefault(false)

    private fun isHidden(pkg: String): Boolean = runCatching {
        val pm = ipm() ?: return false
        pm.javaClass.methods.firstOrNull {
            it.name == "getApplicationHiddenSettingAsUser" && it.parameterTypes.size == 2
        }?.invoke(pm, pkg, 0) as? Boolean ?: false
    }.getOrDefault(false)

    private fun setDisabled(pkg: String) {
        val pm = ipm() ?: return
        val method = pm.javaClass.methods.firstOrNull {
            it.name == "setApplicationEnabledSetting" && it.parameterTypes.size in 5..6 &&
                    it.parameterTypes[0] == String::class.java
        } ?: return
        val types = method.parameterTypes
        val args = arrayOfNulls<Any>(types.size)
        for (i in types.indices) {
            args[i] = when {
                i == 0 -> pkg
                i == 1 -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                types[i] == String::class.java -> CALLER
                types[i] == Int::class.javaPrimitiveType -> 0
                types[i] == Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        }
        runCatching {
            method.isAccessible = true
            method.invoke(pm, *args)
        }.onFailure { Log.w(TAG, "disable $pkg failed", it) }
    }

    private fun setHidden(pkg: String) {
        val pm = ipm() ?: return
        runCatching {
            pm.javaClass.methods.first {
                it.name == "setApplicationHiddenSettingAsUser" && it.parameterTypes.size == 3
            }.apply { isAccessible = true }.invoke(pm, pkg, true, 0)
        }.onFailure { Log.w(TAG, "hide $pkg failed", it) }
    }

    private fun suspend(pkg: String) {
        val pm = ipm() ?: return
        val candidates = pm.javaClass.methods.filter {
            it.name.startsWith("setPackagesSuspended") && it.parameterTypes.size >= 3 &&
                    it.parameterTypes[0] == Array<String>::class.java &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        val method = candidates.firstOrNull { it.name == "setPackagesSuspendedAsUser" && it.parameterTypes.size >= 5 }
            ?: candidates.firstOrNull { it.name == "setPackagesSuspendedAsUser" }
            ?: candidates.maxByOrNull { it.parameterTypes.size }
            ?: return
        val types = method.parameterTypes
        val args = arrayOfNulls<Any>(types.size)
        val dialog = suspendDialog()
        for (i in types.indices) {
            val type = types[i]
            args[i] = when {
                type == Array<String>::class.java -> arrayOf(pkg)
                type == Boolean::class.javaPrimitiveType -> true
                type == Int::class.javaPrimitiveType -> 0
                type == String::class.java -> CALLER
                type.name.contains("SuspendDialogInfo") -> dialog
                else -> null
            }
        }
        runCatching {
            method.isAccessible = true
            val result = method.invoke(pm, *args)
            if (result is Array<*> && result.isNotEmpty()) {
                Log.w(TAG, "suspend $pkg rejected: ${result.contentToString()}")
            }
        }.onFailure { Log.w(TAG, "suspend $pkg failed", it) }
    }

    private fun suspendDialog(): Any? = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val builderClass = Class.forName("android.content.pm.SuspendDialogInfo\$Builder")
        val builder = builderClass.getConstructor().newInstance()
        builderClass.getMethod("setNeutralButtonAction", Int::class.javaPrimitiveType).invoke(builder, 1)
        builderClass.getMethod("build").invoke(builder)
    }.getOrNull()

    fun forceStop(pkg: String) {
        val am = iam() ?: return
        runCatching {
            val method = am.javaClass.methods.firstOrNull {
                it.name == "forceStopPackage" && it.parameterTypes.size == 2 &&
                        it.parameterTypes[0] == String::class.java &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            if (method != null) {
                method.isAccessible = true
                method.invoke(am, pkg, 0)
            } else {
                am.javaClass.methods.firstOrNull {
                    it.name == "forceStopPackage" && it.parameterTypes.size == 1 &&
                            it.parameterTypes[0] == String::class.java
                }?.apply { isAccessible = true }?.invoke(am, pkg)
            }
        }.onFailure { Log.w(TAG, "forceStop $pkg failed", it) }
    }
}
