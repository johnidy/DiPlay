package com.shihab.diplay.tv

import android.util.Log
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.MediaCodecSupport
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Eliminates multi-second UI lag on hardware H.264 decoders (such as HiSilicon Hi3751
 * `OMX.hisi.video.decoder.avc` + VPSS 5-field deinterlace) that hold 4-5 decoded frames in an
 * internal display queue even when `max_num_reorder_frames = 0`.
 *
 * Because CarPlay only transmits H.264 frames while the screen is changing (0 fps when idle),
 * the final 3-5 frames of a D-pad focus change otherwise remain trapped inside the decoder until
 * a later clock tick or keypress arrives seconds later.
 *
 * After the stream goes idle for [IDLE_FLUSH_DELAY_MS], this wrapper feeds a short burst of
 * H.264-spec-compliant non-reference (`nal_ref_idc = 0`) all-skip P-slices (via a companion
 * CAVLC PPS referencing the same SPS). Because `nal_ref_idc == 0`, these ~11-byte frames never
 * modify the decoder's reference picture list or `PrevRefFrameNum`, decode to an exact copy of
 * the latest real frame, and flush all trapped real frames onto the TV display immediately.
 */
internal class H264IdleFlushSink(
    private val delegate: AndroidMediaSink,
    private val mainScreenType: Int = 110,
) : MediaSink by delegate, Closeable {

    private data class SpsParams(
        val spsId: Int,
        val flushPpsId: Int,
        val log2MaxFrameNum: Int,
        val pocType: Int,
        val log2MaxPocLsb: Int,
        val totalMacroblocks: Int,
        val flushPpsAnnexB: ByteArray,
    )

    private val lock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "tv-h264-flush").apply { isDaemon = true }
    }

    private var closed = false
    private var isH264 = true
    private var params: SpsParams? = null
    private var hasValidRefFrame = false
    private var lastRefFrameNum = 0
    private var lastPocLsb = 0
    private var generation = 0L
    private var pendingFlush: ScheduledFuture<*>? = null

    override fun onVideoCodec(type: Int, codec: VideoCodec) {
        if (type == mainScreenType) {
            synchronized(lock) {
                isH264 = codec == VideoCodec.H264
                if (!isH264) {
                    params = null
                    hasValidRefFrame = false
                    cancelFlushLocked()
                }
            }
        }
        delegate.onVideoCodec(type, codec)
    }

    override fun onVideoConfig(type: Int, codecData: ByteArray) {
        if (type == mainScreenType) {
            synchronized(lock) {
                cancelFlushLocked()
                hasValidRefFrame = false
                params = if (isH264) parseAvcConfig(codecData) else null
                params?.let {
                    Log.i(
                        TAG,
                        "H264 idle-flush armed: spsId=${it.spsId} flushPpsId=${it.flushPpsId} " +
                            "log2Fn=${it.log2MaxFrameNum} pocType=${it.pocType} log2Poc=${it.log2MaxPocLsb} " +
                            "mbs=${it.totalMacroblocks}",
                    )
                }
            }
        }
        delegate.onVideoConfig(type, codecData)
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
        onVideoFrame(type, naluBytes, 0L, 0L)
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
        if (type != mainScreenType) {
            delegate.onVideoFrame(type, naluBytes, senderNanos, arrivalNanos)
            return
        }
        synchronized(lock) {
            if (closed) return
            cancelFlushLocked()
            val p = params
            if (p != null) {
                updateSliceStateLocked(p, naluBytes)
            }
            delegate.onVideoFrame(type, naluBytes, senderNanos, arrivalNanos)
            if (p != null && hasValidRefFrame) {
                val expectedGen = ++generation
                pendingFlush = scheduler.schedule(
                    { flushTrappedFrames(expectedGen) },
                    IDLE_FLUSH_DELAY_MS,
                    TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    override fun onScreenStreamActive(type: Int, active: Boolean) {
        if (type == mainScreenType && !active) {
            synchronized(lock) {
                cancelFlushLocked()
                hasValidRefFrame = false
            }
        }
        delegate.onScreenStreamActive(type, active)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            cancelFlushLocked()
        }
        scheduler.shutdownNow()
    }

    private fun cancelFlushLocked() {
        generation++
        pendingFlush?.cancel(false)
        pendingFlush = null
    }

    private fun flushTrappedFrames(expectedGen: Long) {
        synchronized(lock) {
            if (closed || generation != expectedGen) return
            val p = params ?: return
            if (!hasValidRefFrame) return
            val counters = delegate.liveVideoCounters()
            val held = if (counters != null) {
                (counters.received - counters.rendered).coerceIn(0L, MAX_FLUSH_FRAMES.toLong()).toInt()
            } else {
                DEFAULT_FLUSH_FRAMES
            }
            val count = if (held > 0) held else return
            val nextFrameNum = (lastRefFrameNum + 1) and ((1 shl p.log2MaxFrameNum) - 1)
            val skipSlice = buildNonRefPSkipAnnexB(
                ppsId = p.flushPpsId,
                frameNum = nextFrameNum,
                log2MaxFrameNum = p.log2MaxFrameNum,
                pocType = p.pocType,
                pocLsb = lastPocLsb,
                log2MaxPocLsb = p.log2MaxPocLsb,
                totalMacroblocks = p.totalMacroblocks,
            )
            // Prepend the companion CAVLC PPS on the first flush frame so decoder reconfigurations
            // never lose it; subsequent flush frames in the same burst reuse it directly.
            val firstPacket = p.flushPpsAnnexB + skipSlice
            for (i in 0 until count) {
                val packet = if (i == 0) firstPacket else skipSlice
                delegate.onVideoFrame(mainScreenType, packet, 0L, 0L)
            }
        }
    }

    private fun updateSliceStateLocked(p: SpsParams, annexB: ByteArray) {
        var offset = 0
        while (offset + 4 < annexB.size) {
            val startLen = startCodeLength(annexB, offset)
            if (startLen == 0) {
                offset++
                continue
            }
            val nalStart = offset + startLen
            var nalEnd = nalStart
            while (nalEnd + 3 < annexB.size && startCodeLength(annexB, nalEnd) == 0) {
                nalEnd++
            }
            if (nalEnd + 3 >= annexB.size) nalEnd = annexB.size
            if (nalStart < nalEnd) {
                val header = annexB[nalStart].toInt() and 0xff
                val nalType = header and 0x1f
                if (nalType == 1 || nalType == 5) {
                    val nalRefIdc = (header ushr 5) and 0x03
                    val sliceBytes = minOf(nalEnd - nalStart, MAX_SLICE_HEADER_SCAN_BYTES)
                    runCatching {
                        val br = BitReader(stripEmulationPrevention(annexB, nalStart + 1, sliceBytes - 1))
                        br.ue() // first_mb_in_slice
                        br.ue() // slice_type
                        br.ue() // pic_parameter_set_id
                        val frameNum = br.u(p.log2MaxFrameNum)
                        if (nalType == 5) {
                            br.ue() // idr_pic_id
                        }
                        val pocLsb = if (p.pocType == 0) br.u(p.log2MaxPocLsb) else 0
                        if (nalRefIdc != 0) {
                            lastRefFrameNum = frameNum
                            hasValidRefFrame = true
                        }
                        lastPocLsb = pocLsb
                    }
                    return
                }
            }
            offset = nalEnd
        }
    }

    private fun parseAvcConfig(codecData: ByteArray): SpsParams? = runCatching {
        val (sps, pps) = MediaCodecSupport.avcParameterSets(codecData)
        if (sps.size < 4 || pps.isEmpty()) return null
        val br = BitReader(stripEmulationPrevention(sps, 1, sps.size - 1))
        val profileIdc = br.u(8)
        br.u(8) // constraint_set flags
        br.u(8) // level_idc
        val spsId = br.ue()
        if (profileIdc in HIGH_PROFILES) {
            val chromaFormatIdc = br.ue()
            if (chromaFormatIdc == 3) br.u(1) // separate_colour_plane_flag
            br.ue() // bit_depth_luma_minus8
            br.ue() // bit_depth_chroma_minus8
            br.u(1) // qpprime_y_zero_transform_bypass_flag
            val seqScalingMatrixPresent = br.u(1)
            if (seqScalingMatrixPresent == 1) {
                val listCount = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until listCount) {
                    if (br.u(1) == 1) {
                        skipScalingList(br, if (i < 6) 16 else 64)
                    }
                }
            }
        }
        val log2MaxFrameNum = br.ue() + 4
        val pocType = br.ue()
        var log2MaxPocLsb = 0
        when (pocType) {
            0 -> log2MaxPocLsb = br.ue() + 4
            1 -> {
                br.u(1) // delta_pic_order_always_zero_flag
                br.se() // offset_for_non_ref_pic
                br.se() // offset_for_top_to_bottom_field
                val numRefFramesInPocCycle = br.ue()
                repeat(numRefFramesInPocCycle) { br.se() }
            }
            2 -> Unit
            else -> return null
        }
        br.ue() // max_num_ref_frames
        br.u(1) // gaps_in_frame_num_value_allowed_flag
        val widthMbs = br.ue() + 1
        val heightMapUnits = br.ue() + 1
        val frameMbsOnly = br.u(1)
        if (frameMbsOnly != 1) return null // Interlaced streams are not supported for P-skip flush.
        val totalMbs = widthMbs * heightMapUnits
        if (totalMbs <= 0 || log2MaxFrameNum !in 4..16) return null
        if (pocType == 0 && log2MaxPocLsb !in 4..16) return null

        val ppsBr = BitReader(stripEmulationPrevention(pps, 1, pps.size - 1))
        val origPpsId = ppsBr.ue()
        val flushPpsId = if (origPpsId == 0) 1 else 0
        val flushPpsAnnexB = buildCavlcPpsAnnexB(flushPpsId, spsId)
        SpsParams(
            spsId = spsId,
            flushPpsId = flushPpsId,
            log2MaxFrameNum = log2MaxFrameNum,
            pocType = pocType,
            log2MaxPocLsb = log2MaxPocLsb,
            totalMacroblocks = totalMbs,
            flushPpsAnnexB = flushPpsAnnexB,
        )
    }.onFailure {
        Log.w(TAG, "Failed to parse H.264 SPS/PPS for idle-flush; flush disabled", it)
    }.getOrNull()

    private fun skipScalingList(br: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (i in 0 until size) {
            if (nextScale != 0) {
                val delta = br.se()
                nextScale = (lastScale + delta + 256) and 0xff
            }
            if (nextScale != 0) lastScale = nextScale
        }
    }

    private fun buildCavlcPpsAnnexB(ppsId: Int, spsId: Int): ByteArray {
        val bw = BitWriter()
        bw.ue(ppsId) // pic_parameter_set_id
        bw.ue(spsId) // seq_parameter_set_id
        bw.u(0, 1) // entropy_coding_mode_flag = 0 (CAVLC)
        bw.u(0, 1) // bottom_field_pic_order_in_frame_present_flag = 0
        bw.ue(0) // num_slice_groups_minus1
        bw.ue(0) // num_ref_idx_l0_default_active_minus1
        bw.ue(0) // num_ref_idx_l1_default_active_minus1
        bw.u(0, 1) // weighted_pred_flag = 0
        bw.u(0, 2) // weighted_bipred_idc = 0
        bw.se(0) // pic_init_qp_minus26
        bw.se(0) // pic_init_qs_minus26
        bw.se(0) // chroma_qp_index_offset
        bw.u(0, 1) // deblocking_filter_control_present_flag = 0
        bw.u(0, 1) // constrained_intra_pred_flag = 0
        bw.u(0, 1) // redundant_pic_cnt_present_flag = 0
        return byteArrayOf(0, 0, 0, 1, 0x68) + bw.toEscapedRbsp()
    }

    private fun buildNonRefPSkipAnnexB(
        ppsId: Int,
        frameNum: Int,
        log2MaxFrameNum: Int,
        pocType: Int,
        pocLsb: Int,
        log2MaxPocLsb: Int,
        totalMacroblocks: Int,
    ): ByteArray {
        val bw = BitWriter()
        bw.ue(0) // first_mb_in_slice
        bw.ue(5) // slice_type = 5 (P slice, all slices P)
        bw.ue(ppsId) // pic_parameter_set_id (our CAVLC PPS)
        bw.u(frameNum, log2MaxFrameNum)
        if (pocType == 0) {
            bw.u(pocLsb, log2MaxPocLsb)
        }
        bw.u(0, 1) // num_ref_idx_active_override_flag = 0
        bw.u(0, 1) // ref_pic_list_modification_flag_l0 = 0
        bw.se(0) // slice_qp_delta = 0
        bw.ue(totalMacroblocks) // mb_skip_run = entire picture skipped (exact copy of RefPicList0[0])
        // NAL header 0x01: nal_ref_idc = 0 (non-reference), nal_unit_type = 1 (coded slice of non-IDR picture)
        return byteArrayOf(0, 0, 0, 1, 0x01) + bw.toEscapedRbsp()
    }

    private fun startCodeLength(data: ByteArray, offset: Int): Int = when {
        offset + 4 <= data.size &&
            data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
            data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte() -> 4
        offset + 3 <= data.size &&
            data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
            data[offset + 2] == 1.toByte() -> 3
        else -> 0
    }

    private fun stripEmulationPrevention(src: ByteArray, offset: Int, length: Int): ByteArray {
        val end = minOf(src.size, offset + length)
        val out = ByteArrayOutputStream(length)
        var i = offset
        while (i < end) {
            if (i + 2 < end && src[i] == 0.toByte() && src[i + 1] == 0.toByte() && src[i + 2] == 3.toByte()) {
                out.write(0)
                out.write(0)
                i += 3
            } else {
                out.write(src[i].toInt() and 0xff)
                i++
            }
        }
        return out.toByteArray()
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos = 0

        fun u(bits: Int): Int {
            var value = 0
            for (i in 0 until bits) {
                val byteIndex = bitPos ushr 3
                val bitIndex = 7 - (bitPos and 7)
                value = (value shl 1) or ((data[byteIndex].toInt() ushr bitIndex) and 1)
                bitPos++
            }
            return value
        }

        fun ue(): Int {
            var leadingZeros = 0
            while (u(1) == 0) leadingZeros++
            return if (leadingZeros == 0) 0 else ((1 shl leadingZeros) - 1 + u(leadingZeros))
        }

        fun se(): Int {
            val codeNum = ue()
            return if ((codeNum and 1) != 0) (codeNum + 1) ushr 1 else -(codeNum ushr 1)
        }
    }

    private class BitWriter {
        private val bits = ArrayList<Int>(64)

        fun u(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                bits.add((value ushr i) and 1)
            }
        }

        fun ue(value: Int) {
            val v = value + 1
            val bitLen = 32 - Integer.numberOfLeadingZeros(v)
            repeat(bitLen - 1) { bits.add(0) }
            u(v, bitLen)
        }

        fun se(value: Int) {
            ue(if (value > 0) 2 * value - 1 else -2 * value)
        }

        fun toEscapedRbsp(): ByteArray {
            bits.add(1) // rbsp_stop_one_bit
            while ((bits.size and 7) != 0) bits.add(0)
            val raw = ByteArray(bits.size ushr 3)
            for (i in raw.indices) {
                var b = 0
                for (j in 0 until 8) {
                    b = (b shl 1) or bits[(i shl 3) + j]
                }
                raw[i] = b.toByte()
            }
            val escaped = ByteArrayOutputStream(raw.size + 4)
            var zeros = 0
            for (byte in raw) {
                val unsigned = byte.toInt() and 0xff
                if (zeros >= 2 && unsigned <= 3) {
                    escaped.write(3)
                    zeros = 0
                }
                escaped.write(unsigned)
                zeros = if (unsigned == 0) zeros + 1 else 0
            }
            return escaped.toByteArray()
        }
    }

    private companion object {
        const val TAG = "DiPlayTV"
        const val IDLE_FLUSH_DELAY_MS = 50L
        const val DEFAULT_FLUSH_FRAMES = 5
        const val MAX_FLUSH_FRAMES = 6
        const val MAX_SLICE_HEADER_SCAN_BYTES = 24
        val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
    }
}
