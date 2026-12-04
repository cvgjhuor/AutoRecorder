package com.autorecorder.app.service

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.autorecorder.app.ui.MainActivity

/**
 * Invisible transparent Activity bridging Quick Settings Tile clicks and recovery notification
 * taps so `FOREGROUND_SERVICE_MICROPHONE` starts from a valid Android 14+ foreground context.
 */
class RecordStartBridgeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (hasMic) {
            val startIntent = Intent(this, AlwaysOnRecordService::class.java).apply {
                action = AlwaysOnRecordService.ACTION_START
            }
            ContextCompat.startForegroundService(this, startIntent)
        } else {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            )
        }
        finish()
    }
}
