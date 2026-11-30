//! Lossless-where-possible PCM conversion and TPDF dithered requantization.
//!
//! Matches `com.stash.core.media.output.PcmCodec` and `Quantizer` bit-for-bit:
//! scaling is by powers of two (`2^15`, `2^23`, `2^31`) so 16-bit and 24-bit
//! integer samples round-trip through `f32` without loss.

/// Linear-PCM sample formats matching `SampleFormat` ordinals in Kotlin.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum SampleFormat {
    Int16 = 0,
    Int24 = 1,
    Int32 = 2,
    Float = 3,
}

impl SampleFormat {
    /// Converts a raw ordinal (`0..=3`) into a [`SampleFormat`].
    pub const fn from_ordinal(ordinal: i32) -> Option<Self> {
        match ordinal {
            0 => Some(Self::Int16),
            1 => Some(Self::Int24),
            2 => Some(Self::Int32),
            3 => Some(Self::Float),
            _ => None,
        }
    }

    /// Number of bytes per single-channel sample.
    pub const fn bytes_per_sample(self) -> usize {
        match self {
            Self::Int16 => 2,
            Self::Int24 => 3,
            Self::Int32 | Self::Float => 4,
        }
    }

    /// Returns `true` for integer PCM formats.
    pub const fn is_integer(self) -> bool {
        !matches!(self, Self::Float)
    }
}

/// Errors returned when decoding or encoding PCM slices.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PcmError {
    /// Source slice does not contain enough bytes for the requested sample count.
    InputTooShort,
    /// Destination slice does not have enough capacity for the requested sample count.
    OutputTooShort,
    /// `Quantizer` was `None` for an integer output format, or configured for `Float`.
    MissingQuantizer,
}

const INV_2_15: f32 = 1.0 / 32_768.0;
const INV_2_23: f32 = 1.0 / 8_388_608.0;
const INV_2_31_D: f64 = 1.0 / 2_147_483_648.0;

/// Decodes `count` interleaved samples in `format` from `src` into `dst`.
///
/// `src` must have at least `count * format.bytes_per_sample()` bytes, and
/// `dst` must have at least `count` elements.
pub fn decode(
    src: &[u8],
    format: SampleFormat,
    count: usize,
    dst: &mut [f32],
) -> Result<(), PcmError> {
    let needed_bytes = count
        .checked_mul(format.bytes_per_sample())
        .ok_or(PcmError::InputTooShort)?;
    if src.len() < needed_bytes {
        return Err(PcmError::InputTooShort);
    }
    if dst.len() < count {
        return Err(PcmError::OutputTooShort);
    }

    let out = &mut dst[..count];
    match format {
        SampleFormat::Float => {
            let (chunks, _) = src[..needed_bytes].as_chunks::<4>();
            for (dst_s, &chunk) in out.iter_mut().zip(chunks) {
                *dst_s = f32::from_ne_bytes(chunk);
            }
        }
        SampleFormat::Int16 => {
            let (chunks, _) = src[..needed_bytes].as_chunks::<2>();
            for (dst_s, &chunk) in out.iter_mut().zip(chunks) {
                let s = i16::from_ne_bytes(chunk);
                *dst_s = (s as f32) * INV_2_15;
            }
        }
        SampleFormat::Int24 => {
            let (chunks, _) = src[..needed_bytes].as_chunks::<3>();
            for (dst_s, &chunk) in out.iter_mut().zip(chunks) {
                // Sign-extend top byte (chunk[2]) to 32-bit signed int.
                let v = (chunk[0] as i32)
                    | ((chunk[1] as i32) << 8)
                    | (((chunk[2] as i8) as i32) << 16);
                *dst_s = (v as f32) * INV_2_23;
            }
        }
        SampleFormat::Int32 => {
            let (chunks, _) = src[..needed_bytes].as_chunks::<4>();
            for (dst_s, &chunk) in out.iter_mut().zip(chunks) {
                let v = i32::from_ne_bytes(chunk);
                *dst_s = ((v as f64) * INV_2_31_D) as f32;
            }
        }
    }
    Ok(())
}

