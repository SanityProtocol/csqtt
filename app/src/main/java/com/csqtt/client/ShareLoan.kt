package com.csqtt.client

import android.app.Instrumentation
import android.os.Bundle

/**
 * Android lends the rights of the phone's debugging to a process that is instrumented, and to no other (IShareHelper.lend). Started
 * in csqtt's running process, without a restart of it, it does nothing else.
 *
 * Before Android 13's updates of spring 2023 any app on the phone may start it too, with no rights to lend: Android then ends csqtt and
 * begins it anew with this. The VPN that ended so comes back ([CsqttApplication]).
 */
class ShareLoan : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        if (running) loan = this else begun = true
    }

    companion object {
        /** csqtt's process was there before. */
        @Volatile
        var running = false

        /** csqtt's process was begun with this, by another app. */
        @Volatile
        var begun = false
            private set

        @Volatile
        private var loan: ShareLoan? = null

        /** Android takes the rights back, and asks csqtt itself about its VPN again. */
        fun giveBack() {
            loan?.let { runCatching { it.finish(0, null) } }
            loan = null
        }
    }
}
