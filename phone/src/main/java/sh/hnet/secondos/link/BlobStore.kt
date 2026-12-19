package sh.hnet.secondos.link

import sh.hnet.secondos.protocol.wire.BlobAssembler

/**
 * The pictures the watch may ask for, by hash (LOGIKA-4 §2, §10): the covers of what is played, the pictures and
 * avatars of notifications. In memory only, the ones used last, up to [MAX_BYTES]: one that is gone is made again
 * when its notification or cover is sent again, and the watch is told when it asks for one no longer here.
 */
class BlobStore {
    // Ordered by use
    private val blobs = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var size = 0L

    /** Keeps [data]; its hash. */
    @Synchronized
    fun put(data: ByteArray): String {
        val hash = BlobAssembler.hash(data)
        if (blobs.get(hash) == null) {
            blobs[hash] = data
            size += data.size
            val oldest = blobs.entries.iterator()
            while (size > MAX_BYTES && blobs.size > 1) {
                size -= oldest.next().value.size
                oldest.remove()
            }
        }
        return hash
    }

    @Synchronized
    fun get(hash: String): ByteArray? = blobs.get(hash)

    /** Whether [hash] is kept. Asking counts as using it: what is still shown isn't the first to go (review). */
    @Synchronized
    operator fun contains(hash: String): Boolean = blobs.get(hash) != null

    private companion object {
        const val MAX_BYTES = 8L * 1024 * 1024
    }
}
