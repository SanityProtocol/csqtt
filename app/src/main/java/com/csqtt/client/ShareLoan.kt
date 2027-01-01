package com.csqtt.client

import android.app.Instrumentation

/**
 * Android lends the rights of the phone's debugging to a process that is instrumented, and to no other (IShareHelper.lend). Started
 * in csqtt's running process, without a restart of it, it does nothing else.
 */
class ShareLoan : Instrumentation()
