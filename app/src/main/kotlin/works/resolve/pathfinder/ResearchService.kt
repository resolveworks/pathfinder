package works.resolve.pathfinder

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import works.resolve.pathfinder.codingagent.core.ModelRuntime
import works.resolve.pathfinder.data.conversations.ConversationRepository
import works.resolve.pathfinder.data.conversations.ConversationRun

/** Foreground protection only. The repository owns the runs, including their terminal writes. */
class ResearchService : Service() {
    private val app get() = application as PathfinderApplication
    private val conversations get() = app.conversations
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var observer: Job? = null
    private var latestStart = 0
    private var children = emptySet<String>()

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                getString(R.string.research_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        // Android drops notifications posted before permission is granted. Refresh the
        // current runs when returning from the permission dialog or notification settings.
        if (!notifications.areNotificationsEnabled()) {
            scope.launch {
                app.appForegroundGate.foreground.first { resumed ->
                    resumed && notifications.areNotificationsEnabled()
                }
                val active = conversations.runs.value.filterValues { it.running }
                if (active.isNotEmpty()) onRunsChanged(active)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        val token = intent?.identifier
        if (token != null) {
            conversations.stopRun(token)
            if (observer?.isActive != true) stopSelfResult(startId)
            return START_NOT_STICKY
        }

        // Even a prompt that failed before Android delivered the start must meet the
        // foreground deadline. Never reconstruct or resubmit work from the intent.
        val active = conversations.runs.value.filterValues { it.running }
        val notification = foregroundNotification(active)
        try {
            ServiceCompat.startForeground(
                this,
                FOREGROUND_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } catch (_: ForegroundServiceStartNotAllowedException) {
            interrupt()
            return START_NOT_STICKY
        }
        logger.info("Research foreground service started")
        observer?.cancel()
        updateChildren(active)
        observer = scope.launch {
            conversations.awaitResearchCompletion(
                app.agentFactory.modelRuntime,
                active,
                ::onRunsChanged
            )
            finish()
        }
        return START_NOT_STICKY
    }

    private fun onRunsChanged(active: Map<String, ConversationRun>) {
        if (notifications.areNotificationsEnabled()) {
            notifications.notify(FOREGROUND_ID, foregroundNotification(active))
        }
        updateChildren(active)
    }

    private fun foregroundNotification(active: Map<String, ConversationRun>): Notification {
        val single = active.values.singleOrNull()
        if (single != null) return conversationNotification(single).build()
        val builder = notification(null)
        if (active.isNotEmpty()) {
            builder.setGroup(CHANNEL).setGroupSummary(true)
                .setContentText(getString(R.string.research_count, active.size))
        }
        return builder.build()
    }

    private fun updateChildren(active: Map<String, ConversationRun>) {
        val grouped = if (active.size > 1) active else emptyMap()
        for (id in children - grouped.keys) notifications.cancel(id, CHILD_ID)
        children = grouped.keys
        if (!notifications.areNotificationsEnabled()) return
        for ((id, run) in grouped) {
            notifications.notify(
                id,
                CHILD_ID,
                conversationNotification(run).setGroup(CHANNEL).build()
            )
        }
    }

    private fun notification(token: String?): NotificationCompat.Builder {
        val open = Intent(this, MainActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            .setIdentifier(token)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.research_running))
            .setContentIntent(
                PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)
            )
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
    }

    private fun conversationNotification(run: ConversationRun): NotificationCompat.Builder {
        val stop = Intent(this, ResearchService::class.java).setIdentifier(run.token)
        return notification(run.token)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentText(run.prompt.take(100))
            .addAction(
                0,
                getString(R.string.action_stop),
                PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE)
            )
    }

    override fun onTimeout(startId: Int, fgsType: Int) = interrupt()

    private fun interrupt() {
        logger.error("Research foreground service unavailable or timed out")
        observer?.cancel()
        finish()
        conversations.interruptResearch()
    }

    private fun finish() {
        updateChildren(emptyMap())
        stopSelfResult(latestStart)
    }

    override fun onDestroy() {
        scope.cancel()
        updateChildren(emptyMap())
        logger.info("Research foreground service stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private val logger = LoggerFactory.getLogger(ResearchService::class.java)
        private const val CHANNEL = "research"
        private const val FOREGROUND_ID = 2
        private const val CHILD_ID = 3

        fun start(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, ResearchService::class.java)) != null
        } catch (_: ForegroundServiceStartNotAllowedException) {
            false
        }
    }
}

/** A cancelled prompt can leave a rotated refresh token waiting to be saved. */
internal suspend fun ConversationRepository.awaitResearchCompletion(
    modelRuntime: ModelRuntime,
    initial: Map<String, ConversationRun>,
    onChange: (Map<String, ConversationRun>) -> Unit
) {
    runs.map { entries -> entries.filterValues { it.running } }
        .distinctUntilChanged()
        .dropWhile { it.isNotEmpty() && it == initial }
        .first { active ->
            if (active.isNotEmpty()) {
                onChange(active)
                false
            } else {
                modelRuntime.settleCredentialWrites()
                runs.value.values.none { it.running }
            }
        }
}
