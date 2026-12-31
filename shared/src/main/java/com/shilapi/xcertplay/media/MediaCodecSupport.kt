package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.airplay.VideoCodec
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Pure byte helpers that convert the CarPlay screen/audio payloads into the
 * records Android MediaCodec and AudioTrack expect. Kept free of Android types
 * so they stay testable on the JVM.
 */
object MediaCodecSupport {
    private val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)

    /** Splits an AVCDecoderConfigurationRecord into raw first SPS and first PPS. */
    fun avcParameterSets(codecData: ByteArray): Pair<ByteArray, ByteArray> {
        if (codecData.size < 7) return emptySet()
        var cursor = 6
        val sps = readParameterSets(codecData, cursor, codecData[5].toInt() and 0x1f)
        cursor += sps.sumOf { it.size + 2 }
        if (cursor >= codecData.size) return emptySet()
        val pps = readParameterSets(codecData, cursor + 1, codecData[cursor].toInt() and 0xff)
        return (sps.firstOrNull() ?: ByteArray(0)) to (pps.firstOrNull() ?: ByteArray(0))
    }

    /**
     * Converts an HEVCDecoderConfigurationRecord (hvcC) into Annex B VPS/SPS/PPS CSD.
     *
     * Android video decoders expect the initialization data as NAL units with start codes,
     * not as the raw ISO-BMFF hvcC record.
     */
    fun hevcCodecSpecificData(codecData: ByteArray): ByteArray {
        if (codecData.size < HEVC_FIXED_RECORD_SIZE || codecData[0].toInt() != 1) {
            return ByteArray(0)
        }

        var cursor = HEVC_ARRAY_COUNT_OFFSET
        val arrayCount = codecData[cursor++].toInt() and 0xff
        val output = ByteArrayOutputStream()
        repeat(arrayCount) {
            if (cursor >= codecData.size) return ByteArray(0)
            cursor += 1 // array_completeness, reserved, and nal_unit_type
            if (cursor + 2 > codecData.size) return ByteArray(0)
            val nalUnitCount = readU16Be(codecData, cursor)
            cursor += 2
            repeat(nalUnitCount) {
                if (cursor + 2 > codecData.size) return ByteArray(0)
                val nalUnitLength = readU16Be(codecData, cursor)
                cursor += 2
                if (cursor + nalUnitLength > codecData.size) return ByteArray(0)
                output.write(START_CODE)
                output.write(codecData, cursor, nalUnitLength)
                cursor += nalUnitLength
            }
        }
        return output.toByteArray()
    }

    /** Converts CarPlay's length-prefixed NAL units into an Annex B byte stream. */
    fun toAnnexB(lengthPrefixed: ByteArray): ByteArray {
        if (lengthPrefixed.size >= 4 &&
            lengthPrefixed[0] == 0.toByte() &&
            lengthPrefixed[1] == 0.toByte() &&
            lengthPrefixed[2] == 0.toByte() &&
            lengthPrefixed[3] == 1.toByte()
        ) {
            return lengthPrefixed
        }

        var inputOffset = 0
        var outputSize = 0
        while (inputOffset + 4 <= lengthPrefixed.size) {
            val length = readU32Be(lengthPrefixed, inputOffset)
            inputOffset += 4
            if (length <= 0 || length > lengthPrefixed.size - inputOffset) return ByteArray(0)
            if (length > Int.MAX_VALUE - outputSize - START_CODE.size) return ByteArray(0)
            outputSize += START_CODE.size + length
            inputOffset += length
        }
        if (outputSize == 0 || inputOffset != lengthPrefixed.size) return ByteArray(0)

        val output = ByteArray(outputSize)
        var offset = 0
        var outputOffset = 0
        while (offset + 4 <= lengthPrefixed.size) {
            val length = readU32Be(lengthPrefixed, offset)
            offset += 4
            if (length <= 0 || offset + length > lengthPrefixed.size) break
            START_CODE.copyInto(output, outputOffset)
            outputOffset += START_CODE.size
            lengthPrefixed.copyInto(output, outputOffset, offset, offset + length)
            outputOffset += length
            offset += length
        }
        return output
    }

    /** Direct zero-allocation write of Annex B stream into a target ByteBuffer. Returns bytes written, or -1 on overflow/malformed. */
    fun writeAnnexB(lengthPrefixed: ByteArray, target: ByteBuffer): Int =
        writeAnnexB(lengthPrefixed, 0, lengthPrefixed.size, target)

    /**
     * Writes [length] bytes at [offset]. A pooled array is larger than the frame,
     * and the tail must not be parsed as another NAL.
     */
    fun writeAnnexB(data: ByteArray, offset: Int, length: Int, target: ByteBuffer): Int {
        if (offset < 0 || length < 0 || offset > data.size || length > data.size - offset) return -1
        val end = offset + length
        if (length >= 4 &&
            data[offset] == 0.toByte() &&
            data[offset + 1] == 0.toByte() &&
            data[offset + 2] == 0.toByte() &&
            data[offset + 3] == 1.toByte()
        ) {
            if (length > target.remaining()) return -1
            target.put(data, offset, length)
            return length
        }

        var inputOffset = offset
        var outputSize = 0
        while (inputOffset + 4 <= end) {
            val nalLength = readU32Be(data, inputOffset)
            inputOffset += 4
            if (nalLength <= 0 || nalLength > end - inputOffset) return -1
            if (nalLength > Int.MAX_VALUE - outputSize - START_CODE.size) return -1
            outputSize += START_CODE.size + nalLength
            inputOffset += nalLength
        }
        if (outputSize == 0 || inputOffset != end) return -1
        if (outputSize > target.remaining()) return -1

        var cursor = offset
        while (cursor + 4 <= end) {
            val nalLength = readU32Be(data, cursor)
            cursor += 4
            target.put(START_CODE)
            target.put(data, cursor, nalLength)
            cursor += nalLength
        }
        return outputSize
    }

    /** IDR (AVC) or IRAP (HEVC) starts an independently decodable reference chain on length-prefixed bytes without intermediate conversion. */
    fun isRandomAccessLengthPrefixed(nalus: ByteArray, codec: VideoCodec, length: Int = nalus.size): Boolean {
        val limit = length.coerceIn(0, nalus.size)
        if (limit >= 4 &&
            nalus[0] == 0.toByte() &&
            nalus[1] == 0.toByte() &&
            nalus[2] == 0.toByte() &&
            nalus[3] == 1.toByte()
        ) {
            return isRandomAccess(nalus, codec, limit)
        }
        var offset = 0
        while (offset + 4 <= limit) {
            val nalLength = readU32Be(nalus, offset)
            offset += 4
            if (nalLength <= 0 || offset + nalLength > limit) break
            val header = nalus[offset].toInt() and 255
            if (codec == VideoCodec.H264 && header and 31 == 5) return true
            if (codec == VideoCodec.H265 && nalLength >= 2 &&
                ((header shr 1) and 63) in 16..21) return true
            offset += nalLength
        }
        return false
    }

    /** IDR (AVC) or IRAP (HEVC) starts an independently decodable reference chain. */
    fun isRandomAccess(annexB: ByteArray, codec: VideoCodec, length: Int = annexB.size): Boolean {
        val limit = length.coerceIn(0, annexB.size)
        var cursor = 0
        while (cursor + 3 < limit) {
            val prefix = when {
                annexB[cursor] != 0.toByte() || annexB[cursor + 1] != 0.toByte() -> 0
                annexB[cursor + 2] == 1.toByte() -> 3
                annexB[cursor + 2] == 0.toByte() && annexB[cursor + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (prefix > 0 && cursor + prefix < limit) {
                val header = annexB[cursor + prefix].toInt() and 255
                if (codec == VideoCodec.H264 && header and 31 == 5) return true
                if (codec == VideoCodec.H265 && cursor + prefix + 1 < limit &&
                    (header shr 1) and 63 in 16..21) return true
                cursor += prefix
            } else cursor++
        }
        return false
    }


    /** Wraps one raw AAC-LC access unit in an MPEG-4 ADTS frame. */
    fun adtsFrame(accessUnit: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val buffer = ByteBuffer.allocate(accessUnit.size + 7)
        val written = writeAdtsFrame(accessUnit, 0, accessUnit.size, sampleRate, channels, buffer)
        if (written <= 0) return ByteArray(0)
        val out = ByteArray(written)
        buffer.flip()
        buffer.get(out)
        return out
    }

    /** Writes a 7-byte ADTS header and the access unit straight into a codec buffer. */
    fun writeAdtsFrame(
        data: ByteArray,
        offset: Int,
        length: Int,
        sampleRate: Int,
        channels: Int,
        target: ByteBuffer,
    ): Int {
        if (offset < 0 || length < 0 || offset > data.size || length > data.size - offset) return -1
        val frequencyIndex = aacFrequencyIndex(sampleRate)
        val channelConfig = channels.coerceIn(1, 7)
        val frameLength = length + 7
        if (frameLength > target.remaining()) return -1
        target.put(0xff.toByte())
        target.put(0xf1.toByte())
        target.put(((1 shl 6) or (frequencyIndex shl 2) or (channelConfig ushr 2)).toByte())
        target.put((((channelConfig and 0x3) shl 6) or (frameLength ushr 11)).toByte())
        target.put(((frameLength ushr 3) and 0xff).toByte())
        target.put((((frameLength and 0x7) shl 5) or 0x1f).toByte())
        target.put(0xfc.toByte())
        target.put(data, offset, length)
        return frameLength
    }

    /** Extracts one RFC 3640 AAC access unit from an RTP payload. */
    fun aacAccessUnit(rtpPayload: ByteArray): ByteArray {
        if (rtpPayload.size < 4) return ByteArray(0)
        val headerBits = readU16Be(rtpPayload, 0)
        if (headerBits < 16 || headerBits % 16 != 0) return ByteArray(0)
        val headerBytes = headerBits / 8
        if (2 + headerBytes > rtpPayload.size) return ByteArray(0)
        val auSize = (readU16Be(rtpPayload, 2) shr 3) and 0x1fff
        val start = 2 + headerBytes
        val end = minOf(start + auSize, rtpPayload.size)
        return if (end <= start) ByteArray(0) else rtpPayload.copyOfRange(start, end)
    }

    /** MPEG-4 sampling frequency index used by both ADTS and AudioSpecificConfig. */
    fun aacFrequencyIndex(sampleRate: Int): Int = when (sampleRate) {
        96_000 -> 0
        88_200 -> 1
        64_000 -> 2
        48_000 -> 3
        44_100 -> 4
        32_000 -> 5
        24_000 -> 6
        22_050 -> 7
        16_000 -> 8
        12_000 -> 9
        11_025 -> 10
        8_000 -> 11
        7_350 -> 12
        else -> 3
    }

    private fun emptySet(): Pair<ByteArray, ByteArray> = ByteArray(0) to ByteArray(0)

    private fun readParameterSets(source: ByteArray, offset: Int, count: Int): List<ByteArray> {
        val sets = ArrayList<ByteArray>(count)
        var cursor = offset
        var index = 0
        while (index < count && cursor + 2 <= source.size) {
            index++
            val length = readU16Be(source, cursor)
            cursor += 2
            if (cursor + length > source.size) break
            sets.add(source.copyOfRange(cursor, cursor + length))
            cursor += length
        }
        return sets
    }

    private fun readU16Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 8) or (source[offset + 1].toInt() and 0xff)

    private fun readU32Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 24) or
            ((source[offset + 1].toInt() and 0xff) shl 16) or
            ((source[offset + 2].toInt() and 0xff) shl 8) or
            (source[offset + 3].toInt() and 0xff)

    private const val HEVC_FIXED_RECORD_SIZE = 23
    private const val HEVC_ARRAY_COUNT_OFFSET = 22
}
