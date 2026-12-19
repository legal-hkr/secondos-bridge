package sh.hnet.watch.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import sh.hnet.secondos.protocol.wire.MediaAction
import sh.hnet.secondos.protocol.wire.MediaCommand
import sh.hnet.secondos.protocol.wire.MediaPlayback
import sh.hnet.secondos.protocol.wire.MediaState
import sh.hnet.secondos.protocol.wire.MediaWanted
import sh.hnet.secondos.protocol.wire.Message

/**
 * What the phone plays, on the watch (LOGIKA-4 §4): an ordinary media session of Android – title, artist, cover,
 * state and position, the phone's volume as the session's remote volume. The launcher finds it as it would a player
 * on the watch and draws the controls; what it asks of the session (play, pause, previous, next, the volume) goes to
 * the phone as [MediaCommand]s.
 *
 * The session is there while the phone has something to control. Without the link it stays, paused where it was and
 * with nothing to press: the launcher says the phone isn't connected. Nothing of what is played is logged.
 *
 * @param appIcon The phone app's icon by its hash, asked of the phone when the watch doesn't have it ([PhoneNotifications.appIcon])
 */
class PhoneMedia(private val context: Context, private val store: PhoneStore, private val blobs: PhoneBlobs, private val appIcon: (String?) -> Bitmap?) {
    private val handler = Handler(Looper.getMainLooper())

    // Everything below is guarded by this object: the session's thread, the main thread (the media session's callbacks) and Settings' binder threads
    private var send: ((Message) -> Unit)? = null
    private var session: MediaSession? = null
    private var volume: VolumeProvider? = null
    private var state: MediaState? = null

    /** When [state] arrived (elapsed real time): the position counts on from there. */
    private var stateAt = 0L
    /** The cover last shown, decoded once. */
    private var shownCover: Pair<String, Bitmap>? = null

    /** What the session's metadata was last made of: set again only when it changes (each change reaches every controller, with the picture – review). */
    private var published: List<Any?>? = null

