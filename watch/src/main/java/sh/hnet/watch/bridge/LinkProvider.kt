package sh.hnet.watch.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/** The bridge for Settings ([LinkContract]): `call` only, behind `sh.hnet.watch.permission.BRIDGE`. */
class LinkProvider : ContentProvider() {
    private val bridge get() = (context?.applicationContext as? BridgeApplication)?.bridge

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val bridge = bridge ?: return null
        return when (method) {
            LinkContract.STATE -> bridge.state()
            LinkContract.START_PAIRING -> bridge.startPairing()
            LinkContract.KEEP_PAIRING -> Bundle().also { bridge.keepPairing() }
            LinkContract.STOP_PAIRING -> Bundle().also { bridge.stopPairing() }
            LinkContract.IS_PAIRING -> Bundle().apply { putBoolean(LinkContract.VALUE, arg != null && bridge.claimPairingBond(arg)) }
            LinkContract.QUICK_REPLIES -> Bundle().apply { putStringArray(LinkContract.VALUE, bridge.notifications.quickReplies.toTypedArray()) }
            LinkContract.FORGET -> Bundle().also { bridge.forget() }
            LinkContract.SET_FLAG -> {
                val key = arg ?: return null
                bridge.setFlag(key, extras?.getBoolean(LinkContract.VALUE) ?: return null)
                Bundle()
            }
            else -> null
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
