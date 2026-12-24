package sh.hnet.secondos.ui

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/** The pages of the watch's settings, in the order of the watch's own Settings (LOGIKA-5); last the backup of them, which is the phone's. */
@Serializable
enum class WatchPage { PHONE, DISPLAY, VIBRATION, BATTERY, HOME, SYSTEM, ABOUT, BACKUP }

/** The pages of the one back stack (SPEC §3). */
@Serializable
sealed interface Screen : NavKey {
    @Serializable data object Welcome : Screen
    @Serializable data object Scan : Screen
    @Serializable data object Code : Screen
    @Serializable data object Connect : Screen
    @Serializable data object Watch : Screen
    @Serializable data object Settings : Screen
    @Serializable data object Notifications : Screen
    @Serializable data object NotificationApps : Screen
    @Serializable data object Replies : Screen

    /** The watch's health data on their way to Health Connect (SPEC §4.15), and what the app does with them. */
    @Serializable data object Health : Screen
    @Serializable data object HealthPrivacy : Screen

    /** The watch's faces (faces SPEC §5). */
    @Serializable data object Faces : Screen

    /** Editing the face on the watch (faces SPEC §6), by the watch's id for it. */
    @Serializable data class FaceEdit(val id: String) : Screen
    @Serializable data object WatchSettings : Screen
    @Serializable data class WatchSettingsPage(val page: WatchPage) : Screen

    /** Choosing one of an option's many choices (a button's app), by the option's key. */
    @Serializable data class WatchChoice(val key: String) : Screen

    /** The tiles beside the watch face: which, and in what order (tiles SPEC §6.2). */
    @Serializable data object WatchTiles : Screen
    @Serializable data object Language : Screen
    @Serializable data object Backup : Screen
    @Serializable data object Reset : Screen
    @Serializable data object About : Screen
    @Serializable data object Licenses : Screen
    @Serializable data object AppLicense : Screen
    @Serializable data object WhatsNew : Screen
}
