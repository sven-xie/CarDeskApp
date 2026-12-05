package com.sven.cardesk.voice.tts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.utils.ToastUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 离线语音包前台下载服务。
 *
 * 语音包约 123MB，下载期间保持前台服务 + 进度通知，用户切到别的应用也不会中断；
 * 通知上提供“取消”按钮。下载、校验、解压全部复用 [TtsPackageRepository]。
 */
class TtsPackageDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                TtsPackageRepository.cancel()
                AppLog.logI("TtsPackageDownloadService 用户取消下载")
                stopForegroundCompat()
                stopSelf(startId)
                return START_NOT_STICKY
            }

            else -> {
                startForegroundCompat()
                // 设备自带系统 TTS 时直接使用系统 TTS，不再下载离线语音包。
                if (SystemTtsSupport.isAvailable(this)) {
                    AppLog.logI("TtsPackageDownloadService 检测到系统 TTS，跳过离线语音包下载")
                    stopForegroundCompat()
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                startWork()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun startWork() {
        if (job?.isActive == true) return
        job = scope.launch {
            TtsPackageRepository.resetCancel()
            val progressJob = launch {
                TtsPackageRepository.state.collect { updateProgressNotification(it) }
            }
            try {
                val manifest = TtsPackageRepository.fetchManifest(force = true)
                if (BuildConfig.VERSION_CODE < manifest.minAppVersionCode) {
                    throw IllegalStateException(
                        getString(R.string.settings_voice_tts_package_min_version)
                    )
                }
                if (TtsPackageRepository.isInstalled(this@TtsPackageDownloadService) &&
                    TtsPackageRepository.installedVersion(this@TtsPackageDownloadService) ==
                    manifest.version
                ) {
                    toast(getString(R.string.settings_voice_tts_package_already_latest))
                    return@launch
                }
                TtsPackageRepository.downloadAndInstall(
                    this@TtsPackageDownloadService,
                    manifest
                )
                toast(getString(R.string.settings_voice_tts_package_ready))
                notifyFinished(
                    getString(R.string.settings_voice_tts_package_notification_done),
                    autoCancel = true
                )
            } catch (error: CancellationException) {
                AppLog.logI("TtsPackageDownloadService 下载已取消")
            } catch (error: Exception) {
                AppLog.logW("TtsPackageDownloadService 下载失败：${error.message}")
                val message = error.message ?: getString(R.string.settings_voice_tts_package_failed)
                toast(getString(R.string.settings_voice_tts_package_failed_toast, message))
                notifyFinished(
                    getString(R.string.settings_voice_tts_package_notification_failed),
                    autoCancel = true
                )
            } finally {
                progressJob.cancel()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    // ---------------------------------------------------------------- 通知

    private fun startForegroundCompat() {
        val notification = buildNotification(
            text = getString(R.string.settings_voice_tts_package_status_preparing),
            indeterminate = true,
            progress = 0
        )
        runCatching { startForeground(NOTIFICATION_ID, notification) }
    }

    private fun updateProgressNotification(state: TtsPackageState) {
        val notification = when (state) {
            is TtsPackageState.Downloading -> buildNotification(
                text = getString(
                    R.string.settings_voice_tts_package_status_downloading,
                    state.percent,
                    TtsPackageRepository.formatSize(state.downloadedBytes),
                    TtsPackageRepository.formatSize(state.totalBytes)
                ),
                indeterminate = false,
                progress = state.percent
            )

            TtsPackageState.Verifying -> buildNotification(
                text = getString(R.string.settings_voice_tts_package_status_verifying),
                indeterminate = true,
                progress = 0
            )

            is TtsPackageState.Unpacking -> buildNotification(
                text = getString(R.string.settings_voice_tts_package_status_unpacking),
                indeterminate = true,
                progress = 0
            )

            else -> return
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String, indeterminate: Boolean, progress: Int): Notification {
        val cancelIntent = PendingIntent.getService(
            this,
            REQUEST_CANCEL,
            Intent(this, TtsPackageDownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_voice_assistant)
            .setContentTitle(getString(R.string.settings_voice_tts_package_notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(100, progress, indeterminate)
            .addAction(0, getString(R.string.settings_voice_tts_package_cancel), cancelIntent)
            .build()
    }

    private fun notifyFinished(text: String, autoCancel: Boolean) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_voice_assistant)
            .setContentTitle(getString(R.string.settings_voice_tts_package_notification_title))
            .setContentText(text)
            .setAutoCancel(autoCancel)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID + 1, notification)
        }
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.settings_voice_tts_package_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
        )
    }

    private fun toast(message: String) {
        runCatching { ToastUtils.show(this, message) }
    }

    companion object {
        private const val CHANNEL_ID = "tts_package_download"
        private const val NOTIFICATION_ID = 2101
        private const val REQUEST_CANCEL = 1
        const val ACTION_START = "com.sven.cardesk.tts.PACKAGE_DOWNLOAD"
        const val ACTION_CANCEL = "com.sven.cardesk.tts.PACKAGE_DOWNLOAD_CANCEL"

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, TtsPackageDownloadService::class.java).setAction(ACTION_START)
                )
            }.onFailure {
                AppLog.logW("TtsPackageDownloadService 启动失败：${it.message}")
            }
        }

        fun cancel(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, TtsPackageDownloadService::class.java).setAction(ACTION_CANCEL)
                )
            }
        }
    }
}
