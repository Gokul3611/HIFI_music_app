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
}
