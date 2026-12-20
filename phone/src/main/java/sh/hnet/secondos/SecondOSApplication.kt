package sh.hnet.secondos

import android.app.Application
import sh.hnet.secondos.backup.BackupManager
import sh.hnet.secondos.health.HealthRelay
import sh.hnet.secondos.link.BlobStore
import sh.hnet.secondos.link.KeyVault
import sh.hnet.secondos.link.LinkNotice
import sh.hnet.secondos.link.Pairing
import sh.hnet.secondos.link.WatchLink
import sh.hnet.secondos.link.WatchStore
import sh.hnet.secondos.media.MediaRelay
import sh.hnet.secondos.notifications.AppChoices
import sh.hnet.secondos.notifications.AppIcons
import sh.hnet.secondos.notifications.NotificationRelay
import sh.hnet.secondos.notifications.PhoneDnd
import sh.hnet.secondos.notifications.QuickReplyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** The app's single instances: the watch's record, the link and the pairing outlive the activity. */
class SecondOSApplication : Application() {
    lateinit var store: WatchStore
        private set
    lateinit var link: WatchLink
        private set
    lateinit var pairing: Pairing
        private set
    lateinit var choices: AppChoices
        private set
    lateinit var replies: QuickReplyStore
        private set
    lateinit var notifications: NotificationRelay
        private set
    lateinit var dnd: PhoneDnd
        private set
    lateinit var media: MediaRelay
        private set
    lateinit var health: HealthRelay
        private set
    lateinit var backup: BackupManager
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        store = WatchStore(this)
        val keys = KeyVault(this)
        choices = AppChoices(this, scope)
        replies = QuickReplyStore(this, scope)
        val icons = AppIcons(this)
        val blobs = BlobStore()
        notifications = NotificationRelay(this, choices, replies, icons, blobs, scope)
        media = MediaRelay(this, icons, blobs, scope)
        dnd = PhoneDnd(this, choices, scope)
        health = HealthRelay(this, store, scope)
        link = WatchLink(this, store, keys, notifications, dnd, media, health)
        LinkNotice(this, link.state, scope)
        backup = BackupManager(this, choices, replies, health, link, scope)
        pairing = Pairing(this, store, keys, link)
    }
}
