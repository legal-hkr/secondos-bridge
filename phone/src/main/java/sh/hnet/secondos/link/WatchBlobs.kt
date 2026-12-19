package sh.hnet.secondos.link

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobChunk

/**
 * What the watch sends when asked for by its hash (LOGIKA-5): the lists of choices of its options – its apps, for a
 * button – and the pictures those name. Asked for once a session, kept in memory only, the ones used last; a hash is
 * a hash of the content, so what is here is what was asked for. [ask] sends the request, if the link is up.
 */
class WatchBlobs(private val ask: (String) -> Unit) {
    // Ordered by use
    private val kept = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var size = 0L
    private val asked = HashSet<String>()
    private val assembler = BlobAssembler()
    private val _arrivals = MutableStateFlow(0)

    /** Counts what arrived: a reader that found nothing looks again. */
    val arrivals: StateFlow<Int> = _arrivals.asStateFlow()

    /** What [hash] names, if it is here. Data of no bytes is, always: its name says all of it, and the watch never sends it (a list with nothing in it; review). */
    @Synchronized
    fun get(hash: String): ByteArray? = if (hash == BlobAssembler.EMPTY) NOTHING else kept[hash]

    /** Asks the watch for [hash] unless it is here or was asked for in this session already. */
    fun want(hash: String) {
        val needed = synchronized(this) { HASH.matches(hash) && hash != BlobAssembler.EMPTY && hash !in kept && asked.add(hash) }
        if (needed) ask(hash)
    }

    /** A piece of something asked for; an empty one says the watch has no such thing (not asked again this session). */
    fun onChunk(chunk: BlobChunk) {
        synchronized(this) {
            if (chunk.hash !in asked || chunk.total <= 0) return
            val whole = assembler.add(chunk) ?: return
            asked -= chunk.hash
            kept[chunk.hash] = whole
            size += whole.size
            val oldest = kept.entries.iterator()
            while (size > MAX_BYTES && kept.size > 1) {
                size -= oldest.next().value.size
                oldest.remove()
            }
        }
        _arrivals.update { it + 1 }
    }

    /** A session began: what was asked for and never came may be asked for again. */
    @Synchronized
    fun onSession() {
        asked.clear()
        assembler.clear()
    }

    /** The watch is forgotten: nothing of it stays. */
    @Synchronized
    fun clear() {
        kept.clear()
        size = 0
        asked.clear()
        assembler.clear()
    }

    private companion object {
        val HASH = Regex("[0-9a-f]{64}")
        val NOTHING = ByteArray(0)
        const val MAX_BYTES = 4L * 1024 * 1024
    }
}
