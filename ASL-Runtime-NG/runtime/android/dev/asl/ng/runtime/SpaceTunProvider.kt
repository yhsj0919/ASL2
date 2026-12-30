package dev.asl.ng.runtime

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/** 把同一应用内的图形进程接回主进程的空间服务，禁止外部应用申请端点。 */
class SpaceTunProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == Process.myUid())
        require(method == "endpoint" && !arg.isNullOrEmpty() && extras != null)
        val id = LinuxSpace.Id(arg, extras.getInt("number"))
        return Bundle().apply { putString("key", SpaceTun.local(id)) }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