/// Encodes `count` samples from `src` into `dst` in `format`.
///
/// Returns the number of bytes written to `dst`. Integer formats require
/// `quantizer` to be `Some`.
pub fn encode(
    src: &[f32],
    count: usize,
    format: SampleFormat,
    dst: &mut [u8],
    quantizer: Option<&mut Quantizer>,
) -> Result<usize, PcmError> {
    if src.len() < count {
        return Err(PcmError::InputTooShort);
    }
    let out_bytes = count
        .checked_mul(format.bytes_per_sample())
        .ok_or(PcmError::OutputTooShort)?;
    if dst.len() < out_bytes {
        return Err(PcmError::OutputTooShort);
    }

    let input = &src[..count];
    match format {
        SampleFormat::Float => {
            let (chunks, _) = dst[..out_bytes].as_chunks_mut::<4>();
            for (&s, chunk) in input.iter().zip(chunks) {
                *chunk = s.to_ne_bytes();
            }
        }
        SampleFormat::Int16 => {
            let q = quantizer.ok_or(PcmError::MissingQuantizer)?;
            let (chunks, _) = dst[..out_bytes].as_chunks_mut::<2>();
            for (&s, chunk) in input.iter().zip(chunks) {
                let v = q.quantize(s) as i16;
                *chunk = v.to_ne_bytes();
            }
        }
        SampleFormat::Int24 => {
            let q = quantizer.ok_or(PcmError::MissingQuantizer)?;
            let (chunks, _) = dst[..out_bytes].as_chunks_mut::<3>();
            for (&s, chunk) in input.iter().zip(chunks) {
                let v = q.quantize(s);
                chunk[0] = v as u8;
                chunk[1] = (v >> 8) as u8;
                chunk[2] = (v >> 16) as u8;
            }
        }
        SampleFormat::Int32 => {
            let q = quantizer.ok_or(PcmError::MissingQuantizer)?;
            let (chunks, _) = dst[..out_bytes].as_chunks_mut::<4>();
            for (&s, chunk) in input.iter().zip(chunks) {
                let v = q.quantize(s);
                *chunk = v.to_ne_bytes();
            }
        }
    }
    Ok(out_bytes)
}

/// Float-to-integer requantizer with "dither only when needed" TPDF behavior.
#[derive(Debug, Clone)]
pub struct Quantizer {
    format: SampleFormat,
    scale: f64,
    max: f64,
    min: f64,
    state: u64,
    dithering: bool,
    exact_run: usize,
}

impl Quantizer {
    /// Default deterministic PRNG seed matching Kotlin `Quantizer`.
    pub const DEFAULT_SEED: u64 = 0x2545_F491_4F6C_DD1D;
    /// Consecutive on-grid samples required to relock dither off (~46 ms stereo at 44.1 kHz).
    pub const RELOCK_SAMPLES: usize = 4096;

    /// Creates a new [`Quantizer`] for an integer [`SampleFormat`].
    ///
    /// Returns `None` if `format` is [`SampleFormat::Float`].
    pub fn new(format: SampleFormat, seed: u64) -> Option<Self> {
        if !format.is_integer() {
            return None;
        }
        let scale = match format {
            SampleFormat::Int16 => 32_768.0,
            SampleFormat::Int24 => 8_388_608.0,
            SampleFormat::Int32 => 2_147_483_648.0,
            SampleFormat::Float => return None,
        };
        Some(Self {
            format,
            scale,
            max: scale - 1.0,
            min: -scale,
            state: if seed == 0 { 1 } else { seed },
            dithering: false,
            exact_run: 0,
        })
    }

    /// True while TPDF dither is active.
    pub const fn is_dithering(&self) -> bool {
        self.dithering
    }

    /// Resets dither state (seek / flush).
    pub fn reset(&mut self) {
        self.dithering = false;
        self.exact_run = 0;
    }

