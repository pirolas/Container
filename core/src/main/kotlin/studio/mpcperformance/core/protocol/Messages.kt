package studio.mpcperformance.core.protocol

import java.nio.charset.StandardCharsets

/**
 * MPC Remote Screen wire protocol, version 2.
 *
 * Sources (no official inMusic specification is published):
 *  - inMusic viewer README/CHANGELOG (features, port field, DeviceInfo message, audio format/latency).
 *  - Community description "SPEC.md" of mpc-remote-screen-viewer-gpui and the MIT-licensed MPCR viewer,
 *    both reporting successful tests against real MPC hardware.
 * Everything here is an independent Kotlin implementation of that description. Fields whose meaning is
 * not verified are preserved but not interpreted.
 *
 * Envelope: u8 type, u32le payloadLength, payload. All integers little-endian.
 */
object MsgType {
    const val HELLO = 1
    const val AUTH = 2
    const val AUTH_RESULT = 3
    const val SERVER_INIT = 4
    const val FRAME_UPDATE = 5
    const val ACK = 6
    const val REQUEST_FULL_REFRESH = 7
    const val SET_OPTIONS = 8
    const val PING = 9
    const val PONG = 10
    const val BYE = 11
    const val INPUT = 12
    const val AUDIO_CONTROL = 13
    const val AUDIO_FORMAT = 14
    const val AUDIO_PACKET = 15
    const val DEVICE_INFO = 16

    fun name(type: Int): String = when (type) {
        HELLO -> "Hello"; AUTH -> "Auth"; AUTH_RESULT -> "AuthResult"; SERVER_INIT -> "ServerInit"
        FRAME_UPDATE -> "FrameUpdate"; ACK -> "Ack"; REQUEST_FULL_REFRESH -> "RequestFullRefresh"
        SET_OPTIONS -> "SetOptions"; PING -> "Ping"; PONG -> "Pong"; BYE -> "Bye"; INPUT -> "Input"
        AUDIO_CONTROL -> "AudioControl"; AUDIO_FORMAT -> "AudioFormat"; AUDIO_PACKET -> "AudioPacket"
        DEVICE_INFO -> "DeviceInfo"; else -> "Unknown($type)"
    }
}

object ProtocolConstants {
    const val DEFAULT_PORT = 7447
    const val PROTOCOL_VERSION = 2
    const val ENVELOPE_SIZE = 5
    const val MAX_FRAME_PAYLOAD = 64 * 1024 * 1024
    const val MAX_OTHER_PAYLOAD = 4 * 1024 * 1024

    /** Screen codec bits: 0 raw, 1 LZ4 block, 2 Zstandard, 3 solid, 4 JPEG. */
    const val SCREEN_CODEC_RAW = 1 shl 0
    const val SCREEN_CODEC_LZ4 = 1 shl 1
    const val SCREEN_CODEC_ZSTD = 1 shl 2
    const val SCREEN_CODEC_SOLID = 1 shl 3
    const val SCREEN_CODEC_JPEG = 1 shl 4

    /** Zstandard is not offered: this client does not ship a Zstd decoder (same choice as MPCR). */
    const val SCREEN_MASK_DEFAULT = SCREEN_CODEC_RAW or SCREEN_CODEC_LZ4 or SCREEN_CODEC_SOLID or SCREEN_CODEC_JPEG
    /** Without JPEG: the MPC can only send exact pixels (it may still drop low bits, see quantization). */
    const val SCREEN_MASK_LOSSLESS = SCREEN_CODEC_RAW or SCREEN_CODEC_LZ4 or SCREEN_CODEC_SOLID

    /** Audio codec bits: 0 PCM16, 1 IMA ADPCM, 2 predictive/Rice. */
    const val AUDIO_CODEC_PCM16 = 1 shl 0
    const val AUDIO_CODEC_ADPCM = 1 shl 1
    const val AUDIO_CODEC_RICE = 1 shl 2

    /** Auth extension byte sent by known clients; its server-side meaning is unverified. */
    const val AUTH_EXTENSION = 0x01

    const val INPUT_TOUCH = 0x01
    const val INPUT_MOUSE = 0x02
    const val INPUT_KEYBOARD = 0x04
}

class ProtocolException(message: String, val terminal: Boolean = false) : Exception(message)

/** Little-endian cursor over a byte array range. No allocation except for strings. */
class LeReader(val buf: ByteArray, var pos: Int, val end: Int) {
    val remaining: Int get() = end - pos

    fun need(n: Int) {
        if (n < 0 || pos + n > end) throw ProtocolException("Messaggio troncato (servono $n byte, restano $remaining)")
    }

