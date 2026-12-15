package com.tabwatch.protocol

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Splits arbitrarily large UTF-8 JSON payloads (status, notifications, app lists,
 * or Base64 AAC voice recordings) into BLE GATT chunks with a 6-byte framing header,
 * and reassembles them safely in order.
 *
 * Frame header (6 bytes):
 *   [0]   = 0x54 ('T' magic byte)
 *   [1]   = msgId (0..255 rolling ID)
 *   [2,3] = chunkIndex (uint16 big-endian)
 *   [4,5] = totalChunks (uint16 big-endian)
 *   [6..] = chunk payload bytes
 */
object BleChunker {

    const val HEADER_SIZE = 6
    const val MAGIC: Byte = 0x54
    private val nextMsgId = AtomicInteger(1)

    fun encode(json: String, mtu: Int = 512): List<ByteArray> {
        val raw = json.toByteArray(Charsets.UTF_8)
        val maxPayload = (mtu - 3 - HEADER_SIZE).coerceIn(14, 480)
        val msgId = (nextMsgId.getAndIncrement() and 0xFF).toByte()
        val total = ((raw.size + maxPayload - 1) / maxPayload).coerceAtLeast(1)

        val chunks = ArrayList<ByteArray>(total)
        var offset = 0
        for (idx in 0 until total) {
            val end = (offset + maxPayload).coerceAtMost(raw.size)
            val len = end - offset
            val frame = ByteArray(HEADER_SIZE + len)
            frame[0] = MAGIC
            frame[1] = msgId
            frame[2] = ((idx ushr 8) and 0xFF).toByte()
            frame[3] = (idx and 0xFF).toByte()
            frame[4] = ((total ushr 8) and 0xFF).toByte()
            frame[5] = (total and 0xFF).toByte()
            if (len > 0) {
                System.arraycopy(raw, offset, frame, HEADER_SIZE, len)
            }
            chunks.add(frame)
            offset = end
        }
        return chunks
    }
}

class BleReassembler {

    private class InFlight(val total: Int) {
        val parts = arrayOfNulls<ByteArray>(total)
        var received = 0
        val createdAt = System.currentTimeMillis()
    }

    private val buffers = LinkedHashMap<Int, InFlight>()

    @Synchronized
    fun onChunkReceived(frame: ByteArray): String? {
        if (frame.size < BleChunker.HEADER_SIZE || frame[0] != BleChunker.MAGIC) {
            return null
        }
        val msgId = frame[1].toInt() and 0xFF
        val idx = ((frame[2].toInt() and 0xFF) shl 8) or (frame[3].toInt() and 0xFF)
        val total = ((frame[4].toInt() and 0xFF) shl 8) or (frame[5].toInt() and 0xFF)
        if (total <= 0 || total > 8192 || idx < 0 || idx >= total) {
            return null
        }

        val payload = frame.copyOfRange(BleChunker.HEADER_SIZE, frame.size)
        if (total == 1) {
            return String(payload, Charsets.UTF_8)
        }

        pruneStale()
        var state = buffers[msgId]
        if (state == null || state.total != total) {
            state = InFlight(total)
            buffers[msgId] = state
        }
        if (state.parts[idx] == null) {
            state.parts[idx] = payload
            state.received++
        }
        if (state.received == total) {
            buffers.remove(msgId)
            val out = ByteArrayOutputStream()
            for (part in state.parts) {
                if (part != null) out.write(part)
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
        return null
    }

    private fun pruneStale() {
        val now = System.currentTimeMillis()
        val it = buffers.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.createdAt > 45_000L || buffers.size > 16) {
                it.remove()
            }
        }
    }
}
