package io.github.user4ooksk.stopcard.policy

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Rewrite only verified process-priority packets; retain all native flags and caller buffers. */
object LmkdPriority {
    inline fun rewrite(request: ByteBuffer, adjust: (Int, Int, Int) -> Int): ByteBuffer? {
        val size = request.position()
        if (request.order() != ByteOrder.BIG_ENDIAN || size < 16 || size > 4096) return null
        val stride = when (request.getInt(0)) {
            1 -> if (size == 16 || size == 20 || size == 24) size else return null
            11 -> if ((size - 4) % 20 == 0) 20 else return null
            else -> return null
        }
        var result: ByteBuffer? = null
        var next = 4
        while (next < size) {
            val offset = next
            next += stride
            val pid = request.getInt(offset)
            val uid = request.getInt(offset + 4)
            val native = request.getInt(offset + 8)
            if (pid <= 0 || uid < 10000 || native !in 900..999) continue
            val value = adjust(pid, uid, native)
            if (value !in 700..899 || value >= native) continue
            if (result == null) {
                result = ByteBuffer.allocate(request.capacity()).order(request.order())
                result.put(0, request, 0, size)
                result.position(size)
            }
            result.putInt(offset + 8, value)
        }
        return result
    }
}