    fun u8(): Int { need(1); return buf[pos++].toInt() and 0xff }
    fun u16(): Int { need(2); val v = (buf[pos].toInt() and 0xff) or ((buf[pos + 1].toInt() and 0xff) shl 8); pos += 2; return v }
    fun i16(): Int = u16().toShort().toInt()
    fun u32(): Long {
        need(4)
        val v = (buf[pos].toLong() and 0xff) or ((buf[pos + 1].toLong() and 0xff) shl 8) or
            ((buf[pos + 2].toLong() and 0xff) shl 16) or ((buf[pos + 3].toLong() and 0xff) shl 24)
        pos += 4
        return v
    }
    fun u64(): Long {
        val lo = u32(); val hi = u32()
        return lo or (hi shl 32)
    }
    fun bytes(n: Int): ByteArray { need(n); val out = buf.copyOfRange(pos, pos + n); pos += n; return out }
    fun skip(n: Int) { need(n); pos += n }
    fun shortString(): String {
        val n = u8(); need(n)
        val s = String(buf, pos, n, StandardCharsets.UTF_8)
        pos += n
        return s
    }
}

/** Growable little-endian writer, used for the (small) client→server messages. */
class LeWriter(initial: Int = 64) {
    var buf = ByteArray(initial); private set
    var size = 0; private set

    private fun ensure(n: Int) { if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n)) }
    fun u8(v: Int) = apply { ensure(1); buf[size++] = v.toByte() }
    fun u16(v: Int) = apply { ensure(2); buf[size++] = v.toByte(); buf[size++] = (v shr 8).toByte() }
    fun u32(v: Long) = apply { ensure(4); for (i in 0 until 4) buf[size++] = (v shr (8 * i)).toByte() }
    fun u64(v: Long) = apply { ensure(8); for (i in 0 until 8) buf[size++] = (v shr (8 * i)).toByte() }
    fun bytes(b: ByteArray) = apply { ensure(b.size); System.arraycopy(b, 0, buf, size, b.size); size += b.size }
    fun toByteArray(): ByteArray = buf.copyOf(size)
}

fun envelope(type: Int, payload: ByteArray): ByteArray {
    val out = ByteArray(ProtocolConstants.ENVELOPE_SIZE + payload.size)
    out[0] = type.toByte()
    val n = payload.size
    out[1] = n.toByte(); out[2] = (n shr 8).toByte(); out[3] = (n shr 16).toByte(); out[4] = (n shr 24).toByte()
    System.arraycopy(payload, 0, out, 5, n)
    return out
}

data class Hello(val version: Int, val flags: Int, val serverNonce: ByteArray, val extraBytes: Int) {
    val requiresServerProof: Boolean get() = (flags and 1) != 0

    companion object {
        fun parse(p: ByteArray, len: Int): Hello {
            if (len < 24) throw ProtocolException("Hello troppo corto ($len byte): il servizio non sembra MPC Remote Screen", terminal = true)
            if (p[0] != 'R'.code.toByte() || p[1] != 'S'.code.toByte() || p[2] != 'C'.code.toByte() || p[3] != 'R'.code.toByte()) {
                throw ProtocolException("Firma 'RSCR' assente: alla porta indicata non risponde MPC Remote Screen", terminal = true)
            }
            val r = LeReader(p, 4, len)
            val version = r.u16()
            val flags = r.u16()
            val nonce = r.bytes(16)
            return Hello(version, flags, nonce, len - 24)
        }
    }
}

data class PixelFormat(
    val bitsPerPixel: Int,
    val redShift: Int, val redBits: Int,
    val greenShift: Int, val greenBits: Int,
    val blueShift: Int, val blueBits: Int,
) {
    val bytesPerPixel: Int get() = bitsPerPixel / 8

    fun validate() {
        if (bitsPerPixel != 16 && bitsPerPixel != 24 && bitsPerPixel != 32) throw ProtocolException("bpp non supportato: $bitsPerPixel")
        for ((s, b) in listOf(redShift to redBits, greenShift to greenBits, blueShift to blueBits)) {
            if (b !in 1..8 || s + b > bitsPerPixel) throw ProtocolException("Formato pixel non valido")
        }
    }

    /** JPEG rectangles are only defined for 32-bit 8:8:8 RGB/BGR layouts. */
    val jpegCompatible: Boolean
        get() = bitsPerPixel == 32 && redBits == 8 && greenBits == 8 && blueBits == 8 && greenShift == 8 &&
            ((redShift == 0 && blueShift == 16) || (redShift == 16 && blueShift == 0))

    override fun toString() = "${bitsPerPixel}bpp R$redBits@$redShift G$greenBits@$greenShift B$blueBits@$blueShift"
}

