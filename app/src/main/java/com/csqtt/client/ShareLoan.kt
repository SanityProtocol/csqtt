package com.csqtt.client

import android.app.Instrumentation
import android.os.Bundle

/**
 * Android lends the rights of the phone's debugging to a process that is instrumented, and to no other (IShareHelper.lend). Started
 * in csqtt's running process, without a restart of it, it does nothing else. Declared by a package of its own (share-loan/), and not by
 * csqtt: before Android 13's updates of spring 2023 any app on the phone may start such an entry, which ends the app it is for.
 */
class ShareLoan : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        // an older Android 13 lets any app end csqtt and begin it anew with this: nothing is lent then
        if (running) loan = this
    }

    companion object {
        /** csqtt's process was there before. */
        @Volatile
        var running = false

        @Volatile
        private var loan: ShareLoan? = null

        /** Android takes the rights back, and asks csqtt itself about its VPN again. */
        fun giveBack() {
            loan?.let { runCatching { it.finish(0, null) } }
            loan = null
        }
    }
}
