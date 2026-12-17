package sh.hnet.watch.bridge

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.util.Log
import androidx.core.net.toUri

/**
 * The launcher's options through its provider (`sh.hnet.watch.launcher.options`, the signature permission
 * `sh.hnet.watch.permission.OPTIONS`, LOGIKA-2 §8): the launcher keeps them, the bridge reads and changes them.
 */
class LauncherOptionsClient(private val context: Context) {
    private val uri: Uri = "content://$AUTHORITY/".toUri()

    /** Every option the launcher has, by key; empty when the launcher can't be reached. */
    fun get(): Map<String, Boolean> = try {
        val bundle = context.contentResolver.call(uri, "get", null, null) ?: return emptyMap()
        bundle.keySet().associateWith { bundle.getBoolean(it) }
    } catch (e: Exception) {
        Log.w(TAG, "Launcher's options not available: ${e.javaClass.simpleName}")
        emptyMap()
    }

    fun set(key: String, value: Boolean) {
        try {
            context.contentResolver.call(uri, "set", key, Bundle().apply { putBoolean("value", value) })
        } catch (e: Exception) {
            Log.w(TAG, "Launcher's option not set: ${e.javaClass.simpleName}")
        }
    }

    /** Calls [onChange] when an option changes; unregister the returned observer. */
    fun observe(handler: Handler, onChange: () -> Unit): ContentObserver {
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        context.contentResolver.registerContentObserver(uri, true, observer)
        return observer
    }

    private companion object {
        const val TAG = "LauncherOptions"
        const val AUTHORITY = "sh.hnet.watch.launcher.options"
    }
}
