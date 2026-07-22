package chat.klas.openplaud.pen

import java.util.UUID

/**
 * LA518 ("AIDVRLink") BLE protocol — reverse-engineered, see reverse-engineering/PROTOCOL.md.
 *
 * Frame: 80 08 02 <op> <len> <payload[len]> <crc16-ARC big-endian>
 * Control write -> char f0f1; responses notify on f0f2; raw-MP3 file chunks notify on f0f4.
 * Cleartext, no encryption.
 */
object Protocol {
    // 16-bit UUIDs under the Bluetooth SIG base
    private fun u16(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
    val SERVICE: UUID = u16("f0f0")
    val CHAR_CMD: UUID = u16("f0f1")     // write commands here
    val CHAR_RESP: UUID = u16("f0f2")    // control responses notify here
    val CHAR_DATA: UUID = u16("f0f4")    // file-data (MP3) notifies here
    val CCCD: UUID = u16("2902")

    // Opcodes
    const val OP_SERIAL = 0x01
    const val OP_HANDSHAKE = 0x02
    const val OP_SET_ID = 0x03
    const val OP_SET_CLOCK = 0x04
    const val OP_DETAIL = 0x05
    const val OP_LIST = 0x0a
    const val OP_SELECT = 0x0b      // start file transfer by timestamp
    const val OP_DELETE = 0x0d      // permanent delete by timestamp
    const val OP_STATUS = 0x0f
    const val OP_RECYCLE = 0x15
    const val OP_REC_START = 0x06   // empty payload → pen starts recording, streams audio on f0f3
    const val OP_REC_STOP = 0x07    // empty payload → pen stops + saves to flash
    const val OP_NAME = 0x1f

    /** The connect ID token AI DVR Link sends (0x03): "139255" zero-padded to 17 bytes. */
    val ID_HANDSHAKE: ByteArray = "139255".toByteArray(Charsets.US_ASCII) + ByteArray(11)

    private val PREFIX = byteArrayOf(0x80.toByte(), 0x08, 0x02)

    /** CRC-16/ARC (poly 0xA001 reflected, init 0x0000). */
    fun crc16(data: ByteArray, len: Int = data.size): Int {
        var crc = 0
        for (i in 0 until len) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
        }
        return crc and 0xFFFF
    }

    /** Build a command frame: prefix + op + len + payload + 0x0000 trailer.
     *  IMPORTANT: the vendor app does NOT checksum commands — it appends a fixed
     *  0x0000 trailer (only the pen's *responses* carry a real CRC-16/ARC). Sending
     *  a computed CRC here made every command differ from the app in its last 2
     *  bytes, so the pen ignored them (record/select silently no-op'd). */
    fun frame(op: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val body = PREFIX + byteArrayOf(op.toByte(), payload.size.toByte()) + payload
        return body + byteArrayOf(0x00, 0x00)
    }

    /** ASCII timestamp filename, e.g. "20260721204657". Used unpadded by DELETE (0x0d). */
    fun tsPayload(ts: String): ByteArray = ts.toByteArray(Charsets.US_ASCII)

    /** SELECT (0x0b) needs the 14-char timestamp zero-padded to 18 bytes. */
    fun selectPayload(ts: String): ByteArray {
        val b = ByteArray(18)
        val t = ts.toByteArray(Charsets.US_ASCII)
        System.arraycopy(t, 0, b, 0, minOf(t.size, 18))
        return b
    }

    data class Resp(val op: Int, val len: Int, val payload: ByteArray)

    /** Parse a control notification frame. Returns null if it doesn't match the framing. */
    fun parse(b: ByteArray): Resp? {
        if (b.size < 6) return null
        if (b[0] != PREFIX[0] || b[1] != PREFIX[1] || b[2] != PREFIX[2]) return null
        val op = b[3].toInt() and 0xFF
        val len = b[4].toInt() and 0xFF
        if (b.size < 5 + len + 2) return null
        return Resp(op, len, b.copyOfRange(5, 5 + len))
    }

    data class Entry(val timestamp: String, val size: Int, val flag: Int)

    /** Parse a 0x0a list entry payload: <idx> <ts14> <size4 BE> <flag>. */
    fun parseListEntry(r: Resp): Entry? {
        // end-of-list marker: op 0x0a, len 1, payload[0]==0x02
        if (r.op != OP_LIST || r.len < 19) return null
        val p = r.payload
        val ts = String(p, 1, 14, Charsets.US_ASCII)
        if (!ts.all { it.isDigit() }) return null
        val size = ((p[15].toInt() and 0xFF) shl 24) or ((p[16].toInt() and 0xFF) shl 16) or
                ((p[17].toInt() and 0xFF) shl 8) or (p[18].toInt() and 0xFF)
        val flag = if (p.size > 19) p[19].toInt() and 0xFF else 0
        return Entry(ts, size, flag)
    }

    fun isListEnd(r: Resp): Boolean = r.op == OP_LIST && r.len == 1 && r.payload[0].toInt() == 0x02
    fun isDeleteOk(r: Resp): Boolean = r.op == OP_DELETE && r.len >= 1 && r.payload[0].toInt() == 0x00

    /** Device status (0x0f). Payload `00 <batt> 01 <switch> 1e ...`.
     *  byte[1] = battery %, byte[3] = physical slide switch (0x02 = meeting, 0x01 = call).
     *  Decoded from calibration: identical frames except byte[3] flips with the switch. */
    data class Status(val battery: Int, val mode: Int, val raw: ByteArray)
    fun parseStatus(r: Resp): Status? {
        if (r.op != OP_STATUS || r.len < 2) return null
        val batt = r.payload[1].toInt() and 0xFF
        val mode = if (r.payload.size > 3) r.payload[3].toInt() and 0xFF else -1
        return Status(if (batt in 0..100) batt else -1, mode, r.payload)
    }
}
