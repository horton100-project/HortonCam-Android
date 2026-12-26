package hu.horton100.cam.net

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Horton Cam protokoll v1 – üzenetkeret (lásd docs/PROTOKOLL.md). */
object Msg {
    const val HELLO = 0x01
    const val CONFIG = 0x02
    const val CONFIG_ACK = 0x03
    const val VIDEO_CONFIG = 0x10
    const val VIDEO_FRAME = 0x11
    /** Hang (0.7+): AAC AudioSpecificConfig, illetve 8 bájt időbélyeg (µs) + AAC keret. Csak ha a gép kérte (CONFIG "audio"). */
    const val AUDIO_CONFIG = 0x20
    const val AUDIO_FRAME = 0x21
    const val CONTROL = 0x30
    const val STATUS = 0x31
    const val PING = 0x40
    const val PONG = 0x41
    const val PAIR_PROOF = 0x50
    const val PAIR_OK = 0x51
    const val BYE = 0x7F

    const val FLAG_KEYFRAME = 0x01

    const val PROTOCOL_VERSION = 1
    const val HEADER_SIZE = 8
    const val MAX_VIDEO_PAYLOAD = 8 * 1024 * 1024
    const val MAX_OTHER_PAYLOAD = 64 * 1024

    fun maxPayload(type: Int): Int =
        if (type == VIDEO_FRAME || type == VIDEO_CONFIG) MAX_VIDEO_PAYLOAD else MAX_OTHER_PAYLOAD
}

class ProtocolException(message: String) : IOException(message)

class Frame(val type: Int, val flags: Int, val payload: ByteArray)

/** Keretolvasó szigorú méretkorlátokkal. */
class FrameReader(input: InputStream) {
    private val dis = DataInputStream(input)
    private val header = ByteArray(Msg.HEADER_SIZE)

    /** null = a másik fél rendben bontotta a kapcsolatot. */
    fun read(): Frame? {
        try {
            dis.readFully(header)
        } catch (e: EOFException) {
            return null
        }
        val type = header[0].toInt() and 0xFF
        val flags = header[1].toInt() and 0xFF
        val length = ((header[4].toLong() and 0xFF) shl 24) or
            ((header[5].toLong() and 0xFF) shl 16) or
            ((header[6].toLong() and 0xFF) shl 8) or
            (header[7].toLong() and 0xFF)
        if (length > Msg.maxPayload(type)) {
            throw ProtocolException("Túl nagy üzenet: típus=$type hossz=$length")
        }
        val payload = ByteArray(length.toInt())
        dis.readFully(payload)
        return Frame(type, flags, payload)
    }
}

/** Szálbiztos keretíró. */
class FrameWriter(output: OutputStream) {
    private val out = BufferedOutputStream(output, 256 * 1024)
    private val header = ByteArray(Msg.HEADER_SIZE)

    @Synchronized
    fun write(type: Int, flags: Int, payload: ByteArray, offset: Int = 0, length: Int = payload.size) {
        writeInternal(type, flags, null, payload, offset, length)
    }

    /** Videó/hang: 8 bájt PTS (µs) + adat. */
    @Synchronized
    fun writeTimed(type: Int, flags: Int, ptsUs: Long, data: ByteArray, offset: Int, length: Int) {
        writeInternal(type, flags, ptsUs, data, offset, length)
    }

    private fun writeInternal(type: Int, flags: Int, ptsUs: Long?, data: ByteArray, offset: Int, length: Int) {
        val total = length + (if (ptsUs != null) 8 else 0)
        require(total <= Msg.maxPayload(type)) { "Túl nagy kimenő üzenet: $total" }
        header[0] = type.toByte()
        header[1] = flags.toByte()
        header[2] = 0
        header[3] = 0
        header[4] = (total ushr 24).toByte()
        header[5] = (total ushr 16).toByte()
        header[6] = (total ushr 8).toByte()
        header[7] = total.toByte()
        out.write(header)
        if (ptsUs != null) {
            for (i in 7 downTo 0) out.write((ptsUs ushr (i * 8)).toInt() and 0xFF)
        }
        out.write(data, offset, length)
        out.flush()
    }
}
