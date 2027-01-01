package com.csqtt.client

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/**
 * Where the helper hands itself to csqtt ([ShareHelper], card p3-share-helper). The manifest lets only the system and the
 * shell in; here the shell alone is taken. It holds no data.
 */
class ShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val caller = Binder.getCallingUid()
        // the debugging's helper, or csqtt's own child
        if (!ShareManager.supported || method != METHOD || caller != Process.SHELL_UID && caller != Process.myUid()) return null
        val helper = extras?.getBinder(HELPER) ?: return null
        ShareManager.helperArrived(context ?: return null, IShareHelper.Stub.asInterface(helper), own = caller == Process.myUid())
        return null
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0

    companion object {
        const val AUTHORITY_SUFFIX = ".share"
        const val METHOD = "helper"
        const val HELPER = "helper"
    }
}
