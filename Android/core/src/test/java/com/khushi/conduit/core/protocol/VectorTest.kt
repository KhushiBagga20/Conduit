package com.khushi.conduit.core.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Runs the language-neutral vectors in Shared/Protocol/vectors — the same
 * files ConduitKit's Swift tests run. That is what keeps two
 * implementations one protocol.
 */
class VectorTest {

    private val vectors = File(System.getProperty("conduit.vectors") ?: "../../Shared/Protocol/vectors")

    private fun load(name: String): JsonObject =
        Json.parseToJsonElement(File(vectors, name).readText()).jsonObject

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun validEnvelopesRoundTripToTheSameJsonValue() {
        val valid = load("envelopes.json")["valid"]!!.jsonArray
        assertTrue(valid.isNotEmpty())
        for (vector in valid.map { it.jsonObject }) {
            val name = vector["name"]!!.jsonPrimitive.content
            val input = vector["input"] ?: vector["json"]!!
            val expected = vector["json"]!!

            val envelope = Envelope.decode(input.toString())
            val reencoded = Json.parseToJsonElement(envelope.encode())
            assertEquals("vector: $name", expected, reencoded)
        }
    }

    @Test
    fun invalidEnvelopesAreRejected() {
        val invalid = load("envelopes.json")["invalid"]!!.jsonArray
        assertTrue(invalid.isNotEmpty())
        for (vector in invalid.map { it.jsonObject }) {
            val name = vector["name"]!!.jsonPrimitive.content
            try {
                Envelope.decode(vector["json"]!!.toString())
                fail("expected rejection: $name")
            } catch (_: ProtocolException) {
                // expected
            }
        }
    }

    @Test
    fun framesEncodeToTheVectorBytesAndDecodeBack() {
        val frames = load("frames.json")["frames"]!!.jsonArray
        assertTrue(frames.isNotEmpty())
        for (vector in frames.map { it.jsonObject }) {
            val name = vector["name"]!!.jsonPrimitive.content
            val channel = LinkChannel.of(vector["channel"]!!.jsonPrimitive.int)!!
            val frame = Frame(channel, vector["type"]!!.jsonPrimitive.int, hex(vector["payloadHex"]!!.jsonPrimitive.content))
            val bytes = hex(vector["frameHex"]!!.jsonPrimitive.content)

            assertTrue("encode: $name", frame.encode().contentEquals(bytes))
            assertEquals("decode: $name", listOf(frame), FrameDecoder().receive(bytes))
        }
    }

    @Test
    fun framesSplitAtEveryByteStillDecode() {
        val frames = load("frames.json")["frames"]!!.jsonArray
        val stream = frames.map { hex(it.jsonObject["frameHex"]!!.jsonPrimitive.content) }
            .fold(ByteArray(0)) { acc, bytes -> acc + bytes }

        val decoder = FrameDecoder()
        val decoded = stream.flatMap { decoder.receive(byteArrayOf(it)) }
        assertEquals(frames.size, decoded.size)
        assertTrue(decoded.map { it.encode() }.fold(ByteArray(0)) { acc, b -> acc + b }.contentEquals(stream))
    }

    @Test
    fun rejectedFramesFailAndPoisonTheDecoder() {
        val rejected = load("frames.json")["rejected"]!!.jsonArray as JsonArray
        for (vector in rejected.map { it.jsonObject }) {
            val name = vector["name"]!!.jsonPrimitive.content
            val expected = when (vector["reason"]!!.jsonPrimitive.content) {
                "unknown_channel" -> FrameException.Reason.UNKNOWN_CHANNEL
                "unknown_type" -> FrameException.Reason.UNKNOWN_TYPE
                else -> FrameException.Reason.TOO_LARGE
            }
            val decoder = FrameDecoder()
            try {
                decoder.receive(hex(vector["hex"]!!.jsonPrimitive.content))
                fail("expected rejection: $name")
            } catch (error: FrameException) {
                assertEquals("reason: $name", expected, error.reason)
            }
            try {
                decoder.receive(byteArrayOf(0))
                fail("decoder must stay failed: $name")
            } catch (_: FrameException) {
                // expected
            }
        }
    }

