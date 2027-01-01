package com.csqtt.client

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.csqtt.client.ui.design.Tone
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/** What the notifications of «Сервер» share: the way into the app, on the VPS they are about. */
internal object ServerNotices {
    /** The intent's extra that names the VPS record «Сервер» is to open on. */
    const val EXTRA_VPS = "csqtt.server.vps"

    const val RUN_CHANNEL = "csqtt_server_run_v1"
    const val ATTENTION_CHANNEL = "csqtt_server_attention_v1"
    const val RUN_ID = 6
    const val ATTENTION_ID = 7

    /** A run that ended well while the app was in the background (§0 item 26, change 2): one a VPS, by its tag. */
    const val NEWS_ID = 8

    fun open(context: Context, vps: Int): PendingIntent = PendingIntent.getActivity(
        context, 700 + vps,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(EXTRA_VPS, vps),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun allowed(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** A run's line under its work: «Переключение · 62 %»; the VPS is the notice's header (card p3-notices-look). */
    fun progressLine(run: RunProgress): String = listOfNotNull(
        run.steps.lastOrNull { it.state == RowState.Active }?.title,
        run.percent.takeIf { it > 0 }?.let { "$it %" },
    ).joinToString(" · ")
}

/**
 * A run keeps the app alive with this service (P3 B4b-1): started with the run, in the foreground with the run's
 * phase and percent, stopped at its end. The run itself goes on at the server whatever becomes of the phone; the
 * service is for what the phone does at its end — the read-back, the profile — and for following it meanwhile, so
 * the phone is kept awake while it lasts (TunnelLockPolicy holds the CPU for a deploy only beside a running tunnel).
 * A tap opens «Сервер» on that VPS.
 */
class DeployService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val deploy = (application as CsqttApplication).owners.deploy
        val shown = runCatching {
            ServiceCompat.startForeground(
                this, ServerNotices.RUN_ID, progress(deploy),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        }.isSuccess
        // the system would not have it in the foreground (asked from behind another app): the run goes on without it
        if (!shown) {
            stopSelf()
            return START_NOT_STICKY
        }
        alive = true
        if (awake == null) {
            awake = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "csqtt:deploy")?.apply {
                setReferenceCounted(false)
                // a lock never outlives a service that died without letting go by more than this
                acquire(AWAKE_MAX_MS)
            }
        }
        if (watching == null) {
            watching = scope.launch {
                combine(deploy.active, deploy.states) { vps, states -> vps?.let { states[it] as? VpsState.Running } }.distinctUntilChanged().collect { running ->
                    if (deploy.active.value == null) {
                        // the run is over: its result is the tab's, and the attention notice's while nobody looks
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else if (running != null && ServerNotices.allowed(this@DeployService)) {
                        runCatching { getSystemService(NotificationManager::class.java)?.notify(ServerNotices.RUN_ID, progress(deploy)) }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun progress(deploy: DeployOwner): Notification {
        val vps = deploy.active.value
        val run = (vps?.let { deploy.states.value[it] } as? VpsState.Running)?.run
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(ServerNotices.RUN_CHANNEL, getString(R.string.server_run_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.server_run_channel_text)
            },
        )
        return NotificationCompat.Builder(this, ServerNotices.RUN_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_c)
            // at work: blue (P3 B6b-3)
            .setColor(toneColor(this, Tone.Working))
            // card p3-notices-look: the VPS on top, the work in bold, its step and percent under it
            .noticeShape(
                this,
                run?.let { RunTexts.named(it.request.work, it.name) } ?: getString(R.string.server_run_notice),
                run?.let { ServerNotices.progressLine(it) }.orEmpty(),
                deploy.vpsTitle(vps),
            )
            .setProgress(100, run?.percent ?: 0, (run?.percent ?: 0) == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { if (vps != null) setContentIntent(ServerNotices.open(this@DeployService, vps)) }
            .build()
    }

    override fun onDestroy() {
        alive = false
        scope.cancel()
        runCatching { if (awake?.isHeld == true) awake?.release() }
        awake = null
        super.onDestroy()
    }

    companion object {
        private const val AWAKE_MAX_MS = 30 * 60_000L

        /** Whether the service is there: for the test that it ends with its run. */
        @Volatile
        internal var alive = false
            private set

        /** A run began. From behind another app the system may refuse a foreground service: the run goes on without. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, DeployService::class.java)) }
        }
    }
}

/**
 * «Требуется ваше внимание» (the operator, 2026-12-02): a question of «Сервер» — a check's list, a changed host key,
 * a run's result that did not end well — is in the notifications while it stands and its VPS's list is not on the screen
 * ([attentionFor]); it goes when the list is looked at, and does not come back once seen there (§0 item 26, change 3). One notification a VPS, its line the
 * question's own title and text; a tap opens «Сервер» on that VPS.
 */
internal object ServerAttention {
    fun watch(context: Context, owners: AppOwners, scope: CoroutineScope) {
        val app = context.applicationContext
        scope.launch {
            combine(owners.questions.pending, owners.deploy.onScreen) { questions, onScreen -> attentionFor(questions, onScreen) }
                .distinctUntilChanged().collect { post(app, it, owners.deploy::vpsTitle) }
        }
    }

    private fun post(context: Context, questions: List<Question>, vpsTitle: (Int?) -> String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val wanted = questions.associateBy { it.id }
        // what an earlier moment (or an earlier process) left for a question that no longer waits
        runCatching {
            manager.activeNotifications.filter { it.id == ServerNotices.ATTENTION_ID && it.tag !in wanted }
                .forEach { manager.cancel(it.tag, ServerNotices.ATTENTION_ID) }
        }
        if (wanted.isEmpty() || !ServerNotices.allowed(context)) return
        manager.createNotificationChannel(
            NotificationChannel(ServerNotices.ATTENTION_CHANNEL, context.getString(R.string.server_attention_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.server_attention_channel_text)
            },
        )
        for (question in questions) {
            val vps = DeployOwner.vpsOf(question) ?: continue
            // the VPS is the header's (card p3-notices-look, the review's F2): the question's own rows without it
            val (title, text) = question.notice ?: (question.title to question.text)
            val line = listOf(title, text).filter { it.isNotEmpty() }.joinToString(" · ")
            val notification = NotificationCompat.Builder(context, ServerNotices.ATTENTION_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_c)
                // a question orange, a failure red, by the question's own tone (P3 B6b-3)
                .setColor(toneColor(context, if (question.tone == com.csqtt.client.Tone.Danger) Tone.Failed else Tone.NeedsYou))
                // card p3-notices-look: the VPS on top
                .noticeShape(context, context.getString(R.string.server_attention_title), line, vpsTitle(vps).ifBlank { null })
                .setContentIntent(ServerNotices.open(context, vps))
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build()
            runCatching { manager.notify(question.id, ServerNotices.ATTENTION_ID, notification) }
        }
    }
}

/**
 * A run that ended well, said once where the user is (§0 item 26, change 2; the operator, 2026-12-09: «If I am on the
 * screen - I don't need a notification»): «Сервер» on its VPS draws its line itself; another screen of the app gets the
 * app's short message; an app in the background a notice on the run's own channel, titled with the result — never
 * «Требуется ваше внимание» — that goes when the app comes to the front ([clear], MainActivity.onStart).
 */
internal object ServerNews {
    enum class Where { Line, Message, Notice }

    /** Where a good end on VPS [vps] is said: [onScreen] the VPS whose lists are looked at, [inFront] the app in front. */
    fun where(vps: Int, onScreen: Set<Int>, inFront: Boolean): Where = when {
        vps in onScreen -> Where.Line
        inFront -> Where.Message
        else -> Where.Notice
    }

    fun watch(context: Context, owners: AppOwners, scope: CoroutineScope) {
        val app = context.applicationContext
        scope.launch {
            owners.deploy.goodEnd.filterNotNull().collect { said ->
                when (where(said.vps, owners.deploy.onScreen.value, MainActivity.isForeground)) {
                    Where.Line -> {}
                    Where.Message -> owners.messages.show("${said.title}: ${RunTexts.brief(said.end)}")
                    Where.Notice -> post(app, said.vps, said.title, RunTexts.newsTitle(said.end), RunTexts.newsLine(said.end))
                }
            }
        }
    }

    private fun post(context: Context, vps: Int, header: String, title: String, text: String) {
        if (!ServerNotices.allowed(context)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(ServerNotices.RUN_CHANNEL, context.getString(R.string.server_run_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.server_run_channel_text)
            },
        )
        val notification = NotificationCompat.Builder(context, ServerNotices.RUN_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_c)
            // a good end: green (P3 B6b-3)
            .setColor(toneColor(context, Tone.Done))
            // card p3-notices-look: the VPS on top, once
            .noticeShape(context, title, text, header.ifBlank { null })
            .setContentIntent(ServerNotices.open(context, vps))
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(DeployOwner.questionId(vps), ServerNotices.NEWS_ID, notification) }
    }

    /** The app is in front: what was said while it was not has been said. */
    fun clear(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.activeNotifications.filter { it.id == ServerNotices.NEWS_ID }.forEach { manager.cancel(it.tag, ServerNotices.NEWS_ID) } }
    }
}
