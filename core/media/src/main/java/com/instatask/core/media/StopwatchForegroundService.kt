
package com.instatask.core.media

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.instatask.core.database.FocusSessionEntity
import com.instatask.core.database.InstaTaskDao
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class StopwatchForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.instatask.action.STOPWATCH_START"
        const val ACTION_PAUSE = "com.instatask.action.STOPWATCH_PAUSE"
        const val ACTION_RESUME = "com.instatask.action.STOPWATCH_RESUME"
        const val ACTION_STOP = "com.instatask.action.STOPWATCH_STOP"

        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_TASK_TITLE = "task_title"
        const val EXTRA_ELAPSED_MS = "elapsed_ms"
        const val EXTRA_COMPLETED_TASK_ID = "completed_task_id"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "instatask_focus"
        private const val TAG = "StopwatchService"
    }

    @Inject
    lateinit var stopwatchState: StopwatchState

    @Inject
    lateinit var dao: InstaTaskDao

    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var activeTaskTitle: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        val now = SystemClock.elapsedRealtime()

        // 1. Handle Android restarting the service
        // with a null intent (START_STICKY).
        if (intent?.action == null) {

            val state = stopwatchState.state.value

            if (state.runState == StopwatchRunState.IDLE) {
                stopSelf()
                return START_NOT_STICKY
            }

            activeTaskTitle = state.taskTitle

            promoteToForeground(
                notification(
                    state.taskTitle,
                    paused = state.runState == StopwatchRunState.PAUSED
                )
            )

            return START_STICKY
        }

        when (intent.action) {

            // 2. START
            ACTION_START -> {

                val taskId = intent.getStringExtra(EXTRA_TASK_ID)
                val title =
                    intent.getStringExtra(EXTRA_TASK_TITLE).orEmpty()

                activeTaskTitle = title

                stopwatchState.start(taskId, title, now)

                promoteToForeground(
                    notification(title, paused = false)
                )
            }

            // 3. PAUSE
            ACTION_PAUSE -> {

                stopwatchState.pause(now)

                val title = stopwatchState.state.value.taskTitle
                    .ifBlank { activeTaskTitle }

                activeTaskTitle = title

                updateNotification(paused = true)
            }

            // 4. RESUME
            ACTION_RESUME -> {

                stopwatchState.resume(now)

                val title = stopwatchState.state.value.taskTitle
                    .ifBlank { activeTaskTitle }

                activeTaskTitle = title

                updateNotification(paused = false)
            }

            // 5. STOP
            ACTION_STOP -> {

                // Stop returns null if already IDLE.
                // Do not save or emit anything in that case.
                val completedState = stopwatchState.stop(now)

                if (completedState == null) {
                    Log.d(TAG, "Stop ignored: stopwatch already idle")
                    return START_NOT_STICKY
                }

                val sessionId = completedState.sessionId
                val taskId = completedState.taskId
                val durationMs = completedState.accumulatedMs

                if (sessionId.isNullOrBlank() || taskId.isNullOrBlank()) {
                    Log.e(TAG, "Completed session missing sessionId or taskId")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }

                // 6. Save without allowing onDestroy()
                // to cancel the database operation.
                scope.launch(NonCancellable) {

                    try {
                        val saved = dao.recordCompletedFocusSession(
                            FocusSessionEntity(
                                sessionId = sessionId,
                                taskId = taskId,
                                durationMs = durationMs,
                                completedAtEpochMs =
                                    System.currentTimeMillis()
                            )
                        )

                        // 7. Emit only after successful first-time save.
                        if (saved) {
                            stopwatchState.emitCompletedSession(
                                sessionId = sessionId,
                                taskId = taskId,
                                durationMs = durationMs
                            )
                        } else {
                            Log.d(
                                TAG,
                                "Session already saved: $sessionId"
                            )
                        }

                    } catch (e: Exception) {
                        Log.e(
                            TAG,
                            "Failed to save completed focus session",
                            e
                        )
                    }
                }

                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_STICKY
    }

    // 8. Safely promote service to foreground.
    private fun promoteToForeground(notification: Notification) {
        try {
            startForeground(NOTIFICATION_ID, notification)
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.e(TAG, "Foreground service start not allowed", e)
            stopSelf()
        } catch (e: SecurityException) {
            Log.e(TAG, "Foreground service permission failure", e)
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // 9. Update notification only when permission allows it.
    private fun updateNotification(paused: Boolean) {

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val title = stopwatchState.state.value.taskTitle
            .ifBlank { activeTaskTitle }

        try {
            getSystemService(NotificationManager::class.java)
                .notify(
                    NOTIFICATION_ID,
                    notification(title, paused)
                )
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification permission unavailable", e)
        }
    }

    private fun notification(
        title: String,
        paused: Boolean
    ): Notification {

        val manager =
            getSystemService(NotificationManager::class.java)

        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Focus Stopwatch",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        val toggleAction =
            if (paused) ACTION_RESUME else ACTION_PAUSE

        val toggleLabel =
            if (paused) "Resume" else "Pause"

        val toggleIcon =
            if (paused) android.R.drawable.ic_media_play
            else android.R.drawable.ic_media_pause

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Focusing: $title")
            .setContentText(
                if (paused) "Focus stopwatch is paused"
                else "InstaTask stopwatch is running"
            )
            .setOngoing(true)
            .addAction(
                toggleIcon,
                toggleLabel,
                servicePendingIntent(
                    toggleAction,
                    if (paused) 1003 else 1002
                )
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                servicePendingIntent(ACTION_STOP, 1004)
            )
            .build()
    }

    private fun servicePendingIntent(
        action: String,
        requestCode: Int
    ): PendingIntent {

        val intent = Intent(
            this,
            StopwatchForegroundService::class.java
        ).setAction(action)

        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }
}
