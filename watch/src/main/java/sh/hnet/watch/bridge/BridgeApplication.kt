package sh.hnet.watch.bridge

import android.app.Application

/**
 * The bridge's process: persistent (started at boot and restarted by the system, as Android's own Phone and NFC), no
 * UI, its own uid (LOGIKA-1 D39 A).
 */
class BridgeApplication : Application() {
    /** Null until the process has begun: Android lets the providers be asked before. */
    @Volatile var bridge: Bridge? = null
        private set

    override fun onCreate() {
        super.onCreate()
        // Known first, started after: starting tells whoever follows the state to read it (review: they found nothing yet)
        val started = Bridge(this)
        bridge = started
        started.start()
    }
}
