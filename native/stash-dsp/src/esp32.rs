//! High-precision 32-bit little-endian PCM DSP & packer for ESP32 Wi-Fi DAC streaming.
//!
//! Pipeline:
//!   1. Exact power-of-two decode (`2^15`, `2^23`, `2^31`) so 16/24-bit sources
//!      decoded to `f32` round-trip bit-for-bit.
//!   2. Frame-locked, sample-rate-aware exponential gain smoother (identical gain
//!      for L/R, zero chunk-end snapping).
//!   3. Zero-alteration bypass when `|x| <= 1.0`; C^1 rational soft-knee headroom
//!      guard above `0.96` only when block peak exceeds `1.0`.
//!   4. On-grid-aware 24-bit TPDF dither + gentle 1st-order error-feedback noise
//!      shaping (`c = 0.5`) for off-grid float or attenuated audio, relocking off
//!      after 4096 consecutive on-grid frames for bit-perfect pass-through.

use crate::pcm::SampleFormat;

const INV_2_15_D: f64 = 1.0 / 32_768.0;
const INV_2_23_D: f64 = 1.0 / 8_388_608.0;
const INV_2_31_D: f64 = 1.0 / 2_147_483_648.0;
const SCALE_24: f64 = 8_388_608.0;
const MAX_24: f64 = 8_388_607.0;
const MIN_24: f64 = -8_388_608.0;
const SOFT_KNEE_THRESHOLD: f64 = 0.96;
const GAIN_TAU_SECONDS: f64 = 0.010;
const RELOCK_SAMPLES: u32 = 4096 * 2;

/// Persistent per-stream DSP state for ESP32 Wi-Fi streaming.
#[derive(Debug, Clone)]
pub struct Esp32DspState {
    rng: u64,
    err: [f64; 2],
    dithering: bool,
    exact_run: u32,
}

impl Default for Esp32DspState {
    fn default() -> Self {
        Self::new(0x2545_F491_4F6C_DD1D)
    }
}

impl Esp32DspState {
    pub fn new(seed: u64) -> Self {
        Self {
            rng: if seed == 0 { 1 } else { seed },
            err: [0.0; 2],
            dithering: false,
            exact_run: 0,
        }
    }

    pub fn reset(&mut self) {
        self.err = [0.0; 2];
        self.dithering = false;
        self.exact_run = 0;
    }

    #[inline]
    fn uniform(&mut self) -> f64 {
        let mut x = self.rng;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.rng = x;
        let bits = x.wrapping_mul(0x2545_F491_4F6C_DD1D) >> 11;
        (bits as f64) * (1.0 / ((1u64 << 53) as f64))
    }

    #[inline]
    fn tpdf(&mut self) -> f64 {
        self.uniform() + self.uniform() - 1.0
    }

    #[inline]
    fn quantize_24_to_i32(&mut self, x: f64, ch: usize) -> i32 {
        let v = x * SCALE_24;
        let on_grid = v.is_finite() && (v - v.floor()) == 0.0;
        if on_grid {
            if !self.dithering {
                return (v.clamp(MIN_24, MAX_24) as i32) << 8;
            }
            self.exact_run += 1;
            if self.exact_run >= RELOCK_SAMPLES {
                self.dithering = false;
                self.exact_run = 0;
                self.err = [0.0; 2];
                return (v.clamp(MIN_24, MAX_24) as i32) << 8;
            }
        } else {
            self.dithering = true;
            self.exact_run = 0;
        }

        let v_shaped = v + 0.5 * self.err[ch];
        let dither = self.tpdf();
        let q = (v_shaped + dither).round();
        self.err[ch] = (v_shaped - q).clamp(-1.0, 1.0);
        (q.clamp(MIN_24, MAX_24) as i32) << 8
    }
}

#[inline]
fn soft_knee(x: f64) -> f64 {
    let ax = x.abs();
    if ax <= SOFT_KNEE_THRESHOLD {
        x
    } else {
        let headroom = 1.0 - SOFT_KNEE_THRESHOLD;
        let over = ax - SOFT_KNEE_THRESHOLD;
        let shaped = SOFT_KNEE_THRESHOLD + headroom * (over / (headroom + over));
        x.signum() * shaped
    }
}

#[inline]
fn sanitize_float(s: f32) -> f64 {
    if !s.is_finite() || s.abs() < 1e-30 {
        0.0
    } else {
        s as f64
    }
}

