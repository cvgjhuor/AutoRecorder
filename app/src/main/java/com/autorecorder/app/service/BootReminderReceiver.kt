package com.autorecorder.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Android 14+ compliant boot recovery receiver. Uses `goAsync()` and falls back to a
 * high-priority notification pointing at [RecordStartBridgeActivity] when background microphone
 * FGS starts are blocked by OS policy.
 */
class BootReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ServiceRecoveryHelper.attemptStartOrNotify(
                    context,
                    "手机已重启，点击此处恢复 24 小时人声监听。"
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}
