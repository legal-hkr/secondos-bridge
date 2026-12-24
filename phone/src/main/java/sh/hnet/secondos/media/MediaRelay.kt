package sh.hnet.secondos.media

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.graphics.scale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.hnet.secondos.link.BlobStore
import sh.hnet.secondos.notifications.AppIcons
import sh.hnet.secondos.notifications.WatchListenerService
import sh.hnet.secondos.protocol.crypto.CryptoFailure
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobChunk
import sh.hnet.secondos.protocol.wire.MediaAction
import sh.hnet.secondos.protocol.wire.MediaCommand
import sh.hnet.secondos.protocol.wire.MediaLimits
import sh.hnet.secondos.protocol.wire.MediaPlayback
import sh.hnet.secondos.protocol.wire.MediaState
import sh.hnet.secondos.protocol.wire.Message
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * What the phone plays, for the watch (LOGIKA-4 §3): the media sessions Android shows a notification listener, one of
 * them chosen – the one playing; of several, the one that started last; of none, the one that played last – and sent
 * whole at every change while a session wants it. The watch's commands go to that session's own controls, as the
 * phone's shade sends them. No choice of apps (D72): whatever plays is controlled.
 *
 * One event at a time, in order ([events]): Android's callbacks (on the main thread), the session's messages and the
 * delayed send all pass through it. Nothing of what is played is logged or kept.
 */
class MediaRelay(private val context: Context, private val icons: AppIcons, private val blobs: BlobStore, private val scope: CoroutineScope) {
    private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val manager = context.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(context, WatchListenerService::class.java)
    private val main = Handler(Looper.getMainLooper())

    /**
     * A session being followed: its controller and the callback on it, what the callback last brought – asking the
     * controller instead costs a call to the system each time, with the whole picture (review) –, when it last started
     * playing and when it last played.
     */
    private class Followed(val controller: MediaController, val callback: MediaController.Callback) {
        var playback: PlaybackState? = null
        var metadata: MediaMetadata? = null

        /** The cover of [metadata], made when the metadata came. */
        var coverHash: String? = null
        var playingSince = 0L
        var lastPlayed = 0L
    }

    // Everything below belongs to the events' coroutine
    private var following = false
    private val sessions = LinkedHashMap<android.media.session.MediaSession.Token, Followed>()
    private var send: (suspend (Message) -> Unit)? = null
    private var sent: MediaState? = null

    /** Where the playback was in what was last sent, and when (elapsed real time). */
    private var sentPosition = 0L
    private var sentAt = 0L

    /** Since when there is nothing to control: said to the watch only once it lasts (a player between two tracks). */
    private var noneSince = 0L
    private var pending: Job? = null

    /** The cover made from the bitmap last seen: an app hands the same picture over with every change. */
    private var lastArt: Pair<Bitmap, String>? = null

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { controllers -> post { follow(controllers.orEmpty()) } }

