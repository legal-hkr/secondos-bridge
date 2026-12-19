package sh.hnet.secondos.link

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The watch's pictures ready to draw – its faces (faces SPEC §2) –, by their hash: decoded once from what
 * [WatchBlobs] holds and kept in memory only, the ones used last. Never written anywhere.
 */
class WatchPictures(private val blobs: WatchBlobs) {
    // By what they take in memory, whatever the watch sent (review)
    private val decoded = object : LruCache<String, ImageBitmap>(KEPT_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.asAndroidBitmap().allocationByteCount
    }

    /** The picture if it was decoded already: there at once, without a frame of the placeholder. */
    fun cached(hash: String): ImageBitmap? = decoded.get(hash)

    /** The picture named [hash], or null while the watch hasn't sent it (or what came is no picture). */
    suspend fun decode(hash: String): ImageBitmap? {
        decoded.get(hash)?.let { return it }
        val data = blobs.get(hash) ?: return null
        return withContext(Dispatchers.Default) {
            // A picture as large as a watch's screen, or none: the bytes are whatever came
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val image = if (bounds.outWidth in 1..MAX_PX && bounds.outHeight in 1..MAX_PX) BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap() else null
            // Kept here, where the work was done: whoever asked may have gone meanwhile
            image?.also { decoded.put(hash, it) }
        }
    }

    /** The watch is forgotten: nothing of it stays. */
    fun clear() = decoded.evictAll()

    private companion object {
        /** Every face a watch may have, at a watch's size (under 1 MiB each). */
        const val KEPT_BYTES = 48 * 1024 * 1024

        /** A watch's screen is some 400 to 500 px across. */
        const val MAX_PX = 512
    }
}
