package com.shilapi.xcertplay.media

import android.view.Surface
import com.shilapi.xcertplay.airplay.VideoCodec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal sealed interface VideoJob {
    data class Config(val codec: VideoCodec, val codecData: ByteArray) : VideoJob
    data class Frame(
        val nalus: ByteArray,
        val receivedNs: Long = System.nanoTime(),
        val length: Int = nalus.size,
        val pooled: PooledBuffer? = null,
    ) : VideoJob {
        private val claim = AtomicInteger(QUEUED)

        /** Decoder dequeued this frame and now owns [pooled]. */
        fun claimForDecoder(): Boolean = claim.compareAndSet(QUEUED, DECODER)

        /**
         * Discard won the frame while it was still queued.
         * A frame the decoder already claimed stays with the decoder.
         */
        fun releaseIfStillQueued(): Boolean {
            if (!claim.compareAndSet(QUEUED, RELEASED)) return false
            pooled?.release()
            return true
        }

        fun release() {
            while (true) {
                when (claim.get()) {
                    RELEASED -> return
                    QUEUED -> if (claim.compareAndSet(QUEUED, RELEASED)) {
                        pooled?.release()
                        return
                    }
                    else -> if (claim.compareAndSet(DECODER, RELEASED)) {
                        pooled?.release()
                        return
                    }
                }
            }
        }

        private companion object {
            const val QUEUED = 0
            const val DECODER = 1
            const val RELEASED = 2
        }
    }
    data class SurfaceChanged(
        val surface: Surface?,
        val applied: (Boolean) -> Unit = {},
    ) : VideoJob
    data object Resync : VideoJob
}

/** Do not resume dependent pictures after losing a reference frame. */
internal class VideoReferenceChain {
    var needsKeyFrame = true
        private set
    fun reset() { needsKeyFrame = true }
    fun accepts(bytes: ByteArray, codec: VideoCodec, length: Int = bytes.size): Boolean =
        !needsKeyFrame || MediaCodecSupport.isRandomAccessLengthPrefixed(bytes, codec, length)
    fun onQueued() { needsKeyFrame = false }
}

/** Limit latency and memory without ever dropping a reference frame silently. */
internal class VideoDecodeQueue(
    // Wi-Fi delivers frames in bursts after a radio gap; the decoder's 250 ms age check bounds latency.
    private val maxFrames: Int = 60,
    private val maxBytes: Int = 8 * 1024 * 1024,
) {
    private val jobs = LinkedBlockingQueue<VideoJob>()
    private var queuedFrames = 0
    private var queuedBytes = 0L

    @Synchronized fun offer(job: VideoJob) {
        if (job is VideoJob.Frame) {
            val frameBytes = job.length.toLong()
            if (queuedFrames >= maxFrames || queuedBytes + frameBytes > maxBytes) {
                discardFrames()
                jobs.offer(VideoJob.Resync)
            }
            // A single oversized frame is also a lost reference chain.
            if (frameBytes > maxBytes) {
                job.release()
                return
            }
            queuedFrames++
            queuedBytes += frameBytes
        }
        jobs.offer(job)
    }

    @Synchronized fun discardFrames() {
        val iterator = jobs.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item is VideoJob.Frame) item.releaseIfStillQueued()
            if (item is VideoJob.Frame || item is VideoJob.Resync) iterator.remove()
        }
        queuedFrames = 0
        queuedBytes = 0L
    }

    fun poll(timeoutMillis: Long): VideoJob? {
        var wait = timeoutMillis
        while (true) {
            val job = jobs.poll(wait, TimeUnit.MILLISECONDS) ?: return null
            wait = 0
            if (job is VideoJob.Frame && !job.claimForDecoder()) continue
            synchronized(this) {
                if (job is VideoJob.Frame) {
                    queuedFrames = maxOf(0, queuedFrames - 1)
                    queuedBytes = maxOf(0L, queuedBytes - job.length)
                }
            }
            return job
        }
    }
}

/** Drain output while waiting for input: full output buffers can otherwise starve input forever. */
internal object VideoInputPump {
    fun acquire(
        running: () -> Boolean,
        drain: () -> Unit,
        dequeue: () -> Int,
        nanoTime: () -> Long = System::nanoTime,
        timeoutNs: Long = TimeUnit.MILLISECONDS.toNanos(500),
    ): Int {
        val start = nanoTime()
        while (running()) {
            drain()
            val index = dequeue()
            if (index >= 0) return index
            if (nanoTime() - start >= timeoutNs) break
        }
        return -1
    }
}