    /** What the session's extras were last made of. */
    private var publishedExtras: Pair<String?, Boolean>? = null

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() = command(MediaAction.PLAY)
        override fun onPause() = command(MediaAction.PAUSE)
        override fun onSkipToPrevious() = command(MediaAction.PREVIOUS)
        override fun onSkipToNext() = command(MediaAction.NEXT)
    }

    private fun command(action: MediaAction, steps: Int = 0) = synchronized(this) {
        val send = send
        // The command's name only: nothing of what is played
        Log.i(TAG, "Command ${action.name}: ${if (send != null) "sent" else "no link"}")
        send?.invoke(MediaCommand(action.code, steps))
        Unit
    }

    /** A session with the media service is up: the switch first. */
    @Synchronized
    fun onSessionUp(send: (Message) -> Unit) {
        this.send = send
        val wanted = store.mediaFromPhone
        send(MediaWanted(wanted))
        if (!wanted) release()
    }

    /** The session ended: what was playing stays, still, until the phone is back or the launcher lets it go. */
    @Synchronized
    fun onSessionDown(send: (Message) -> Unit) {
        if (this.send !== send) return
        this.send = null
        val last = state ?: return
        // Where it was when the link went, and nothing to press. Paused already: since when it was
        val wasPaused = last.playback == MediaPlayback.PAUSED
        state = last.copy(state = MediaPlayback.PAUSED.code, position = position(last), canPlay = false, canPause = false, canPrevious = false, canNext = false, volumeMax = 0)
        if (!wasPaused) stateAt = SystemClock.elapsedRealtime()
        publish()
    }

    /** The switch "Sterowanie muzyką" changed. */
    @Synchronized
    fun onWantedChanged() {
        val wanted = store.mediaFromPhone
        send?.invoke(MediaWanted(wanted))
        if (!wanted) release()
    }

    /** The phone is forgotten. */
    @Synchronized
    fun onForgotten() {
        send = null
        release()
    }

    /** What the phone plays now. */
    @Synchronized
    fun onState(new: MediaState) {
        if (send == null || !store.mediaFromPhone) return
        if (new.playback == MediaPlayback.NONE) {
            release()
            return
        }
        state = new
        // A paused one counts from its pause, not from this message: the launcher shows it only for a while after
        stateAt = (SystemClock.elapsedRealtime() - if (new.playback == MediaPlayback.PAUSED) new.pausedFor.coerceAtLeast(0) else 0).coerceAtLeast(0)
        publish()
    }

    /** A picture asked for is there now ([PhoneBlobs]): the cover, if it is the one waited for. */
    @Synchronized
    fun onBlob(hash: String) {
        if (state?.coverHash == hash) publish()
    }

    /** An app icon the watch asked for is there now. */
    @Synchronized
    fun onIcon(hash: String) {
        if (state?.iconHash == hash) publish()
    }

    private fun position(of: MediaState): Long =
        if (of.playback == MediaPlayback.PLAYING) of.position + ((SystemClock.elapsedRealtime() - stateAt) * of.speed).toLong() else of.position

    /** [state] as the media session. */
    private fun publish() {
        val now = state ?: return
        val session = session ?: MediaSession(context, SESSION_TAG).also {
            it.setCallback(callback, handler)
            session = it
        }
        blobs.retain(OWNER, setOfNotNull(now.coverHash))
        val cover = cover(now.coverHash)
        val icon = appIcon(now.iconHash)
        // The phone app's name: a session has no field for whose it is. And whether the link is there: without it the
        // state is the last one heard, not a pause the phone made. Before the metadata and the state, at whose
        // change the launcher reads them
        val extras = now.appName to (send == null)
        if (extras != publishedExtras) {
            publishedExtras = extras
            session.setExtras(Bundle().apply {
                putString(EXTRA_APP_NAME, extras.first)
                putBoolean(EXTRA_AWAY, extras.second)
            })
        }
        val parts = listOf(now.title, now.artist, now.album, now.duration, now.appName, now.coverHash.takeIf { cover != null }, now.iconHash.takeIf { icon != null })
        if (parts != published) {
            published = parts
            val metadata = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, now.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, now.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, now.album)
                // Android's "unknown" for a stream without a length
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (now.duration > 0) now.duration else -1)
            cover?.let { metadata.putBitmap(MediaMetadata.METADATA_KEY_ART, it) }
            icon?.let { metadata.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, it) }
            session.setMetadata(metadata.build())
        }
        var actions = 0L
        if (now.canPlay) actions = actions or PlaybackState.ACTION_PLAY
        if (now.canPause) actions = actions or PlaybackState.ACTION_PAUSE
        if (now.canPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (now.canNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        val code = when (now.playback) {
            MediaPlayback.PLAYING -> PlaybackState.STATE_PLAYING
            MediaPlayback.BUFFERING -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PAUSED
        }
        session.setPlaybackState(PlaybackState.Builder().setActions(actions).setState(code, now.position, now.speed, stateAt).build())
        val provider = volume
        if (now.volumeMax <= 0) {
            // No volume to change: a remote one that is fixed. Left as the watch's own, the crown would turn the
            // watch's volume under the phone's name (review)
            if (provider == null || provider.volumeControl != VolumeProvider.VOLUME_CONTROL_FIXED) {
                volume = object : VolumeProvider(VOLUME_CONTROL_FIXED, 0, 0) {}.also(session::setPlaybackToRemote)
            }
        } else if (provider == null || provider.maxVolume != now.volumeMax || provider.volumeControl != VolumeProvider.VOLUME_CONTROL_RELATIVE) {
            volume = object : VolumeProvider(VOLUME_CONTROL_RELATIVE, now.volumeMax, now.volume.coerceIn(0, now.volumeMax)) {
                // Steps, not a value: the phone counts from its volume as it is, whatever the watch last heard
                override fun onAdjustVolume(direction: Int) {
                    if (direction != 0) command(MediaAction.VOLUME, direction.coerceIn(-1, 1))
                }
            }.also(session::setPlaybackToRemote)
        } else if (provider.currentVolume != now.volume.coerceIn(0, now.volumeMax)) {
            provider.currentVolume = now.volume.coerceIn(0, now.volumeMax)
        }
        if (!session.isActive) session.isActive = true
    }

    /** The cover kept under [hash], decoded once; one the watch doesn't have is asked for ([PhoneBlobs.file]). */
    private fun cover(hash: String?): Bitmap? {
        val wanted = hash ?: return null
        shownCover?.let { (shown, bitmap) -> if (shown == wanted) return bitmap }
        val file = blobs.file(wanted) ?: return null
        return BitmapFactory.decodeFile(file.path)?.also { shownCover = wanted to it }
    }

    private fun release() {
        state = null
        volume = null
        published = null
        publishedExtras = null
        shownCover = null
        blobs.retain(OWNER, emptySet())
        session?.release()
        session = null
    }

    companion object {
        private const val TAG = "PhoneMedia"
        private const val SESSION_TAG = "phone"
        private const val OWNER = "media"

        /** The phone app's name, in the session's extras, for the launcher (its `Playback`). */
        private const val EXTRA_APP_NAME = "sh.hnet.watch.bridge.media.app"

        /** The link to the phone is gone, in the session's extras, for the launcher. */
        private const val EXTRA_AWAY = "sh.hnet.watch.bridge.media.away"
    }
}
