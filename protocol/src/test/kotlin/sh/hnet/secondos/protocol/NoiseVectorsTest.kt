package sh.hnet.secondos.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import sh.hnet.secondos.protocol.crypto.HandshakeState
import sh.hnet.secondos.protocol.crypto.KeyPair
import sh.hnet.secondos.protocol.crypto.NoisePattern
import java.security.SecureRandom

/** The Noise implementation against the cacophony vectors (public domain) for the three patterns the bridge uses. */
class NoiseVectorsTest {
    private val vectors: List<JsonObject> = Json.parseToJsonElement(
        requireNotNull(javaClass.getResource("/noise/cacophony-bridge.json")).readText(),
    ).jsonObject["vectors"]!!.jsonArray.map { it.jsonObject }

    @Test fun kk() = run(NoisePattern.KK)

    @Test fun ikPsk2() = run(NoisePattern.IK_PSK2)

    @Test fun xxPsk3() = run(NoisePattern.XX_PSK3)

    private fun run(pattern: NoisePattern) {
        val vector = vectors.single { it.string("protocol_name") == pattern.protocolName }
        val random = SecureRandom()
        val initiator = HandshakeState(
            pattern, true, vector.hex("init_prologue"), KeyPair.fromPrivate(vector.hex("init_static")),
            vector.hexOrNull("init_remote_static"), vector.psk("init_psks"), random, KeyPair.fromPrivate(vector.hex("init_ephemeral")),
        )
        val responder = HandshakeState(
            pattern, false, vector.hex("resp_prologue"), KeyPair.fromPrivate(vector.hex("resp_static")),
            vector.hexOrNull("resp_remote_static"), vector.psk("resp_psks"), random, KeyPair.fromPrivate(vector.hex("resp_ephemeral")),
        )
        val messages = vector["messages"]!!.jsonArray.map { it.jsonObject }
        var index = 0
        while (!initiator.isComplete) {
            val (writer, reader) = if (initiator.isMyTurn) initiator to responder else responder to initiator
            val message = messages[index++]
            val ciphertext = writer.writeMessage(message.hex("payload"))
            assertArrayEquals("handshake message ${index - 1}", message.hex("ciphertext"), ciphertext)
            assertArrayEquals(message.hex("payload"), reader.readMessage(ciphertext))
        }
        val i = initiator.split()
        val r = responder.split()
        assertArrayEquals(vector.hex("handshake_hash"), i.handshakeHash)
        assertArrayEquals(vector.hex("handshake_hash"), r.handshakeHash)
        // Transport messages alternate from the initiator, as the vectors' remaining messages do.
        for (k in index until messages.size) {
            val fromInitiator = (k % 2 == 0)
            val (send, receive) = if (fromInitiator) i.send to r.receive else r.send to i.receive
            val ciphertext = send.encrypt(ByteArray(0), messages[k].hex("payload"))
            assertArrayEquals("transport message $k", messages[k].hex("ciphertext"), ciphertext)
            assertArrayEquals(messages[k].hex("payload"), receive.decrypt(ByteArray(0), ciphertext))
        }
        assertEquals(messages.size, messages.size)
    }

    private fun JsonObject.string(key: String) = this[key]!!.jsonPrimitive.content
    private fun JsonObject.hex(key: String) = hexToBytes(string(key))
    private fun JsonObject.hexOrNull(key: String) = this[key]?.jsonPrimitive?.content?.let(::hexToBytes)
    private fun JsonObject.psk(key: String) = this[key]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content?.let(::hexToBytes)
}

internal fun hexToBytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
