package com.sven.cardesk.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import com.sven.cardesk.StartActivity
import java.io.File

class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(TAG, "Install result status=$status message=$message")

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                File(context.cacheDir, UpdateConfig.APK_NAME).delete()
                val launch = Intent(context, StartActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                runCatching { context.startActivity(launch) }
            }

            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirmation?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (confirmation != null) {
                    runCatching { context.startActivity(confirmation) }
                        .onFailure { Log.w(TAG, "Unable to launch install confirmation", it) }
                }
            }

            else -> {
                File(context.cacheDir, UpdateConfig.APK_NAME).delete()
            }
        }
    }

    private companion object {
        const val TAG = "AppUpdate"
    }
}
