package sh.hnet.watch.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException

/**
 * The phone's pictures for a notification that names one by its address (LOGIKA-4 §10): a conversation's message
 * carries its picture as a content URI (`MessagingStyle.Message.setData`), and Android lets the notification
 * listeners read what a notification names. Not exported: only what a posted notification names can be read, and
 * only by who Android shows the notification to. Read only.
 */
class BlobProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String = TYPE

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read only")
        val file = (context?.applicationContext as? BridgeApplication)?.bridge?.blobs?.kept(uri.lastPathSegment) ?: throw FileNotFoundException()
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        const val TYPE = "image/webp"
        private const val AUTHORITY = "sh.hnet.watch.bridge.blobs"

        fun uri(hash: String): Uri = Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(hash).build()
    }
}