data class ServerInit(
    val nativeWidth: Int,
    val nativeHeight: Int,
    val pixelFormat: PixelFormat,
    val screenName: String,
    /** Clockwise quarter turns needed to show the native framebuffer upright. */
    val rotation: Int,
    val inputCapabilities: Int,
    val audioAvailable: Boolean,
) {
    val uprightWidth: Int get() = if (rotation and 1 == 0) nativeWidth else nativeHeight
    val uprightHeight: Int get() = if (rotation and 1 == 0) nativeHeight else nativeWidth

    companion object {
        fun parse(p: ByteArray, len: Int): ServerInit {
            val r = LeReader(p, 0, len)
            val w = r.u16(); val h = r.u16()
            val pf = PixelFormat(r.u8(), r.u8(), r.u8(), r.u8(), r.u8(), r.u8(), r.u8())
            val name = r.shortString()
            val rotation = r.u8()
            val input = r.u8()
            val audio = if (r.remaining > 0) r.u8() != 0 else false
            if (w == 0 || h == 0) throw ProtocolException("Dimensioni schermo nulle")
            if (w.toLong() * h * 4 > ProtocolConstants.MAX_FRAME_PAYLOAD) throw ProtocolException("Schermo troppo grande: ${w}x$h")
            if (rotation > 3) throw ProtocolException("Rotazione non valida: $rotation")
            pf.validate()
            return ServerInit(w, h, pf, name, rotation, input, audio)
        }
    }
}

data class AudioFormat(val sampleRate: Int, val channels: Int, val codec: Int) {
    val codecName: String get() = when (codec) { 0 -> "PCM 16 bit"; 1 -> "IMA ADPCM (con perdita)"; 2 -> "Predittivo/Rice (senza perdita)"; else -> "codec $codec" }

    companion object {
        fun parse(p: ByteArray, len: Int): AudioFormat {
            if (len != 6) throw ProtocolException("AudioFormat di lunghezza inattesa: $len")
            val r = LeReader(p, 0, len)
            val rate = r.u32()
            val ch = r.u8()
            val codec = r.u8()
            if (rate !in 8000L..384000L || ch !in 1..8 || codec !in 0..2) throw ProtocolException("AudioFormat non valido: $rate Hz, $ch canali, codec $codec")
            return AudioFormat(rate.toInt(), ch, codec)
        }
    }
}

data class DeviceInfo(val model: String, val serial: String, val firmware: String) {
    companion object {
        fun parse(p: ByteArray, len: Int): DeviceInfo {
            val r = LeReader(p, 0, len)
            return DeviceInfo(r.shortString(), r.shortString(), r.shortString())
        }
    }
}

/** Visitor over the rectangles of a FrameUpdate without copying encoded data. */
interface RectVisitor {
    fun rect(x: Int, y: Int, w: Int, h: Int, codec: Int, dropBits: Int, data: ByteArray, offset: Int, length: Int)
}

data class FrameHeader(val frameId: Long, val quality: Int, val rectCount: Int)

object FrameUpdateParser {
    /** Parses the header and visits every rectangle in order. Structural corruption throws. */
    fun parse(p: ByteArray, len: Int, visitor: RectVisitor): FrameHeader {
        val r = LeReader(p, 0, len)
        val id = r.u32()
        val quality = r.u8()
        val count = r.u16()
        for (i in 0 until count) {
            val x = r.u16(); val y = r.u16(); val w = r.u16(); val h = r.u16()
            val codec = r.u8(); val drop = r.u8()
            val n = r.u32()
            if (n > r.remaining) throw ProtocolException("Rettangolo $i oltre la fine del messaggio")
            val off = r.pos
            r.skip(n.toInt())
            visitor.rect(x, y, w, h, codec, drop, p, off, n.toInt())
        }
        return FrameHeader(id, quality, count)
    }
}

object ClientMessages {
    fun auth(clientNonce: ByteArray, proof: ByteArray, screenCodecMask: Int): ByteArray =
        envelope(MsgType.AUTH, LeWriter(50).bytes(clientNonce).bytes(proof).u8(screenCodecMask).u8(ProtocolConstants.AUTH_EXTENSION).toByteArray())

    fun ack(frameId: Long): ByteArray = envelope(MsgType.ACK, LeWriter(4).u32(frameId).toByteArray())
    fun fullRefresh(): ByteArray = envelope(MsgType.REQUEST_FULL_REFRESH, ByteArray(0))
    fun setOptions(fpsLimit: Int, screenCodecMask: Int): ByteArray =
        envelope(MsgType.SET_OPTIONS, LeWriter(2).u8(fpsLimit.coerceIn(0, 120)).u8(screenCodecMask).toByteArray())
    fun ping(token: Long): ByteArray = envelope(MsgType.PING, LeWriter(8).u64(token).toByteArray())
    fun pong(payload: ByteArray, len: Int): ByteArray = envelope(MsgType.PONG, payload.copyOf(len))
    fun audioControl(enabled: Boolean, audioCodecMask: Int): ByteArray =
        envelope(MsgType.AUDIO_CONTROL, byteArrayOf(if (enabled) 1 else 0, audioCodecMask.toByte()))
    fun bye(reason: String): ByteArray {
        val b = reason.toByteArray(StandardCharsets.UTF_8).let { if (it.size > 255) it.copyOf(255) else it }
        return envelope(MsgType.BYE, LeWriter(1 + b.size).u8(b.size).bytes(b).toByteArray())
    }
}
