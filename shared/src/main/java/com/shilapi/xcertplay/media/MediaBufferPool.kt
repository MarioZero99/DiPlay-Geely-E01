package com.shilapi.xcertplay.media

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One owner at a time. [release] returns the array to [pool] at most once.
 * A null pool means the array is ordinary garbage and [release] does nothing.
 */
class PooledBuffer internal constructor(
    val data: ByteArray,
    length: Int,
    private val pool: ByteBufferPool?,
) {
    var length: Int = length
        internal set

    private val released = AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) {
            pool?.recycle(data)
        }
    }

    companion object {
        fun unowned(data: ByteArray, length: Int = data.size): PooledBuffer =
            PooledBuffer(data, length.coerceIn(0, data.size), null)
    }
}

class ByteBufferPool(
    private val buckets: List<Bucket>,
) {
    class Bucket(val capacity: Int, val maxRetained: Int)

    private val free = buckets.associate { it.capacity to ArrayDeque<ByteArray>() }

    fun borrow(minCapacity: Int): PooledBuffer {
        if (minCapacity <= 0) return PooledBuffer.unowned(ByteArray(0))
        val bucket = buckets.firstOrNull { it.capacity >= minCapacity }
            ?: return PooledBuffer.unowned(ByteArray(minCapacity))
        val data = synchronized(free) {
            free.getValue(bucket.capacity).pollFirst()
        } ?: ByteArray(bucket.capacity)
        return PooledBuffer(data, minCapacity, this)
    }

    internal fun recycle(data: ByteArray) {
        val bucket = buckets.firstOrNull { it.capacity == data.size } ?: return
        synchronized(free) {
            val queue = free.getValue(bucket.capacity)
            if (queue.size < bucket.maxRetained) queue.addLast(data)
        }
    }
}

object MediaBufferPools {
    const val AUDIO_BUCKET = 4 * 1024
    const val VIDEO_MAX = 1024 * 1024

    val video = ByteBufferPool(
        listOf(
            ByteBufferPool.Bucket(32 * 1024, 6),
            ByteBufferPool.Bucket(128 * 1024, 6),
            ByteBufferPool.Bucket(256 * 1024, 6),
            ByteBufferPool.Bucket(VIDEO_MAX, 2),
        ),
    )

    val audio = ByteBufferPool(
        listOf(ByteBufferPool.Bucket(AUDIO_BUCKET, 32)),
    )
}
