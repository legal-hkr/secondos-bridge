package sh.hnet.secondos.protocol.link

import sh.hnet.secondos.protocol.crypto.CipherState
import sh.hnet.secondos.protocol.crypto.NoiseTransport
import sh.hnet.secondos.protocol.wire.Codec
import sh.hnet.secondos.protocol.wire.Frame
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** Transport frames: each a whole message of at most [MAX_FRAME] bytes. Blocking; one reader and one writer. */
interface FrameChannel {
    fun send(frame: ByteArray)

    /** The next frame; [EOFException] when the channel closed. */
    fun receive(): ByteArray

    fun close()

    companion object {
        /** A Noise message's limit (LOGIKA-2 §4). */
        const val MAX_FRAME = 65535
    }
}

/** Frames over a byte stream (the L2CAP channel): a 2-byte big-endian length, then the frame, as Noise suggests. */
class StreamFrameChannel(private val input: InputStream, private val output: OutputStream, private val onClose: () -> Unit = {}) : FrameChannel {
    private val writeLock = Any()

    override fun send(frame: ByteArray) {
        require(frame.size <= FrameChannel.MAX_FRAME) { "Frame too large: ${frame.size}" }
        synchronized(writeLock) {
            output.write(byteArrayOf((frame.size ushr 8).toByte(), frame.size.toByte()))
            output.write(frame)
            output.flush()
        }
    }

    override fun receive(): ByteArray {
        val high = readByte()
        val low = readByte()
        val length = (high shl 8) or low
        val frame = ByteArray(length)
        var read = 0
        while (read < length) {
            // A closed L2CAP socket returns -1 (Android 17 made RFCOMM behave the same).
            val n = input.read(frame, read, length - read)
            if (n < 0) throw EOFException("Channel closed")
            read += n
        }
        return frame
    }

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Channel closed")
        return b
    }

    override fun close() = onClose()
}

/**
 * The encrypted channel after a handshake: protocol frames, several per Noise message, in both directions.
 * Sending is thread-safe; receiving belongs to one reader thread.
 */
class SecureChannel(private val channel: FrameChannel, transport: NoiseTransport) {
    private val sender: CipherState = transport.send
    private val receiver: CipherState = transport.receive
    private val sendLock = Any()

    /** The handshake hash: the same on both sides, unique to this session. */
    val handshakeHash: ByteArray = transport.handshakeHash

    /** The peer's static public key, as the handshake proved it. */
    val remoteStatic: ByteArray = transport.remoteStatic

    fun send(frames: List<Frame>) {
        val plaintext = Codec.encodeFrames(frames)
        require(plaintext.size <= MAX_PLAINTEXT) { "Frames too large for one message: ${plaintext.size}" }
        synchronized(sendLock) { channel.send(sender.encrypt(EMPTY, plaintext)) }
    }

    fun send(frame: Frame) = send(listOf(frame))

    /** The next message's frames; a forged or reordered message fails with a crypto error and ends the session. */
    fun receive(): List<Frame> = Codec.decodeFrames(receiver.decrypt(EMPTY, channel.receive()))

    fun close() {
        channel.close()
        synchronized(sendLock) { sender.destroy() }
        receiver.destroy()
    }

    companion object {
        private val EMPTY = ByteArray(0)

        /** Room for frames in one Noise message: the frame limit less the authentication tag. */
        const val MAX_PLAINTEXT = FrameChannel.MAX_FRAME - 16
    }
}