    @Test
    fun binaryMessagesMatchTheVectorBytes() {
        assertTrue(InputEvent.Move(-3, 12).toFrame().encode().contentEquals(hex("010000000004fffd000c")))
        assertTrue(InputEvent.Key(PhoneKey.VOLUME_DOWN, false).toFrame().encode().contentEquals(hex("010300000003000100")))
        assertTrue(Vibration(30, 160).toFrame().encode().contentEquals(hex("030000000003001ea0")))

        val events = listOf(
            InputEvent.Move(Short.MIN_VALUE, Short.MAX_VALUE),
            InputEvent.Button(PointerButton.MIDDLE, true),
            InputEvent.Scroll(0, -20),
            InputEvent.Key(PhoneKey.VOLUME_UP, true),
        )
        for (event in events) assertEquals(event, InputEvent.from(event.toFrame()))

        assertNull(InputEvent.from(Frame(LinkChannel.INPUT, 0, byteArrayOf(-1))))
        assertNull(Vibration.from(Frame(LinkChannel.HAPTIC, 0, byteArrayOf(0))))
    }

    @Test
    fun theMacScreenAndTapsOnItMatchTheVectorBytes() {
        assertTrue(InputEvent.PointerAt(32768, 16384).toFrame().encode().contentEquals(hex("01040000000480004000")))
        assertEquals(InputEvent.PointerAt(65535, 0), InputEvent.from(InputEvent.PointerAt(65535, 0).toFrame()))

        val config = VideoConfig.from(Frame(LinkChannel.MEDIA, MediaType.VIDEO_CONFIG, hex("07800438000000000167")))!!
        assertEquals(1920, config.width)
        assertEquals(1080, config.height)
        assertTrue(config.parameterSets.contentEquals(hex("0000000167")))

        val frame = VideoFrame.from(Frame(LinkChannel.MEDIA, MediaType.VIDEO_FRAME, hex("0100000000000f42400000000165")))!!
        assertTrue(frame.isKeyframe)
        assertEquals(1_000_000L, frame.presentationMicros)
        assertTrue(frame.data.contentEquals(hex("0000000165")))
        assertNull(VideoFrame.from(Frame(LinkChannel.MEDIA, MediaType.VIDEO_FRAME, ByteArray(8))))

        // Split for the decoder at the start codes: SPS (type 7), then PPS (type 8).
        val sets = VideoConfig(1920, 1080, 0, hex("00000001676400 1f 0000000168ee3c".replace(" ", "")))
        val (sps, pps) = sets.spsAndPps()
        assertTrue(sps!!.contentEquals(hex("000000016764001f")))
        assertTrue(pps!!.contentEquals(hex("0000000168ee3c")))
        assertNull(VideoConfig(1, 1, 0, hex("0000000165")).spsAndPps().first)
    }

    @Test
    fun fileChunksMatchTheVectorBytes() {
        val chunk = FileChunk(7, 65_536, "hi".encodeToByteArray())
        assertTrue(chunk.toFrame().encode().contentEquals(hex("05000000000e0000000700000000000100006869")))
        assertEquals(chunk, FileChunk.from(chunk.toFrame()))

        // Only the first bytes of a reused buffer go out.
        val buffer = "hi there".encodeToByteArray()
        assertTrue(FileChunk.frame(7, 65_536, buffer, 2).encode().contentEquals(hex("05000000000e0000000700000000000100006869")))

        val far = FileChunk(-1, (5L shl 32) + 3, ByteArray(0))
        assertEquals(far, FileChunk.from(far.toFrame()))
        assertNull(FileChunk.from(Frame(LinkChannel.FILE, 0, ByteArray(11))))
    }

    @Test
    fun unknownErrorCodesArePreservedAndNormalised() {
        val failure = Envelope(EnvelopeKind.Response("r", Outcome.Failure(ProtocolError("some_future_code", "New"))))
        val decoded = Envelope.decode(failure.encode()).kind as EnvelopeKind.Response
        val error = (decoded.outcome as Outcome.Failure).error
        assertEquals("some_future_code", error.code)
        assertEquals(ErrorCode.INTERNAL, error.normalizedCode)
    }
}
