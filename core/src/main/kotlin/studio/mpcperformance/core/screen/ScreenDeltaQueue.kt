package studio.mpcperformance.core.screen

import java.util.ArrayDeque

/**
 * One screen change, already converted to RGBA, stamped with its local arrival time (common clock, ns).
 * The renderer applies deltas in order once their *estimated display time* (arrival - screen latency)
 * is not later than the camera frame being composited, so camera and MPC display stay aligned even
 * though they reach the phone with different delays.
 */
class ScreenDelta(
    val generation: Int,
    val arrivalNs: Long,
    val x: Int, val y: Int, val w: Int, val h: Int,
    val pixels: ByteArray,
    /** true: framebuffer geometry changed; renderer must reallocate before applying. */
    val reset: Boolean,
    val fbWidth: Int, val fbHeight: Int, val rotation: Int,
)

/** Bounded byte-array pool keyed by power-of-two capacity. */
class BytePool(private val maxPooledBytes: Long = 48L * 1024 * 1024) {
    private val buckets = HashMap<Int, ArrayDeque<ByteArray>>()
    private var pooled = 0L

    @Synchronized
    fun obtain(size: Int): ByteArray {
        val cap = Integer.highestOneBit(maxOf(size, 64) - 1) shl 1
        val q = buckets[cap]
        val b = q?.pollFirst()
        if (b != null) { pooled -= b.size; return b }
        return ByteArray(cap)
    }

    @Synchronized
    fun recycle(b: ByteArray) {
        if (Integer.bitCount(b.size) != 1 || pooled + b.size > maxPooledBytes) return
        buckets.getOrPut(b.size) { ArrayDeque() }.addLast(b)
        pooled += b.size
    }
}

/**
 * Thread-safe FIFO between the network thread (producer) and the GL thread (consumer).
 * Bounded by bytes: if the consumer stalls (app in background, GL busy) the queue is dropped and a
 * resync from a full framebuffer snapshot is requested instead of growing without limit.
 */
class ScreenDeltaQueue(private val pool: BytePool, private val maxBytes: Long = 96L * 1024 * 1024) {
    private val q = ArrayDeque<ScreenDelta>()
    private var bytes = 0L
    @Volatile var resyncRequested = false
        private set
    @Volatile var droppedForOverflow = 0L
        private set

    @Synchronized
    fun push(d: ScreenDelta) {
        val size = d.w.toLong() * d.h * 4
        if (bytes + size > maxBytes) {
            clearLocked()
            resyncRequested = true
            droppedForOverflow++
        }
        q.addLast(d)
        bytes += size
    }

    /** Pops, in order, every delta for which [ready] is true for the head; stops at the first that is not. */
    fun drain(ready: (ScreenDelta) -> Boolean, apply: (ScreenDelta) -> Unit): Int {
        var n = 0
        while (true) {
            val d = pollIf(ready) ?: break
            try { apply(d) } finally { release(d) }
            n++
        }
        return n
    }

    @Synchronized
    fun pollIf(ready: (ScreenDelta) -> Boolean): ScreenDelta? {
        val head = q.peekFirst() ?: return null
        if (!ready(head)) return null
        q.pollFirst()
        bytes -= head.w.toLong() * head.h * 4
        return head
    }

    @Synchronized
    fun peekArrival(): Long? = q.peekFirst()?.arrivalNs

    fun release(d: ScreenDelta) = pool.recycle(d.pixels)

    @Synchronized
    fun clearAndRequestResync() { clearLocked(); resyncRequested = true }

    @Synchronized
    fun acknowledgeResync() { resyncRequested = false }

    @Synchronized
    fun size(): Int = q.size

    private fun clearLocked() {
        while (true) { val d = q.pollFirst() ?: break; pool.recycle(d.pixels) }
        bytes = 0
    }
}