    init {
        scope.launch {
            for (event in events) {
                try {
                    event()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    // The session is ending; its reader notices
                } catch (_: CryptoFailure) {
                    // Closed meanwhile
                } catch (e: RuntimeException) {
                    // A session this code can't read must not stop the others. The class only: a message could quote what is played
                    Log.w(TAG, "Media event failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun post(event: suspend () -> Unit) {
        events.trySend(event)
    }

    // ---- Android's sessions ----

    /** The notification listener is connected: only then does Android show the app other apps' sessions. */
    fun onListenerConnected() = post {
        if (following) return@post
        try {
            manager.addOnActiveSessionsChangedListener(sessionsChanged, listener, main)
            following = true
            follow(manager.getActiveSessions(listener))
        } catch (e: SecurityException) {
            Log.w(TAG, "Media sessions not followed: no access")
        }
    }

    fun onListenerDisconnected() = post {
        if (!following) return@post
        following = false
        manager.removeOnActiveSessionsChangedListener(sessionsChanged)
        follow(emptyList())
    }

    private suspend fun follow(controllers: List<MediaController>) {
        val tokens = controllers.mapTo(HashSet()) { it.sessionToken }
        sessions.entries.removeAll { (token, followed) ->
            (token !in tokens).also { gone -> if (gone) followed.controller.unregisterCallback(followed.callback) }
        }
        val now = SystemClock.elapsedRealtime()
        for (controller in controllers) {
            // This app plays nothing; Android lists the newest session first
            if (controller.packageName == context.packageName || controller.sessionToken in sessions) continue
            val token = controller.sessionToken
            val callback = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = post { sessions[token]?.let { playbackChanged(it, state) } }
                override fun onMetadataChanged(metadata: MediaMetadata?) = post { sessions[token]?.let { metadataChanged(it, metadata) } }
                override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) = post { update() }
                override fun onSessionDestroyed() = post { follow(sessions.values.map { it.controller }.filter { it.sessionToken != token }) }
            }
            controller.registerCallback(callback, main)
            val followed = Followed(controller, callback)
            sessions[token] = followed
            // As it is now; from here on the callback brings the changes
            followed.metadata = controller.metadata
            followed.coverHash = coverFor(followed.metadata)
            followed.playback = controller.playbackState
            if (playing(followed.playback)) {
                followed.playingSince = now
                followed.lastPlayed = now
            }
        }
        update()
    }

    private fun playbackChanged(followed: Followed, state: PlaybackState?) {
        followed.playback = state
        val now = SystemClock.elapsedRealtime()
        if (playing(state)) {
            if (followed.playingSince == 0L) followed.playingSince = now
            followed.lastPlayed = now
        } else {
            // Paused from playing: that is when it last played
            if (followed.playingSince != 0L) followed.lastPlayed = now
            followed.playingSince = 0
        }
        update()
    }

    private fun metadataChanged(followed: Followed, metadata: MediaMetadata?) {
        followed.metadata = metadata
        followed.coverHash = coverFor(metadata)
        update()
    }

    private fun playing(state: PlaybackState?): Boolean = when (state?.state) {
        PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING,
        PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS, PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM, PlaybackState.STATE_CONNECTING -> true
        else -> false
    }

    /** The session the watch controls: the one playing that started last, else the one that played last. */
    private fun chosen(): Followed? =
        sessions.values.filter { it.playingSince > 0 }.maxByOrNull { it.playingSince } ?: sessions.values.filter { it.lastPlayed > 0 }.maxByOrNull { it.lastPlayed } ?: sessions.values.firstOrNull()

    // ---- The session with the watch ----

    /** The watch's switch, at the start of a session and when it changes. */
    fun onWanted(wanted: Boolean, send: suspend (Message) -> Unit) = post {
        this.send = if (wanted) send else null
        sent = null
        noneSince = 0
        if (!wanted) return@post
        sessions.values.forEach { it.coverHash = coverFor(it.metadata) }
        update()
    }

    fun onSessionEnded(send: suspend (Message) -> Unit) = post {
        if (this.send === send) this.send = null
    }

    fun onBlobRequested(hash: String, send: suspend (Message) -> Unit) = post {
        // Covers, and the pictures of notifications: one store, one way to the watch
        val cover = blobs.get(hash)
        // A piece an event: a command from the watch doesn't wait behind a whole cover (review)
        if (cover == null) send(BlobChunk(hash)) else BlobAssembler.split(hash, cover).forEach { chunk -> post { send(chunk) } }
    }

    /** The watch's command, to the chosen session's own controls. */
    fun onCommand(command: MediaCommand) = post {
        val controller = chosen()?.controller
        // The command's name only: nothing of what is played
        Log.i(TAG, "Command ${command.mediaAction?.name}: ${if (controller != null) "to the session" else "no session"}")
        if (controller == null) return@post
        val controls = controller.transportControls
        when (command.mediaAction) {
            MediaAction.PLAY -> controls.play()
            MediaAction.PAUSE -> controls.pause()
            MediaAction.PREVIOUS -> controls.skipToPrevious()
            MediaAction.NEXT -> controls.skipToNext()
            MediaAction.VOLUME -> {
                // Steps from the volume as it is, whatever the watch last heard, each its own request: Android applies
                // them one after another (a value worked out here could be worked out twice from the same volume –
                // review); no panel on the phone's screen
                val direction = if (command.steps > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                repeat(kotlin.math.abs(command.steps).coerceAtMost(MAX_STEPS)) { controller.adjustVolume(direction, 0) }
                // A phone's own volume changes without telling its sessions: read again in a moment
                later(VOLUME_SETTLE_MS)
            }
            null -> Unit
        }
    }

    // ---- Sending ----

    /** Something changed: the state goes out in a moment, once – apps change title, picture and state in a burst. */
    private fun update() = later(SETTLE_MS)

    private fun later(wait: Long) {
        if (send == null || pending?.isActive == true) return
        pending = scope.launch {
            delay(wait)
            post {
                pending = null
                sendNow()
            }
        }
    }

    private suspend fun sendNow() {
        val send = send ?: return
        val now = SystemClock.elapsedRealtime()
        val followed = chosen()
        val playback = followed?.playback
        val state = followed?.let(::state)
        if (state == null) {
            // Nothing to control. A player passes through "stopped" between two tracks: the watch hears of it only
            // when it lasts, or it would let the session go and bring it back (review)
            if (sent == null || sent?.playback == MediaPlayback.NONE) {
                if (sent == null) {
                    sent = MediaState()
                    send(MediaState())
                }
                return
            }
            if (noneSince == 0L) noneSince = now
            if (now - noneSince < NONE_SETTLE_MS) {
                later(NONE_SETTLE_MS - (now - noneSince))
                return
            }
            sent = MediaState()
            send(MediaState())
            return
        }
        noneSince = 0
        // Where the playback is now, not where it was when the app last said
        val position = if (playback == null || state.playback != MediaPlayback.PLAYING) {
            playback?.position ?: 0
        } else {
            playback.position + ((now - playback.lastPositionUpdateTime) * playback.playbackSpeed).toLong()
        }.coerceAtLeast(0)
        // The same as the watch has, and where the watch counts it to be by now: nothing to say. Apps post their
        // state again and again while they play
        val expected = if (sent?.playback == MediaPlayback.PLAYING) sentPosition + ((now - sentAt) * (sent?.speed ?: 1f)).toLong() else sentPosition
        // A stream without a length has no position worth following: its app says "0" again and again (owner's test:
        // a radio's time counted three seconds and started over, each time with a message to the watch)
        if (state == sent && (state.duration <= 0 || kotlin.math.abs(position - expected) < POSITION_TOLERANCE_MS)) return
        sent = state
        sentPosition = position
        sentAt = now
        val pausedFor = if (state.playback == MediaPlayback.PAUSED) (if (followed.lastPlayed > 0) now - followed.lastPlayed else LONG_AGO_MS) else 0
        send(state.copy(position = position, pausedFor = pausedFor))
    }

    /** [followed]'s session as the watch gets it, without the position; null for one that has nothing to show or control. */
    private fun state(followed: Followed): MediaState? {
        val controller = followed.controller
        val playback = followed.playback ?: return null
        val code = when {
            playback.state == PlaybackState.STATE_PLAYING -> MediaPlayback.PLAYING
            playback.state == PlaybackState.STATE_PAUSED -> MediaPlayback.PAUSED
            playing(playback) -> MediaPlayback.BUFFERING
            else -> return null
        }
        val metadata = followed.metadata
        val actions = playback.actions
        val info = controller.playbackInfo
        // A fixed volume (a remote player that doesn't take it) is no volume to the watch
        val volumeMax = if (info.volumeControl == android.media.VolumeProvider.VOLUME_CONTROL_FIXED) 0 else info.maxVolume
        return MediaState(
            state = code.code,
            packageName = controller.packageName,
            appName = icons.label(controller.packageName).take(MediaLimits.TEXT),
            iconHash = icons.hash(controller.packageName),
            title = (metadata?.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: metadata?.getText(MediaMetadata.METADATA_KEY_TITLE))?.toString()?.take(MediaLimits.TEXT),
            artist = (metadata?.getText(MediaMetadata.METADATA_KEY_ARTIST) ?: metadata?.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST))?.toString()?.take(MediaLimits.TEXT),
            album = metadata?.getText(MediaMetadata.METADATA_KEY_ALBUM)?.toString()?.take(MediaLimits.TEXT),
            duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0) ?: 0,
            coverHash = followed.coverHash,
            speed = playback.playbackSpeed.takeIf { it > 0f } ?: 1f,
            canPlay = actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) != 0L,
            canPause = actions and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE) != 0L,
            canPrevious = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
            canNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
            volume = if (volumeMax > 0) info.currentVolume.coerceIn(0, volumeMax) else 0,
            volumeMax = volumeMax,
        )
    }

    /** Made only for a watch that takes it (review: every track of every player had one made, with the watch switched off too). */
    private fun coverFor(metadata: MediaMetadata?): String? = if (send == null) null else cover(metadata)

    private fun cover(metadata: MediaMetadata?): String? =
        (metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART))?.let(::cover)

    /** The cover as the watch gets it – a square of its screen's size, cut from the middle, WebP – kept for when the watch asks; its hash. */
    private fun cover(art: Bitmap): String? {
        lastArt?.let { (bitmap, hash) -> if (bitmap.sameAs(art) && hash in blobs) return hash }
        return try {
            val side = minOf(art.width, art.height)
            if (side <= 0) return null
            val square = Bitmap.createBitmap(art, (art.width - side) / 2, (art.height - side) / 2, side, side)
            val scaled = if (side > MediaLimits.COVER_PX) square.scale(MediaLimits.COVER_PX, MediaLimits.COVER_PX) else square
            val bytes = ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, COVER_QUALITY, it) }.toByteArray()
            val hash = blobs.put(bytes)
            lastArt = art to hash
            hash
        } catch (e: RuntimeException) {
            // A recycled or enormous bitmap: no cover
            null
        }
    }

    private companion object {
        const val TAG = "MediaRelay"
        const val SETTLE_MS = 150L
        const val VOLUME_SETTLE_MS = 100L
        const val COVER_QUALITY = 80
        const val MAX_STEPS = 5

        /** How long nothing must play before the watch is told so. */
        const val NONE_SETTLE_MS = 1_500L

        /** How far the playback may be from where the watch counts it to be before the watch is told. */
        const val POSITION_TOLERANCE_MS = 1_500L

        /** "Paused for" of a session never seen playing. */
        const val LONG_AGO_MS = 24 * 60 * 60_000L
    }
}
