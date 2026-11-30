//! High-speed 32-bit little-endian PCM packer for ESP32 Wi-Fi DAC streaming.
//!
//! Matches `Esp32SocketStreamer.writePcm` perceptual gain smoothing and clamping.

use crate::pcm::SampleFormat;

/// Packs `src` in `format` into 32-bit signed little-endian PCM in `dst`.
///
/// Returns `(bytes_written, updated_smoothed_gain)`.
pub fn pack_int32_le(
    src: &[u8],
    format: SampleFormat,
    dst: &mut [u8],
    target_gain: f32,
    mut smoothed_gain: f32,
    unity_gain: bool,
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

    match format {
        SampleFormat::Int32 => {
            if unity_gain {
                dst[..byte_count].copy_from_slice(in_bytes);
            } else {
                let step = (1.0_f32 / (sample_count.max(1) as f32)).max(0.01);
                let (in_chunks, _) = in_bytes.as_chunks::<4>();
                for (out, &chunk) in out_chunks.iter_mut().zip(in_chunks) {
                    smoothed_gain += (target_gain - smoothed_gain) * step;
                    let raw = i32::from_le_bytes(chunk);
                    let scaled = ((raw as f64) * (smoothed_gain as f64))
                        .clamp(i32::MIN as f64, i32::MAX as f64) as i32;
                    *out = scaled.to_le_bytes();
                }
                smoothed_gain = target_gain;
            }
        }
        SampleFormat::Float => {
            let (in_chunks, _) = in_bytes.as_chunks::<4>();
            for (out, &chunk) in out_chunks.iter_mut().zip(in_chunks) {
                let gain = if unity_gain {
                    1.0
                } else {
                    smoothed_gain += (target_gain - smoothed_gain) * 0.01;
                    smoothed_gain
                };
                let s = (f32::from_ne_bytes(chunk) * gain).clamp(-1.0, 1.0);
                let v = ((s as f64) * 2_147_483_647.0) as i32;
                *out = v.to_le_bytes();
            }
            if !unity_gain {
                smoothed_gain = target_gain;
            }
        }
        SampleFormat::Int24 => {
            let (in_chunks, _) = in_bytes.as_chunks::<3>();
            for (out, &chunk) in out_chunks.iter_mut().zip(in_chunks) {
                if unity_gain {
                    out[0] = 0;
                    out[1] = chunk[0];
                    out[2] = chunk[1];
                    out[3] = chunk[2];
                } else {
                    smoothed_gain += (target_gain - smoothed_gain) * 0.01;
                    let raw = ((chunk[0] as i32) << 8)
                        | ((chunk[1] as i32) << 16)
                        | (((chunk[2] as i8) as i32) << 24);
                    let scaled = ((raw as f64) * (smoothed_gain as f64))
                        .clamp(i32::MIN as f64, i32::MAX as f64) as i32;
                    *out = scaled.to_le_bytes();
                }
            }
            if !unity_gain {
                smoothed_gain = target_gain;
            }
        }
        SampleFormat::Int16 => {
            let (in_chunks, _) = in_bytes.as_chunks::<2>();
            for (out, &chunk) in out_chunks.iter_mut().zip(in_chunks) {
                let raw = (i16::from_ne_bytes(chunk) as i32) << 16;
                let v = if unity_gain {
                    raw
                } else {
                    smoothed_gain += (target_gain - smoothed_gain) * 0.01;
                    ((raw as f64) * (smoothed_gain as f64))
                        .clamp(i32::MIN as f64, i32::MAX as f64) as i32
                };
                *out = v.to_le_bytes();
            }
            if !unity_gain {
                smoothed_gain = target_gain;
            }
        }
    }

    (byte_count, smoothed_gain)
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
}