    /// Quantizes a single normalized float sample to a signed integer in the target bit depth.
    pub fn quantize(&mut self, x: f32) -> i32 {
        let v = (x as f64) * self.scale;
        if self.format == SampleFormat::Int32 {
            return self.clamp(v.round());
        }
        let on_grid = v == v.floor();
        if on_grid {
            if !self.dithering {
                return self.clamp(v);
            }
            self.exact_run += 1;
            if self.exact_run >= Self::RELOCK_SAMPLES {
                self.dithering = false;
                self.exact_run = 0;
                return self.clamp(v);
            }
        } else {
            self.dithering = true;
            self.exact_run = 0;
        }
        let noise = self.tpdf();
        self.clamp((v + noise).round())
    }

    #[inline]
    fn clamp(&self, v: f64) -> i32 {
        if v >= self.max {
            self.max as i32
        } else if v <= self.min {
            self.min as i32
        } else {
            v as i32
        }
    }

    #[inline]
    fn tpdf(&mut self) -> f64 {
        self.uniform() + self.uniform() - 1.0
    }

    /// xorshift64* -> [0, 1), matching Kotlin's `Quantizer.uniform()` bit-for-bit.
    #[inline]
    fn uniform(&mut self) -> f64 {
        let mut x = self.state;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.state = x;
        let scaled = x.wrapping_mul(0x2545_F491_4F6C_DD1D) >> 11;
        (scaled as f64) * (1.0 / ((1u64 << 53) as f64))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn int16_round_trip_is_bit_exact_across_full_range() {
        let count = 65_536;
        let mut src = Vec::with_capacity(count * 2);
        for v in i16::MIN..=i16::MAX {
            src.extend_from_slice(&v.to_ne_bytes());
        }
        let mut floats = vec![0.0f32; count];
        decode(&src, SampleFormat::Int16, count, &mut floats).unwrap();

        let mut out = vec![0u8; count * 2];
        let mut q = Quantizer::new(SampleFormat::Int16, Quantizer::DEFAULT_SEED).unwrap();
        let written = encode(&floats, count, SampleFormat::Int16, &mut out, Some(&mut q)).unwrap();
        assert_eq!(written, src.len());
        assert_eq!(out, src);
        assert!(!q.is_dithering());
    }

    #[test]
    fn int24_packed_round_trip_is_bit_exact_with_sign_extension() {
        let values = [0i32, 1, -1, 8_388_607, -8_388_608, 123_456, -654_321, 255, -256];
        let mut src = Vec::with_capacity(values.len() * 3);
        for &v in &values {
            src.push(v as u8);
            src.push((v >> 8) as u8);
            src.push((v >> 16) as u8);
        }
        let mut floats = vec![0.0f32; values.len()];
        decode(&src, SampleFormat::Int24, values.len(), &mut floats).unwrap();
        assert_eq!(floats[3], 8_388_607.0 / 8_388_608.0);
        assert_eq!(floats[4], -1.0);

        let mut out = vec![0u8; values.len() * 3];
        let mut q = Quantizer::new(SampleFormat::Int24, Quantizer::DEFAULT_SEED).unwrap();
        encode(&floats, values.len(), SampleFormat::Int24, &mut out, Some(&mut q)).unwrap();
        assert_eq!(out, src);
    }

    #[test]
    fn integer_outputs_clamp_instead_of_wrapping() {
        let mut q16 = Quantizer::new(SampleFormat::Int16, Quantizer::DEFAULT_SEED).unwrap();
        assert_eq!(q16.quantize(1.0), 32_767);
        assert_eq!(q16.quantize(7.0), 32_767);
        assert_eq!(q16.quantize(-7.0), -32_768);

        let mut q24 = Quantizer::new(SampleFormat::Int24, Quantizer::DEFAULT_SEED).unwrap();
        assert_eq!(q24.quantize(2.0), 8_388_607);
    }

    #[test]
    fn dither_relocks_off_after_on_grid_run() {
        let mut q = Quantizer::new(SampleFormat::Int16, Quantizer::DEFAULT_SEED).unwrap();
        q.quantize(0.3 / 32_768.0);
        assert!(q.is_dithering());
        for _ in 0..Quantizer::RELOCK_SAMPLES {
            q.quantize(0.0);
        }
        assert!(!q.is_dithering());
        assert_eq!(q.quantize(0.0), 0);
        assert_eq!(q.quantize(5.0 / 32_768.0), 5);
    }
}
