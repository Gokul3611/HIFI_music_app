package com.stash.core.media.native

import java.nio.ByteBuffer

/**
 * JNI bridge to `libstash_dsp.so` (`native/stash-dsp-jni`).
 *
 * All DSP/codec logic lives in the pure-Rust `stash-dsp` crate; this object
 * only declares the `external fun` entry points and checks library load status.
 */
object StashDspNative {
    @Volatile
    var isLoaded: Boolean = try {
        System.loadLibrary("stash_dsp")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }
        private set

    /** Loads a host-compiled shared library (.dll / .so / .dylib) for JVM unit tests. */
    internal fun loadFromPathForTest(absolutePath: String): Boolean {
        if (isLoaded) return true
        return try {
            System.load(absolutePath)
            isLoaded = true
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic external fun version(): Int

    // ── Quantizer & PcmCodec ────────────────────────────────────────────────
    @JvmStatic external fun quantizerCreate(formatOrdinal: Int, seed: Long): Long

    @JvmStatic external fun quantizerDestroy(handle: Long)

    @JvmStatic external fun quantizerReset(handle: Long)

    @JvmStatic external fun quantizerIsDithering(handle: Long): Boolean

    @JvmStatic external fun quantizerQuantize(handle: Long, sample: Float): Int

    @JvmStatic external fun pcmDecodeDirect(
        srcBuf: ByteBuffer,
        srcOffset: Int,
        srcLen: Int,
        formatOrdinal: Int,
        count: Int,
        dst: FloatArray,
    ): Boolean

    @JvmStatic external fun pcmEncodeDirect(
        src: FloatArray,
        count: Int,
        formatOrdinal: Int,
        dstBuf: ByteBuffer,
        dstOffset: Int,
        dstLen: Int,
        quantizerHandle: Long,
    ): Int

    // ── FloatDspChain ───────────────────────────────────────────────────────
    @JvmStatic external fun dspCreate(): Long

    @JvmStatic external fun dspDestroy(handle: Long)

    @JvmStatic external fun dspConfigure(
        handle: Long,
        sampleRate: Int,
        channels: Int,
        preampDb: Float,
        loudnessDb: Float,
    )

    @JvmStatic external fun dspReset(handle: Long, preampDb: Float, loudnessDb: Float)

    @JvmStatic external fun dspIsTailActive(handle: Long): Boolean

    @JvmStatic external fun dspProcess(
        handle: Long,
        samples: FloatArray,
        frames: Int,
        channels: Int,
        eqEnabled: Boolean,
        preampDb: Float,
        eqGains: FloatArray,
        bassDb: Float,
        loudnessDb: Float,
        tuningEngaged: Boolean,
    )

    // ── ESP32 Wi-Fi DAC PCM Packer & Full Rust Socket Engine ────────────────
    @JvmStatic external fun esp32PackPcmDirect(
        srcBuf: ByteBuffer,
        srcOffset: Int,
        srcLen: Int,
        formatOrdinal: Int,
        outBytes: ByteArray,
        targetGain: Float,
        smoothedGain: Float,
        unityGain: Boolean,
    ): Long

    @JvmStatic external fun esp32NetCreate(): Long

    @JvmStatic external fun esp32NetDestroy(handle: Long)

    @JvmStatic external fun esp32NetConnect(handle: Long, host: String, port: Int): String?

    @JvmStatic external fun esp32NetDisconnect(handle: Long)

    @JvmStatic external fun esp32NetIsConnected(handle: Long): Boolean

    @JvmStatic external fun esp32NetHasCapacity(handle: Long): Boolean

    @JvmStatic external fun esp32NetClearPending(handle: Long)

    @JvmStatic external fun esp32NetWritePcmDirect(
        handle: Long,
        srcBuf: ByteBuffer,
        srcOffset: Int,
        srcLen: Int,
        formatOrdinal: Int,
        sampleRateHz: Int,
        targetGain: Float,
        smoothedGain: Float,
        unityGain: Boolean,
    ): Long

    // ── Local HTTP Cast Streamer ────────────────────────────────────────────
    @JvmStatic external fun castHttpStart(bindIp: String, token: String): Long

    @JvmStatic external fun castHttpStop(handle: Long)

    @JvmStatic external fun castHttpPort(handle: Long): Int

    @JvmStatic external fun castHttpRegisterFile(handle: Long, key: String, path: String, mime: String): Boolean
}