/// Packs `src` in `format` into 32-bit signed little-endian PCM in `dst` using
/// a temporary DSP state (stateless convenience wrapper).
pub fn pack_int32_le(
    src: &[u8],
    format: SampleFormat,
    dst: &mut [u8],
    target_gain: f32,
    smoothed_gain: f32,
    unity_gain: bool,
) -> (usize, f32) {
    let mut state = Esp32DspState::default();
    pack_int32_le_with_state(
        src,
        format,
        48_000,
        dst,
        target_gain,
        smoothed_gain,
        unity_gain,
        &mut state,
    )
}

/// Packs `src` in `format` into 32-bit signed little-endian PCM in `dst` with
/// persistent `Esp32DspState`, sample-rate-aware stereo-locked gain ramping,
/// soft-knee overshoot protection, and on-grid-aware 24-bit noise-shaped TPDF dither.
#[allow(clippy::too_many_arguments)]
pub fn pack_int32_le_with_state(
    src: &[u8],
    format: SampleFormat,
    sample_rate_hz: u32,
    dst: &mut [u8],
    target_gain: f32,
    smoothed_gain: f32,
    unity_gain: bool,
    state: &mut Esp32DspState,
) -> (usize, f32) {
    let bps = format.bytes_per_sample();
    let frame_bytes = bps * 2; // stereo
    let frame_count = src.len() / frame_bytes;
    let sample_count = frame_count * 2;
    let byte_count = sample_count * 4;
    if byte_count == 0 || dst.len() < byte_count {
        return (0, smoothed_gain);
    }

    let in_bytes = &src[..frame_count * frame_bytes];
    let (out_chunks, _) = dst[..byte_count].as_chunks_mut::<4>();

    let sr = sample_rate_hz.max(8_000) as f64;
    let alpha = 1.0 - (-1.0 / (sr * GAIN_TAU_SECONDS)).exp();
    let target = (target_gain as f64).clamp(0.0, 1.0);
    let mut g = (smoothed_gain as f64).clamp(0.0, 1.0);

    match format {
        SampleFormat::Int32 => {
            if unity_gain {
                dst[..byte_count].copy_from_slice(in_bytes);
                return (byte_count, 1.0);
            }
            let (in_chunks, _) = in_bytes.as_chunks::<4>();
            for f in 0..frame_count {
                g += (target - g) * alpha;
                if (target - g).abs() < 1e-6 {
                    g = target;
                }
                for ch in 0..2 {
                    let idx = f * 2 + ch;
                    let raw = i32::from_le_bytes(in_chunks[idx]);
                    let x = (raw as f64) * INV_2_31_D * g;
                    let v = state.quantize_24_to_i32(x, ch);
                    out_chunks[idx] = v.to_le_bytes();
                }
            }
        }
        SampleFormat::Float => {
            let (in_chunks, _) = in_bytes.as_chunks::<4>();
            // Check if any sample exceeds [-1.0, 1.0] after gain; bypass soft-knee if clean.
            let max_gain = if unity_gain { 1.0 } else { g.max(target) };
            let needs_knee = in_chunks
                .iter()
                .any(|&c| (sanitize_float(f32::from_ne_bytes(c)) * max_gain).abs() > 1.0);

            for f in 0..frame_count {
                let gain = if unity_gain {
                    1.0
                } else {
                    g += (target - g) * alpha;
                    if (target - g).abs() < 1e-6 {
                        g = target;
                    }
                    g
                };
                for ch in 0..2 {
                    let idx = f * 2 + ch;
                    let mut x = sanitize_float(f32::from_ne_bytes(in_chunks[idx])) * gain;
                    if needs_knee {
                        x = soft_knee(x);
                    }
                    let v = state.quantize_24_to_i32(x, ch);
                    out_chunks[idx] = v.to_le_bytes();
                }
            }
        }
        SampleFormat::Int24 => {
            let (in_chunks, _) = in_bytes.as_chunks::<3>();
            if unity_gain {
                for (out, &chunk) in out_chunks.iter_mut().zip(in_chunks) {
                    out[0] = 0;
                    out[1] = chunk[0];
                    out[2] = chunk[1];
                    out[3] = chunk[2];
                }
                return (byte_count, 1.0);
            }
            for f in 0..frame_count {
                g += (target - g) * alpha;
                if (target - g).abs() < 1e-6 {
                    g = target;
                }
                for ch in 0..2 {
                    let idx = f * 2 + ch;
                    let chunk = in_chunks[idx];
                    let raw = (chunk[0] as i32)
                        | ((chunk[1] as i32) << 8)
                        | (((chunk[2] as i8) as i32) << 16);
                    let x = (raw as f64) * INV_2_23_D * g;
                    let v = state.quantize_24_to_i32(x, ch);
                    out_chunks[idx] = v.to_le_bytes();
                }
            }
        }
        SampleFormat::Int16 => {
            let (in_chunks, _) = in_bytes.as_chunks::<2>();
            if unity_gain {
                for (out, &chunk) in out_chunks.iter_mut().zip(in_chunks) {
                    let raw = (i16::from_ne_bytes(chunk) as i32) << 16;
                    *out = raw.to_le_bytes();
                }
                return (byte_count, 1.0);
            }
            for f in 0..frame_count {
                g += (target - g) * alpha;
                if (target - g).abs() < 1e-6 {
                    g = target;
                }
                for ch in 0..2 {
                    let idx = f * 2 + ch;
                    let raw = i16::from_ne_bytes(in_chunks[idx]) as f64;
                    let x = raw * INV_2_15_D * g;
                    let v = state.quantize_24_to_i32(x, ch);
                    out_chunks[idx] = v.to_le_bytes();
                }
            }
        }
    }

    (byte_count, if unity_gain { 1.0 } else { g as f32 })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn int16_unity_packs_into_upper_16_bits() {
        let s1: i16 = 0x1234;
        let s2: i16 = -0x0100;
        let mut src = Vec::new();
        src.extend_from_slice(&s1.to_ne_bytes());
        src.extend_from_slice(&s2.to_ne_bytes());

        let mut dst = [0u8; 8];
        let (written, gain) = pack_int32_le(&src, SampleFormat::Int16, &mut dst, 1.0, 1.0, true);
        assert_eq!(written, 8);
        assert_eq!(gain, 1.0);
        assert_eq!(i32::from_le_bytes(dst[0..4].try_into().unwrap()), 0x1234_0000);
        assert_eq!(i32::from_le_bytes(dst[4..8].try_into().unwrap()), (-0x0100_i32) << 16);
    }

    #[test]
    fn float_from_int24_is_bit_exact_at_unity() {
        let samples_24 = [-8_388_608_i32, -1, 0, 1, 123_456, 8_388_607];
        let mut src = Vec::new();
        for &s in &samples_24 {
            let f = (s as f32) / 8_388_608.0;
            src.extend_from_slice(&f.to_ne_bytes());
        }
        let mut dst = vec![0u8; samples_24.len() * 4];
        let mut state = Esp32DspState::default();
        let (written, _) = pack_int32_le_with_state(
            &src,
            SampleFormat::Float,
            48_000,
            &mut dst,
            1.0,
            1.0,
            true,
            &mut state,
        );
        assert_eq!(written, dst.len());
        assert!(!state.dithering);
        for (i, &expected_24) in samples_24.iter().enumerate() {
            let got = i32::from_le_bytes(dst[i * 4..i * 4 + 4].try_into().unwrap());
            assert_eq!(got, expected_24 << 8, "sample {i} mismatch");
        }
    }

    #[test]
    fn gain_smoother_locks_stereo_channels_and_does_not_snap() {
        let s: i16 = 16384;
        let mut src = Vec::new();
        for _ in 0..16 {
            src.extend_from_slice(&s.to_ne_bytes());
            src.extend_from_slice(&s.to_ne_bytes());
        }
        let mut dst = vec![0u8; 16 * 8];
        let mut state = Esp32DspState::default();
        let (_, new_gain) = pack_int32_le_with_state(
            &src,
            SampleFormat::Int16,
            48_000,
            &mut dst,
            0.25,
            1.0,
            false,
            &mut state,
        );
        // Should smoothly ramp toward 0.25 without snapping in 16 frames
        assert!(new_gain < 1.0 && new_gain > 0.5, "got new_gain={new_gain}");
    }

    #[test]
    fn soft_knee_prevents_hard_clipping_on_overshoot() {
        let mut src = Vec::new();
        // +3 dBFS overshoot (~1.414)
        for _ in 0..8 {
            src.extend_from_slice(&1.414f32.to_ne_bytes());
            src.extend_from_slice(&(-1.414f32).to_ne_bytes());
        }
        let mut dst = vec![0u8; 8 * 8];
        let mut state = Esp32DspState::default();
        pack_int32_le_with_state(
            &src,
            SampleFormat::Float,
            48_000,
            &mut dst,
            1.0,
            1.0,
            true,
            &mut state,
        );
        let l = i32::from_le_bytes(dst[0..4].try_into().unwrap());
        let r = i32::from_le_bytes(dst[4..8].try_into().unwrap());
        // Should be smoothly compressed below full scale, not pinned at MAX_24 << 8
        assert!(l > (0.96 * (i32::MAX as f64)) as i32 && l < (8_388_607 << 8));
        assert!(r < (-0.96 * (i32::MAX as f64)) as i32 && r > (-8_388_608 << 8));
    }
}
