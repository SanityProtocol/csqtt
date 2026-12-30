package com.csqtt.client

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * After a restart of the phone the helper of «Раздать VPN» is started again, once the phone is on a Wi-Fi network: Android
 * switches Wireless debugging on nowhere else. The receiver is off in the manifest and on only with the feature, so a
 * phone that does not share starts nothing at its boot.
 */
class ShareBoot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!ShareManager.supported) return
        when (intent.action) {
            // not the job's own network condition: under csqtt's VPN a job sees that VPN alone, and waits until it is off
            Intent.ACTION_BOOT_COMPLETED -> runCatching {
                // the phone's own hotspot is no such network: it has no internet
                val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
                context.getSystemService(ConnectivityManager::class.java)?.registerNetworkCallback(wifi, onWifi(context))
            }.onFailure { ShareManager.notWoken(it.toString()) }
            // Android says it once and forgets the request
            ACTION_WIFI -> context.getSystemService(JobScheduler::class.java)
                ?.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, ShareBootJob::class.java)).build())
        }
    }

    companion object {
        private const val JOB_ID = 261
        private const val ACTION_WIFI = "com.csqtt.client.SHARE_WIFI"

        private fun onWifi(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 0, Intent(context, ShareBoot::class.java).setAction(ACTION_WIFI), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        fun enable(context: Context, enabled: Boolean) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, ShareBoot::class.java),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP,
            )
            if (enabled) return
            // what the last restart left waiting
            runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(onWifi(context)) }
            context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }
}

class ShareBootJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = CoroutineScope(Dispatchers.Default).launch {
            runCatching { ShareManager.wakeAfterBoot() }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }
}
