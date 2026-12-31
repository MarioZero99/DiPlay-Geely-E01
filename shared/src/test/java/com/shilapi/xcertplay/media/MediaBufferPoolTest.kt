package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaBufferPoolTest {
    @Test fun releaseTwiceReturnsTheArrayOnlyOnce() {
        val pool = ByteBufferPool(listOf(ByteBufferPool.Bucket(32, 2)))
        val first = pool.borrow(8)
        val data = first.data
        first.release()
        first.release()
        val again = pool.borrow(8)
        val third = pool.borrow(8)
        assertSame(data, again.data)
        assertNotSame(data, third.data)
        again.release()
        third.release()
    }

    @Test fun discardedAndRejectedVideoFramesReturnToThePool() {
        val pool = ByteBufferPool(listOf(ByteBufferPool.Bucket(16, 4)))
        val queue = VideoDecodeQueue(maxFrames = 1, maxBytes = 8)
        val keptAside = pool.borrow(4)
        keptAside.data[0] = 9
        queue.offer(VideoJob.Frame(keptAside.data, length = 4, pooled = keptAside))
        val overflow = pool.borrow(4)
        overflow.data[0] = 8
        queue.offer(VideoJob.Frame(overflow.data, length = 4, pooled = overflow))
        val recycled = pool.borrow(4)
        assertSame(keptAside.data, recycled.data)
        assertEquals(9.toByte(), recycled.data[0])
        val rejected = pool.borrow(4)
        queue.offer(VideoJob.Frame(rejected.data, length = 20, pooled = rejected))
        val returned = generateSequence { pool.borrow(4).data }.take(3).toList()
        assertTrue(returned.any { it === rejected.data })
        while (true) {
            val job = queue.poll(0) ?: break
            if (job is VideoJob.Frame) job.release()
        }
        recycled.release()
    }

    @Test fun audioSubmitBeforeStartReleasesThePacket() {
        val pool = ByteBufferPool(listOf(ByteBufferPool.Bucket(64, 2)))
        val packet = pool.borrow(24)
        packet.length = 24
        val renderer = AudioRenderer(
            format = AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96),
            advancedAudioChannelMapping = false,
            navigationStreamType = 3,
            mediaBufferMillis = 40,
            isWireless = false,
            report = {},
        )
        renderer.submit(packet, 0)
        val again = pool.borrow(24)
        assertSame(packet.data, again.data)
        again.release()
        renderer.close()
    }

    @Test fun referenceChainUsesOnlyTheLivePrefix() {
        val chain = VideoReferenceChain()
        val bytes = byteArrayOf(0, 0, 0, 2, 0x41, 1, 0, 0, 0, 2, 0x65, 1)
        assertTrue(!chain.accepts(bytes, VideoCodec.H264, 6))
        assertTrue(chain.accepts(bytes, VideoCodec.H264, bytes.size))
    }
}
