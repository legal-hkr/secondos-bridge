package sh.hnet.secondos

import android.app.Application
import sh.hnet.secondos.link.KeyVault
import sh.hnet.secondos.link.Pairing
import sh.hnet.secondos.link.WatchLink
import sh.hnet.secondos.link.WatchStore

/** The app's single instances: the watch's record, the link and the pairing outlive the activity. */
class SecondOSApplication : Application() {
    lateinit var store: WatchStore
        private set
    lateinit var link: WatchLink
        private set
    lateinit var pairing: Pairing
        private set

    override fun onCreate() {
        super.onCreate()
        store = WatchStore(this)
        val keys = KeyVault(this)
        link = WatchLink(this, store, keys)
        pairing = Pairing(this, store, keys, link)
    }
}
