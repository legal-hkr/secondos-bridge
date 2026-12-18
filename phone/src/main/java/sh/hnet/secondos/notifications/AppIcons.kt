package sh.hnet.secondos.notifications

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import sh.hnet.secondos.protocol.wire.NotificationLimits
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * The phone's apps as the watch names and shows them, for notifications and for what is played: an app's label, and
 * its icon as the watch gets it – its SHA-256 and the PNG, drawn once an app while the process lives. The watch asks
 * for an icon by its hash when it doesn't have it.
 */
class AppIcons(private val context: Context) {
    private val icons = HashMap<String, Pair<String, ByteArray>>()

    fun label(packageName: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))).toString()
    } catch (e: Exception) {
        packageName
    }

    /** The hash of [packageName]'s icon; null for an app without one that can be drawn. */
    @Synchronized
    fun hash(packageName: String): String? = (icons[packageName] ?: try {
        val bitmap = context.packageManager.getApplicationIcon(packageName).toBitmap(NotificationLimits.ICON_PX, NotificationLimits.ICON_PX)
        val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(png).joinToString("") { "%02x".format(it) }
        (hash to png).also { icons[packageName] = it }
    } catch (e: Exception) {
        null
    })?.first

    /** The PNG of the icon with [hash], when it was named to the watch since the process started. */
    @Synchronized
    fun png(hash: String): ByteArray? = icons.values.firstOrNull { it.first == hash }?.second
}
