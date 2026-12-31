package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.VideoCodec
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class VideoDecodeQueueTest {
    @Test fun aSurfaceChangeKeepsItsCallback() {
        val queue = VideoDecodeQueue()
        var applied = false
        queue.offer(VideoJob.SurfaceChanged(null) { applied = true })
        val job = queue.poll(0) as VideoJob.SurfaceChanged
        job.applied(true)
        assertTrue(applied)
    }

    @Test fun lostReferenceChainWaitsForSuccessfullyQueuedKeyframe() {
        val chain = VideoReferenceChain()
        val predicted = byteArrayOf(0, 0, 0, 1, 0x41, 1)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1)
        assertFalse(chain.accepts(predicted, VideoCodec.H264))
        assertTrue(chain.accepts(idr, VideoCodec.H264))
        assertTrue(chain.needsKeyFrame) // Receiving it is insufficient if the codec is still busy.
        chain.onQueued()
        assertTrue(chain.accepts(predicted, VideoCodec.H264))
        chain.reset()
        assertFalse(chain.accepts(predicted, VideoCodec.H264))
    }

    @Test fun overflowPreservesConfigurationAndResetsBeforeNewReferenceChain() {
        val queue = VideoDecodeQueue(maxFrames = 2)
        val config = VideoJob.Config(VideoCodec.H264, byteArrayOf(1))
        val surface = VideoJob.SurfaceChanged(null)
        queue.offer(config)
        queue.offer(VideoJob.Frame(byteArrayOf(1)))
        queue.offer(surface)
        queue.offer(VideoJob.Frame(byteArrayOf(2)))
        queue.offer(VideoJob.Frame(byteArrayOf(3)))
        assertSame(config, queue.poll(0))
        assertSame(surface, queue.poll(0))
        assertEquals(VideoJob.Resync, queue.poll(0))
        assertArrayEquals(byteArrayOf(3), (queue.poll(0) as VideoJob.Frame).nalus)
        assertNull(queue.poll(0))
    }

    @Test fun byteBudgetAlsoTriggersRecoveryAndRejectsOversizedFrame() {
        val queue = VideoDecodeQueue(maxFrames = 8, maxBytes = 5)
        queue.offer(VideoJob.Frame(ByteArray(3)))
        queue.offer(VideoJob.Frame(ByteArray(3)))
        assertEquals(VideoJob.Resync, queue.poll(0))
        assertEquals(3, (queue.poll(0) as VideoJob.Frame).nalus.size)
        queue.offer(VideoJob.Frame(ByteArray(6)))
        assertEquals(VideoJob.Resync, queue.poll(0))
        assertNull(queue.poll(0))
    }

    @Test fun fullOutputMustBeDrainedWhileRetryingTheSameInput() {
        var heldOutputs = 2
        var dequeues = 0
        val submitted = mutableListOf<Int>()
        for (frame in 1..3) {
            val index = VideoInputPump.acquire(
                running = { true },
                drain = { if (heldOutputs > 0) heldOutputs-- },
                dequeue = { dequeues++; if (heldOutputs > 0) -1 else 0 },
            )
            assertEquals(0, index)
            submitted.add(frame)
            heldOutputs = 2
        }
        assertEquals(listOf(1, 2, 3), submitted)
        assertEquals(6, dequeues)
    }

    @Test fun stalledDecoderHasFiniteWaitAndShutdownCancelsImmediately() {
        var time = 0L
        var attempts = 0
        assertEquals(-1, VideoInputPump.acquire(
            running = { true }, drain = {}, dequeue = { attempts++; -1 },
            nanoTime = { time.also { time += 10 } }, timeoutNs = 30,
        ))
        assertEquals(3, attempts)
        assertEquals(-1, VideoInputPump.acquire(running = { false }, drain = { fail() }, dequeue = { fail(); 0 }))
    }

    @Test fun frameAndByteCountersAccuratelyEnforceBudgetsWithoutAllocation() {
        val queue = VideoDecodeQueue(maxFrames = 3, maxBytes = 100)
        queue.offer(VideoJob.Frame(ByteArray(30)))
        queue.offer(VideoJob.Frame(ByteArray(40)))
        // Total: 2 frames, 70 bytes. Third frame of 40 bytes will exceed 100 bytes -> trigger resync.
        queue.offer(VideoJob.Frame(ByteArray(40)))
        assertEquals(VideoJob.Resync, queue.poll(0))
        val remaining = queue.poll(0) as VideoJob.Frame
        assertEquals(40, remaining.nalus.size)
        assertNull(queue.poll(0))
    }

    @Test fun counterNeverDriftsBelowZeroOnDiscardOrPoll() {
        val queue = VideoDecodeQueue(maxFrames = 2, maxBytes = 100)
        queue.offer(VideoJob.Frame(ByteArray(20)))
        queue.discardFrames()
        // Queue is empty, counters must be exactly zero, next frame must succeed normally
        queue.offer(VideoJob.Frame(ByteArray(20)))
        val polled = queue.poll(0) as VideoJob.Frame
        assertEquals(20, polled.nalus.size)
        assertNull(queue.poll(0))
    }

    @Test fun discardDoesNotRecycleAFrameTheDecoderAlreadyOwns() {
        val pool = ByteBufferPool(listOf(ByteBufferPool.Bucket(32, 2)))
        val owned = pool.borrow(8)
        val queue = VideoDecodeQueue()
        queue.offer(VideoJob.Frame(owned.data, length = 8, pooled = owned))
        val polled = queue.poll(0) as VideoJob.Frame
        queue.discardFrames()
        val during = pool.borrow(8)
        assertNotSame(owned.data, during.data)
        polled.release()
        assertSame(owned.data, pool.borrow(8).data)
    }

    @Test fun discardReturnsAFrameThatIsStillQueued() {
        val pool = ByteBufferPool(listOf(ByteBufferPool.Bucket(32, 2)))
        val queued = pool.borrow(8)
        val queue = VideoDecodeQueue()
        queue.offer(VideoJob.Frame(queued.data, length = 8, pooled = queued))
        queue.discardFrames()
        assertNull(queue.poll(0))
        assertSame(queued.data, pool.borrow(8).data)
    }

    @Test fun discardAndPollDoNotShareOneBuffer() {
        val pool = ByteBufferPool(listOf(ByteBufferPool.Bucket(64, 8)))
        val queue = VideoDecodeQueue(maxFrames = 4, maxBytes = 10_000)
        val failures = AtomicInteger()
        val start = CountDownLatch(1)
        val decoder = Thread {
            start.await()
            repeat(300) {
                val job = queue.poll(5) as? VideoJob.Frame
                if (job != null) {
                    val mark = job.nalus[0]
                    repeat(30) {
                        if (job.nalus[0] != mark) failures.incrementAndGet()
                    }
                    job.release()
                }
            }
        }
        decoder.start()
        start.countDown()
        repeat(300) { index ->
            val buf = pool.borrow(16)
            val mark = (index and 0x7f).toByte()
            buf.data[0] = mark
            queue.offer(VideoJob.Frame(buf.data, length = 16, pooled = buf))
            if (index % 2 == 0) queue.discardFrames()
        }
        decoder.join(3_000)
        assertEquals(0, failures.get())
    }

    @Test fun pollDoesNotHoldLockDuringBlockingWait() {
        val queue = VideoDecodeQueue(maxFrames = 10, maxBytes = 1000)
        val thread = Thread {
            val job = queue.poll(500)
            assertNotNull(job)
        }
        thread.start()
        Thread.sleep(50)
        val offerStart = System.currentTimeMillis()
        queue.offer(VideoJob.Frame(ByteArray(10)))
        val offerDuration = System.currentTimeMillis() - offerStart
        assertTrue("offer must not be blocked by poll: duration=$offerDuration", offerDuration < 200)
        thread.join(1000)
    }
}

