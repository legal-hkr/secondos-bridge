package sh.hnet.watch.bridge

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobChunk
import sh.hnet.secondos.protocol.wire.BlobRequest
import sh.hnet.secondos.protocol.wire.Message
import sh.hnet.secondos.protocol.wire.NotificationLimits
import java.io.File
import java.io.IOException

/**
 * The phone's pictures on the watch, by hash (LOGIKA-4 §2, §10): the covers of what it plays, the pictures and avatars
 * of its notifications. Kept in the cache directory: those in use ([retain]) and the few used last; one the watch
 * doesn't have is asked for, once a session, and whoever wanted it is told when it is there ([onArrived]). Nothing of
 * them is logged.
 */
class PhoneBlobs(context: Context) {
    private val directory = File(context.cacheDir, "blobs")
    private val assembler = BlobAssembler()

    // Everything below is guarded by this object: the session's thread, the main thread and Settings' binder threads
    private var send: ((Message) -> Unit)? = null
    private val asked = HashSet<String>()

    /** Pictures the phone couldn't give in this session: not asked for again and again. */
    private val refused = HashSet<String>()

    /** What each user of the pictures shows now: never thrown out (review: many covers pushed a notification's picture out). */
    private val inUse = HashMap<String, Set<String>>()

    /** Told, off this object's lock, the hash of a picture just kept. */
    var onArrived: ((String) -> Unit)? = null

    init {
        // Where the covers were kept before the notifications' pictures joined them
        File(context.cacheDir, "covers").deleteRecursively()
    }

    /** A session that carries pictures is up. [send] must not block: it is called under the callers' locks. */
    @Synchronized
    fun onSessionUp(send: (Message) -> Unit) {
        this.send = send
        asked.clear()
        refused.clear()
        assembler.clear()
    }

    @Synchronized
    fun onSessionDown(send: (Message) -> Unit) {
        if (this.send === send) this.send = null
    }

    /** The phone is forgotten: its pictures go with it. */
    @Synchronized
    fun onForgotten() {
        send = null
        asked.clear()
        refused.clear()
        assembler.clear()
        inUse.clear()
        directory.listFiles()?.forEach { it.delete() }
    }

    /** [owner] shows [hashes] now, and nothing else of what it named before: the rest goes, but for the few used last. */
    @Synchronized
    fun retain(owner: String, hashes: Set<String>) {
        if (inUse.put(owner, hashes) != hashes) tidy()
    }

    private fun tidy() {
        val used = inUse.values.flatMapTo(HashSet()) { it }
        directory.listFiles()?.filter { it.name !in used }?.sortedByDescending { it.lastModified() }?.drop(SPARE)?.forEach { it.delete() }
    }

    /** The picture kept under [hash]; one the watch doesn't have is asked for, and null for now. */
    @Synchronized
    fun file(hash: String?): File? {
        if (hash == null || !hash.matches(HASH)) return null
        val file = File(directory, hash)
        if (file.exists()) {
            // The ones used last stay
            file.setLastModified(System.currentTimeMillis())
            return file
        }
        if (hash !in refused && asked.add(hash)) send?.invoke(BlobRequest(hash))
        return null
    }

    /** Whether [hash] is kept, without asking for it. */
    fun has(hash: String?): Boolean = hash != null && hash.matches(HASH) && File(directory, hash).exists()

    /** The file a kept picture is read from, by its name alone ([BlobProvider]); null for anything that isn't one. */
    fun kept(name: String?): File? = name?.takeIf { it.matches(HASH) }?.let { File(directory, it) }?.takeIf { it.exists() }

    /** A piece of a picture asked for. */
    fun onChunk(chunk: BlobChunk) {
        if (keep(chunk)) onArrived?.invoke(chunk.hash)
    }

    @Synchronized
    private fun keep(chunk: BlobChunk): Boolean {
        if (send == null || chunk.hash !in asked) return false
        if (chunk.total <= 0) {
            // The phone no longer has it
            asked.remove(chunk.hash)
            refused += chunk.hash
            return false
        }
        val whole = assembler.add(chunk) ?: return false
        // Whole: asked for again when its file is gone (review: a cover that left the cache never came back)
        asked.remove(chunk.hash)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(whole, 0, whole.size, bounds)
        if (bounds.outWidth !in 1..MAX_PX || bounds.outHeight !in 1..MAX_PX) {
            refused += chunk.hash
            return false
        }
        return try {
            directory.mkdirs()
            // Under its name only when whole
            val part = File(directory, chunk.hash + ".part")
            part.writeBytes(whole)
            if (!part.renameTo(File(directory, chunk.hash))) throw IOException("Not renamed")
            tidy()
            true
        } catch (e: IOException) {
            Log.w(TAG, "Picture not kept: ${e.javaClass.simpleName}")
            false
        }
    }

    private companion object {
        const val TAG = "PhoneBlobs"

        /** How many pictures no longer in use stay: an album that comes back, a notification posted again. */
        const val SPARE = 8
        const val MAX_PX = NotificationLimits.PICTURE_PX * 2
        val HASH = Regex("[0-9a-f]{64}")
    }
}
