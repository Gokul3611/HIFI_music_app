package com.stash.core.media.output

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.native.StashDspNative
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Differential parity tests comparing Kotlin [PcmCodec] + [Quantizer] against
 * the Rust `stash-dsp` implementation via [StashDspNative].
 */
class RustPcmCodecParityTest {

    @Before
    fun loadHostNativeLib() {
        if (!StashDspNative.isLoaded) {
            val libName = System.mapLibraryName("stash_dsp")
            val candidates = listOf(
                File("../../native/target/release/$libName"),
                File("../native/target/release/$libName"),
                File("native/target/release/$libName"),
            )
            candidates.firstOrNull { it.exists() }?.let {
                StashDspNative.loadFromPathForTest(it.absolutePath)
            }
        }
        assumeTrue("Host stash_dsp native library not built; run cargo build --release -p stash-dsp-jni", StashDspNative.isLoaded)
    }

    private fun directBuffer(bytes: Int): ByteBuffer =
        ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())

    @Test
    fun `int16 decode and encode match Kotlin bit-for-bit across full range`() {
        val count = 65_536
        val src = directBuffer(count * 2)
        for (v in Short.MIN_VALUE..Short.MAX_VALUE) src.putShort(v.toShort())
        src.flip()

        val ktFloats = FloatArray(count)
        PcmCodec.decode(src, SampleFormat.INT16, count, 1, ktFloats)

        val rsFloats = FloatArray(count)
        val ok = StashDspNative.pcmDecodeDirect(
            src,
            src.position(),
            src.remaining(),
            SampleFormat.INT16.ordinal,
            count,
            rsFloats,
        )
        assertThat(ok).isTrue()
        assertThat(rsFloats).isEqualTo(ktFloats)

        val ktOut = directBuffer(count * 2)
        val ktQ = Quantizer(SampleFormat.INT16)
        PcmCodec.encode(ktFloats, count, SampleFormat.INT16, ktOut, ktQ)

        val rsOut = directBuffer(count * 2)
        val rsQ = StashDspNative.quantizerCreate(SampleFormat.INT16.ordinal, 0x2545F4914F6CDD1DL)
        assertThat(rsQ).isNotEqualTo(0L)
        try {
            val written = StashDspNative.pcmEncodeDirect(
                rsFloats,
                count,
                SampleFormat.INT16.ordinal,
                rsOut,
                rsOut.position(),
                rsOut.remaining(),
                rsQ,
            )
            assertThat(written).isEqualTo(count * 2)
            rsOut.position(written)

            ktOut.flip()
            rsOut.flip()
            assertThat(rsOut).isEqualTo(ktOut)
            assertThat(StashDspNative.quantizerIsDithering(rsQ)).isEqualTo(ktQ.isDithering)
        } finally {
            StashDspNative.quantizerDestroy(rsQ)
        }
    }

    @Test
    fun `quantizer TPDF dither sequence matches Kotlin bit-for-bit`() {
        val ktQ = Quantizer(SampleFormat.INT16)
        val rsQ = StashDspNative.quantizerCreate(SampleFormat.INT16.ordinal, 0x2545F4914F6CDD1DL)
        assertThat(rsQ).isNotEqualTo(0L)
        try {
            val corpus = FloatArray(6_000) { i ->
                when {
                    i < 1_000 -> (sin(i * 0.05) * 0.8).toFloat()
                    i < 5_200 -> 0f // triggers relock after 4096 samples
                    else -> ((i % 200) - 100) / 32768f
                }
            }
            var differences = 0
            for (sample in corpus) {
                val ktSample = ktQ.quantize(sample)
                val rsSample = StashDspNative.quantizerQuantize(rsQ, sample)
                if (ktSample != rsSample) differences++
            }
            assertThat(differences).isEqualTo(0)
            assertThat(StashDspNative.quantizerIsDithering(rsQ)).isEqualTo(ktQ.isDithering)
        } finally {
            StashDspNative.quantizerDestroy(rsQ)
        }
    }
}
