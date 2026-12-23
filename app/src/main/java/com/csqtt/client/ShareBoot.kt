package com.csqtt.client

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !ShareManager.supported) return
        // under a VPN the network csqtt sees is the VPN: a request that keeps NOT_VPN waits until the VPN is off
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, ShareBootJob::class.java)).setRequiredNetwork(wifi).build()
        context.getSystemService(JobScheduler::class.java)?.schedule(job)
    }

    companion object {
        private const val JOB_ID = 261

        fun enable(context: Context, enabled: Boolean) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, ShareBoot::class.java),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP,
            )
            // one of an earlier restart may still wait for its network, and would start the helper after the feature is off
            if (!enabled) context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }
}

class ShareBootJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = CoroutineScope(Dispatchers.Default).launch {
            // what stands in the way is said when the user shares; at a boot nobody is told
            runCatching { ShareManager.wakeHelper() }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }
}
