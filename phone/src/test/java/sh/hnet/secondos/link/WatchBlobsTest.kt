package sh.hnet.secondos.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobChunk

class WatchBlobsTest {
    private val asked = ArrayList<String>()
    private val blobs = WatchBlobs { asked += it }
    private val data = ByteArray(70_000) { (it % 251).toByte() }
    private val hash = BlobAssembler.hash(data)

    @Test fun whatIsAskedForArrivesInPiecesOnce() {
        blobs.want(hash)
        blobs.want(hash)
        assertEquals(listOf(hash), asked)
        assertNull(blobs.get(hash))
        BlobAssembler.split(hash, data).forEach(blobs::onChunk)
        assertArrayEquals(data, blobs.get(hash))
        assertEquals(1, blobs.arrivals.value)
        // Here already: not asked for again
        blobs.want(hash)
        assertEquals(listOf(hash), asked)
    }

    @Test fun dataOfNoBytesIsHereWithoutAsking() {
        // A list with nothing in it: the watch never sends it, and its name says all of it
        assertArrayEquals(ByteArray(0), blobs.get(BlobAssembler.EMPTY))
        blobs.want(BlobAssembler.EMPTY)
        assertEquals(emptyList<String>(), asked)
        blobs.clear()
        assertArrayEquals(ByteArray(0), blobs.get(BlobAssembler.EMPTY))
    }

    @Test fun whatWasNotAskedForIsNotKept() {
        BlobAssembler.split(hash, data).forEach(blobs::onChunk)
        assertNull(blobs.get(hash))
        blobs.want("not a hash")
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun aRefusalStandsForTheSessionAndANewSessionAsksAgain() {
        blobs.want(hash)
        blobs.onChunk(BlobChunk(hash))
        blobs.want(hash)
        assertEquals(1, asked.size)
        blobs.onSession()
        blobs.want(hash)
        assertEquals(2, asked.size)
    }

    @Test fun piecesOfTwoThingsMayComeMixed() {
        val other = ByteArray(40_000) { (it % 7).toByte() }
        val otherHash = BlobAssembler.hash(other)
        blobs.want(hash)
        blobs.want(otherHash)
        val a = BlobAssembler.split(hash, data)
        val b = BlobAssembler.split(otherHash, other)
        listOf(a[0], b[0], a[1], b[1], a[2]).forEach(blobs::onChunk)
        assertArrayEquals(data, blobs.get(hash))
        assertArrayEquals(other, blobs.get(otherHash))
    }
}
