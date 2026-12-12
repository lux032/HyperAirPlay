package com.hyperairplay.xposed

import android.util.Log
import com.hyperairplay.xposed.avsync.AvSyncHook
import com.hyperairplay.xposed.milink.MiLinkHook
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class HyperAirPlayEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName
        val proc = lpparam.processName
        Log.i(TAG, "Hook entry loaded: pkg=$pkg proc=$proc")
        XposedBridge.log("$TAG: loaded in pkg=$pkg proc=$proc")

        when (pkg) {
            SELF_PACKAGE -> hookSelfModuleStatus(lpparam)
            MILINK_PACKAGE -> MiLinkHook.init(lpparam)
            else -> {
                if (proc == SELF_PACKAGE || proc == MILINK_PACKAGE || !lpparam.isFirstApplication) {
                    return
                }
                AvSyncHook.init(lpparam)
            }
        }
    }

    private fun hookSelfModuleStatus(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                "com.hyperairplay.xposed.ModuleStatus",
                lpparam.classLoader,
                "isModuleActive",
                XC_MethodReplacement.returnConstant(true)
            )
        }.onFailure {
            Log.e(TAG, "Failed to hook ModuleStatus", it)
        }
    }

    companion object {
        private const val TAG = "HyperAirPlay"
        const val SELF_PACKAGE = "com.hyperairplay"
        const val MILINK_PACKAGE = "com.milink.service"
    }
}
