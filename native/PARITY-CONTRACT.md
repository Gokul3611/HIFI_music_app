# Parity Contract: Stash Core Audio/DSP Port to Rust

## 1. End State & Seam
- **End State:** **B — Rust core with permanent JNI binding** (`native/stash-dsp` + `native/stash-dsp-jni` compiled to `libstash_dsp.so`).
- **Seam:**
  1. `PcmCodec` (`decode`, `encode`) & `Quantizer` (`quantize`, `reset`, `isDithering`) in `:core:media`.
  2. `FloatDspChain` (`GainRamp`, `BiquadBank`, `SoftLimiter`) in `:core:media` (next leaf).
  3. `Esp32SocketStreamer.writePcm` in `:core:media` (final leaf).

## 2. Unit of Parity
- **For `PcmCodec` & `Quantizer`:**
  - `decode(src_bytes, format, frames, channels) -> Vec<f32>`
  - `encode(src_f32, count, format, quantizer) -> Vec<u8>`
  - `Quantizer::quantize(f32) -> i32`
- **For `FloatDspChain`:**
  - `process(samples: &mut [f32], frames: usize)` given identical `EqState`, `LoudnessState`, sample rate, and channel count.

## 3. Acceptable vs Unacceptable Differences
- **Unacceptable (must be 0 differences / bit-exact):**
  - `INT16 -> FLOAT -> INT16` round-trip.
  - `INT24 -> FLOAT -> INT24` round-trip (including 24-bit sign extension).
  - `INT16 -> INT24 / INT32` zero-padding.
  - `FLOAT -> FLOAT` verbatim copy (including overs `|x| > 1.0`).
  - Integer clamping at `[min, max]` (no wraparound).
  - `Quantizer` TPDF dither state (`isDithering`, `RELOCK_SAMPLES = 4096`, `xorshift64*` sequence with seed `0x2545F4914F6CDD1D`).
- **Acceptable (within documented tolerance):**
  - `f64` biquad / `tanh` soft-limiter transcendental rounding differences: `< 1e-6` per sample.
  - `decode` does not advance the caller's input cursor; `encode` advances the output buffer position by `count * bytes_per_sample`.

## 4. What Is Deliberately Not Ported
- Kotlin `ByteBuffer` view wrappers (`asShortBuffer`, `asIntBuffer`, `asFloatBuffer`) — Rust operates directly on raw `&[u8]` / `&mut [u8]` little-endian/native-endian slices.
- `SignalsmithPitchStage` C++ (`src/main/cpp/stash_tuning_jni.cpp`) stays in C++ for now.

## 5. Verification
- Host: `cargo test --manifest-path native/Cargo.toml --all-targets --all-features`
- Differential: JVM unit test running both Kotlin and Rust implementations on the same corpus and reporting `inputs_compared` and `differences` (must be `0` for `PcmCodec` + `Quantizer`).
