package sh.hnet.secondos.notifications

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The apps the page lists (SPEC §4.9, "Which apps"): every installed app that asks for the notification permission
 * or has posted a notification lately, without this app. The app sees what its manifest's `queries` let it see –
 * the apps with a launcher icon. An app it can't see that posted a notification, or was switched off, is listed all
 * the same, by its package name and with Android's default app icon: whatever may reach the watch has a switch (review, 18 Dec 2026).
 * Icons are read row by row and kept for the page's life.
 */
class NotifyingApps(context: Context) {
    private val packages: PackageManager = context.packageManager
    private val own: String = context.packageName
    private val icons = LruCache<String, ImageBitmap>(ICON_CACHE)

    /** The list, read off the main thread; [known]: the packages of [Choices.recent] and [Choices.disabled]. */
    suspend fun load(known: Set<String>): List<NotifyingApp> = withContext(Dispatchers.IO) {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val visible = packages.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0)).mapTo(HashSet()) { it.activityInfo.packageName }
        (visible + known).filter { it != own }.mapNotNull { packageName ->
            val info = try {
                packages.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
            } catch (_: PackageManager.NameNotFoundException) {
                // One the app can't see (or removed since): listed by its package name
                return@mapNotNull NotifyingApp(packageName, packageName)
            }
            if (packageName !in known && info.requestedPermissions?.contains(Manifest.permission.POST_NOTIFICATIONS) != true) return@mapNotNull null
            val application = info.applicationInfo ?: return@mapNotNull NotifyingApp(packageName, packageName)
            NotifyingApp(packageName, application.loadLabel(packages).toString())
        }
    }

    /** The icon already read, for a row's first frame. */
    fun cachedIcon(packageName: String): ImageBitmap? = icons[packageName]

    /** The app's own icon at [sizePx], read off the main thread; Android's default app icon for an app this one can't see. */
    suspend fun icon(packageName: String, sizePx: Int): ImageBitmap = icons[packageName] ?: withContext(Dispatchers.IO) {
        val drawable = try {
            packages.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            packages.defaultActivityIcon
        }
        drawable.toBitmap(sizePx, sizePx).asImageBitmap().also { icons.put(packageName, it) }
    }

    private companion object {
        /** More than the page ever shows at once, less than a long list's worth of bitmaps. */
        const val ICON_CACHE = 64
    }
}
