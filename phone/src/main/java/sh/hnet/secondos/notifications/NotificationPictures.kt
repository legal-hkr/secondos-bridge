package sh.hnet.secondos.notifications

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Icon
import android.net.Uri
import android.util.Log
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.scale
import androidx.core.os.BundleCompat
import sh.hnet.secondos.link.BlobStore
import sh.hnet.secondos.protocol.wire.BlobLimits
import sh.hnet.secondos.protocol.wire.NotificationLimits
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * The pictures of a notification as the watch gets them (LOGIKA-4 §10, D75–D77): made small here, WebP, kept in
 * [blobs] for when the watch asks, named by their hash. A picture this code can't read is no picture: the
 * notification goes without it. Nothing of them is logged or kept on disk.
 */
internal class NotificationPictures(private val context: Context, private val blobs: BlobStore) {
    /** The notification's own picture (`BigPictureStyle`). */
    fun picture(n: Notification): String? = attempt {
        val bitmap = BundleCompat.getParcelable(n.extras, Notification.EXTRA_PICTURE, Bitmap::class.java)
            ?: BundleCompat.getParcelable(n.extras, Notification.EXTRA_PICTURE_ICON, Icon::class.java)?.let(::bitmap)
        bitmap?.let { keep(fit(software(it))) }
    }

    /**
     * Whose notification it is, a square: its large icon – in a conversation the other person's or the group's picture –,
     * else [sender], the picture of who wrote to the user in a conversation of two (apps that give each sender a
     * picture and the notification none).
     */
    fun avatar(n: Notification, sender: Icon?): String? = attempt {
        (n.getLargeIcon() ?: sender)?.let(::bitmap)?.let { keep(square(software(it))) }
    }

    /** The picture a message carries ([uri] of an image type [mime]): Android lets a notification listener read it. */
    fun messagePicture(uri: Uri?, mime: String?): String? = attempt {
        if (uri == null || mime?.startsWith("image/") != true) return@attempt null
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            // Read small: a photo is many times the watch's screen
            val longer = maxOf(info.size.width, info.size.height)
            if (longer > NotificationLimits.PICTURE_PX) decoder.setTargetSampleSize(longer / NotificationLimits.PICTURE_PX)
        }
        keep(fit(bitmap))
    }

    private fun bitmap(icon: Icon): Bitmap? {
        val drawable = icon.loadDrawable(context) ?: return null
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: NotificationLimits.PICTURE_PX
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: NotificationLimits.PICTURE_PX
        // Drawn no larger than the watch shows it
        val shrink = maxOf(1f, maxOf(width, height) / NotificationLimits.PICTURE_PX.toFloat())
        return drawable.toBitmap((width / shrink).toInt().coerceAtLeast(1), (height / shrink).toInt().coerceAtLeast(1))
    }

    /** A bitmap in graphics memory can't be cut or scaled here. */
    private fun software(bitmap: Bitmap): Bitmap = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap

    private fun fit(bitmap: Bitmap): Bitmap {
        val longer = maxOf(bitmap.width, bitmap.height)
        if (longer <= NotificationLimits.PICTURE_PX) return bitmap
        val by = NotificationLimits.PICTURE_PX.toFloat() / longer
        return bitmap.scale((bitmap.width * by).toInt().coerceAtLeast(1), (bitmap.height * by).toInt().coerceAtLeast(1))
    }

    private fun square(bitmap: Bitmap): Bitmap {
        val side = minOf(bitmap.width, bitmap.height)
        val cut = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        return if (side > NotificationLimits.AVATAR_PX) cut.scale(NotificationLimits.AVATAR_PX, NotificationLimits.AVATAR_PX) else cut
    }

    private fun keep(bitmap: Bitmap): String? {
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, QUALITY, it) }.toByteArray()
        return if (bytes.isEmpty() || bytes.size > BlobLimits.MAX) null else blobs.put(bytes)
    }

    private inline fun attempt(make: () -> String?): String? = try {
        make()
    } catch (e: IOException) {
        // Gone, or not an image after all
        null
    } catch (e: RuntimeException) {
        // No access to it, a recycled or enormous bitmap. The class only: a message could name the picture
        Log.w(TAG, "Picture not read: ${e.javaClass.simpleName}")
        null
    }

    private companion object {
        const val TAG = "NotificationPictures"
        const val QUALITY = 80
    }
}
