package com.junwan666.openclawzh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Receives BOOT_COMPLETED and MY_PACKAGE_REPLACED broadcasts to trigger
 * automatic zero-touch deployment without any user interaction.
 *
 * Requires system signature for reliable BOOT_COMPLETED delivery.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "OpenClawBootReceiver"
        private const val BOOT_DELAY_MS = 60_000L // 60s delay for system readiness

        /**
         * SharedPreferences key that tracks whether auto-deploy was launched.
         * BootReceiver sets this; HeadlessSetupService clears it on completion.
         */
        const val PREF_AUTO_DEPLOY_ACTIVE = "auto_deploy_active"
        const val PREF_AUTO_DEPLOY_COMPLETE = "auto_deploy_complete"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.i(TAG, "Received: ${intent.action}, scheduling auto-deploy in ${BOOT_DELAY_MS}ms")
                markAutoDeployActive(context)

                Handler(Looper.getMainLooper()).postDelayed({
                    HeadlessSetupService.start(context)
                }, BOOT_DELAY_MS)
            }
        }
    }

    private fun markAutoDeployActive(context: Context) {
        context.getSharedPreferences("openclaw_auto_deploy", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_AUTO_DEPLOY_ACTIVE, true)
            .putBoolean(PREF_AUTO_DEPLOY_COMPLETE, false)
            .apply()
    }
}
