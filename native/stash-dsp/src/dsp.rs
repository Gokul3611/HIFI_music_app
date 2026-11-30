//! Double-precision biquad equalizer, bass shelf, gain ramps, and soft limiter.
//!
//! Matches `com.stash.core.media.equalizer.dsp.FloatDspChain` (`GainRamp`,
//! `BiquadBank`, `SoftLimiter`).

use std::f64::consts::PI;

pub const BAND_FREQS: [f32; 5] = [60.0, 230.0, 910.0, 3_600.0, 14_000.0];
pub const BAND_Q: f32 = 1.0;
pub const SHELF_FREQ: f32 = 100.0;
pub const SHELF_Q: f32 = 0.7;

#[inline]
pub fn db_to_linear(db: f32) -> f32 {
    10.0_f32.powf(db / 20.0)
}

/// Linear per-frame gain ramp over 15 ms (prevents clicks on gain changes).
#[derive(Debug, Clone)]
pub struct GainRamp {
    current: f32,
    target: f32,
    step: f32,
    remaining: usize,
    ramp_frames: usize,
}

impl Default for GainRamp {
    fn default() -> Self {
        Self::new()
    }
}

impl GainRamp {
    pub const RAMP_MS: usize = 15;

    pub const fn new() -> Self {
        Self {
            current: 1.0,
            target: 1.0,
            step: 0.0,
            remaining: 0,
            ramp_frames: 1,
        }
    }

    pub fn configure(&mut self, sample_rate: usize) {
        self.ramp_frames = (sample_rate * Self::RAMP_MS / 1000).max(1);
    }

    pub fn is_active(&self) -> bool {
        self.remaining > 0 || self.current != 1.0
    }

    pub fn snap_to(&mut self, value: f32) {
        self.target = value;
        self.current = value;
        self.remaining = 0;
        self.step = 0.0;
    }

    pub fn set_target(&mut self, value: f32) {
        if value == self.target {
            return;
        }
        self.target = value;
        self.remaining = self.ramp_frames;
        self.step = (self.target - self.current) / (self.remaining as f32);
    }

    pub fn apply(&mut self, samples: &mut [f32], frames: usize, channels: usize) {
        let total = frames * channels;
        if samples.len() < total {
            return;
        }
        if self.remaining == 0 {
            let g = self.current;
            for s in &mut samples[..total] {
                *s *= g;
            }
            return;
        }
        for frame in samples[..total].chunks_exact_mut(channels) {
            let g = self.current;
            for s in frame {
                *s *= g;
            }
            if self.remaining > 0 {
                self.remaining -= 1;
                self.current = if self.remaining == 0 {
                    self.target
                } else {
                    self.current + self.step
                };
            }
        }
    }
}

/// Cascaded Direct Form II Transposed biquad bank in `f64`.
#[derive(Debug, Clone)]
pub struct BiquadBank {
    bands: usize,
    channels: usize,
    coef: Vec<f64>,  // bands * 5: b0, b1, b2, a1, a2
    state: Vec<f64>, // channels * bands * 2
}

impl BiquadBank {
    pub fn new(bands: usize, channels: usize) -> Self {
        let mut coef = vec![0.0; bands * 5];
        for b in 0..bands {
            coef[b * 5] = 1.0;
        }
        let state = vec![0.0; channels * bands * 2];
        Self {
            bands,
            channels,
            coef,
            state,
        }
    }

    pub fn reset(&mut self) {
        self.state.fill(0.0);
    }

    pub fn set_peaking(&mut self, band: usize, freq_hz: f32, gain_db: f32, q: f32, sample_rate: usize) {
        if !Self::in_range(freq_hz, sample_rate) || gain_db == 0.0 {
            self.set_identity(band);
            return;
        }
        let a = 10.0_f64.powf((gain_db as f64) / 40.0);
        let w0 = 2.0 * PI * (freq_hz as f64) / (sample_rate as f64);
        let cw = w0.cos();
        let alpha = w0.sin() / (2.0 * (q as f64));
        self.set(
            band,
            [1.0 + alpha * a, -2.0 * cw, 1.0 - alpha * a],
            [1.0 + alpha / a, -2.0 * cw, 1.0 - alpha / a],
        );
    }

    pub fn set_low_shelf(&mut self, band: usize, freq_hz: f32, gain_db: f32, q: f32, sample_rate: usize) {
        if !Self::in_range(freq_hz, sample_rate) || gain_db == 0.0 {
            self.set_identity(band);
            return;
        }
        let a = 10.0_f64.powf((gain_db as f64) / 40.0);
        let w0 = 2.0 * PI * (freq_hz as f64) / (sample_rate as f64);
        let cw = w0.cos();
        let alpha = w0.sin() / (2.0 * (q as f64));
        let k = 2.0 * a.sqrt() * alpha;
        self.set(
            band,
            [
                a * ((a + 1.0) - (a - 1.0) * cw + k),
                2.0 * a * ((a - 1.0) - (a + 1.0) * cw),
                a * ((a + 1.0) - (a - 1.0) * cw - k),
            ],
            [
                (a + 1.0) + (a - 1.0) * cw + k,
                -2.0 * ((a - 1.0) + (a + 1.0) * cw),
                (a + 1.0) + (a - 1.0) * cw - k,
            ],
        );
    }

    pub fn process(&mut self, samples: &mut [f32], frames: usize) {
        let total = frames * self.channels;
        if samples.len() < total || self.channels == 0 || self.bands == 0 {
            return;
        }
        let bands = self.bands;
        let channels = self.channels;
        for frame in samples[..total].chunks_exact_mut(channels) {
            for (c, sample) in frame.iter_mut().enumerate() {
                let mut x = *sample as f64;
                let mut s = c * bands * 2;
                let mut k = 0;
                for _ in 0..bands {
                    let b0 = self.coef[k];
                    let b1 = self.coef[k + 1];
                    let b2 = self.coef[k + 2];
                    let a1 = self.coef[k + 3];
                    let a2 = self.coef[k + 4];
                    let y = b0 * x + self.state[s];
                    self.state[s] = b1 * x - a1 * y + self.state[s + 1];
                    self.state[s + 1] = b2 * x - a2 * y;
                    x = y;
                    s += 2;
                    k += 5;
                }
                *sample = x as f32;
            }
        }
    }

    fn set(&mut self, band: usize, b: [f64; 3], a: [f64; 3]) {
        let k = band * 5;
        let a0 = a[0];
        self.coef[k] = b[0] / a0;
        self.coef[k + 1] = b[1] / a0;
        self.coef[k + 2] = b[2] / a0;
        self.coef[k + 3] = a[1] / a0;
        self.coef[k + 4] = a[2] / a0;
    }

    fn set_identity(&mut self, band: usize) {
        self.set(band, [1.0, 0.0, 0.0], [1.0, 0.0, 0.0]);
    }

    fn in_range(freq_hz: f32, sample_rate: usize) -> bool {
        freq_hz > 0.0 && freq_hz < (sample_rate as f32) * 0.45
    }
}

/// Zero-latency stereo-linked peak limiter + tanh soft clipper.
#[derive(Debug, Clone)]
pub struct SoftLimiter {
    gain: f32,
    attack: f32,
    release: f32,
}

impl Default for SoftLimiter {
    fn default() -> Self {
        Self::new()
    }
}

impl SoftLimiter {
    pub const THRESHOLD: f32 = 0.891;
    pub const CEILING: f32 = 0.98;
    pub const ATTACK_MS: f32 = 0.5;
    pub const RELEASE_MS: f32 = 80.0;

    pub const fn new() -> Self {
        Self {
            gain: 1.0,
            attack: 0.0,
            release: 0.0,
        }
    }

    pub fn is_engaged(&self) -> bool {
        self.gain < 1.0 - 1e-6
    }

    pub fn configure(&mut self, sample_rate: usize) {
        self.attack = Self::coeff(Self::ATTACK_MS, sample_rate);
        self.release = Self::coeff(Self::RELEASE_MS, sample_rate);
        self.reset();
    }

    pub fn reset(&mut self) {
        self.gain = 1.0;
    }

    pub fn process(&mut self, samples: &mut [f32], frames: usize, channels: usize) {
        let total = frames * channels;
        if samples.len() < total || channels == 0 {
            return;
        }
        for frame in samples[..total].chunks_exact_mut(channels) {
            let mut peak = 0.0_f32;
            for s in frame.iter_mut() {
                if !s.is_finite() {
                    *s = 0.0;
                } else {
                    let a = s.abs();
                    if a > peak {
                        peak = a;
                    }
                }
            }
            let target = if peak > Self::THRESHOLD {
                Self::THRESHOLD / peak
            } else {
                1.0
            };
            let rate = if target < self.gain {
                self.attack
            } else {
                self.release
            };
            self.gain += (target - self.gain) * rate;
            if self.gain > 1.0 {
                self.gain = 1.0;
            }
            for s in frame.iter_mut() {
                *s = Self::soft_clip(*s * self.gain);
            }
        }
    }

    fn coeff(ms: f32, sample_rate: usize) -> f32 {
        1.0 - (-1.0 / ((sample_rate as f32) * ms / 1000.0)).exp()
    }

    #[inline]
    pub fn soft_clip(x: f32) -> f32 {
        let a = x.abs();
        if a <= Self::THRESHOLD {
            return x;
        }
        let headroom = Self::CEILING - Self::THRESHOLD;
        let y = Self::THRESHOLD + headroom * ((a - Self::THRESHOLD) / headroom).tanh();
        if x < 0.0 { -y } else { y }
    }
}

/// Complete post-tuning DSP chain: preamp -> 5-band EQ -> bass shelf -> loudness -> limiter.
#[derive(Debug, Clone)]
pub struct DspChain {
    sample_rate: usize,
    channels: usize,
    preamp: GainRamp,
    loudness: GainRamp,
    eq_bank: BiquadBank,
    bass_bank: BiquadBank,
    limiter: SoftLimiter,
    applied_gains: [f32; 5],
    applied_gains_valid: bool,
    applied_bass_db: f32,
    eq_was_active: bool,
    bass_was_active: bool,
}

impl Default for DspChain {
    fn default() -> Self {
        Self::new()
    }
}

impl DspChain {
    pub fn new() -> Self {
        Self {
            sample_rate: 0,
            channels: 0,
            preamp: GainRamp::new(),
            loudness: GainRamp::new(),
            eq_bank: BiquadBank::new(BAND_FREQS.len(), 1),
            bass_bank: BiquadBank::new(1, 1),
            limiter: SoftLimiter::new(),
            applied_gains: [0.0; 5],
            applied_gains_valid: false,
            applied_bass_db: f32::NAN,
            eq_was_active: false,
            bass_was_active: false,
        }
    }

    pub fn configure(&mut self, sample_rate: usize, channels: usize, preamp_db: f32, loudness_db: f32) {
        if sample_rate == 0 || channels == 0 {
            return;
        }
        self.sample_rate = sample_rate;
        self.channels = channels;
        self.eq_bank = BiquadBank::new(BAND_FREQS.len(), channels);
        self.bass_bank = BiquadBank::new(1, channels);
        self.applied_gains_valid = false;
        self.applied_bass_db = f32::NAN;
        self.preamp.configure(sample_rate);
        self.loudness.configure(sample_rate);
        self.limiter.configure(sample_rate);
        self.reset(preamp_db, loudness_db);
    }

    pub fn reset(&mut self, preamp_db: f32, loudness_db: f32) {
        self.eq_bank.reset();
        self.bass_bank.reset();
        self.limiter.reset();
        self.preamp.snap_to(if preamp_db != 0.0 { db_to_linear(preamp_db) } else { 1.0 });
        self.loudness.snap_to(if loudness_db != 0.0 { db_to_linear(loudness_db) } else { 1.0 });
    }

    pub fn is_tail_active(&self) -> bool {
        self.preamp.is_active() || self.loudness.is_active() || self.limiter.is_engaged()
    }

    #[allow(clippy::too_many_arguments)]
    pub fn process(
        &mut self,
        samples: &mut [f32],
        frames: usize,
        eq_enabled: bool,
        preamp_db: f32,
        eq_gains: &[f32; 5],
        bass_db: f32,
        loudness_db: f32,
        tuning_engaged: bool,
    ) {
        if self.sample_rate == 0 || self.channels == 0 || frames == 0 {
            return;
        }
        let preamp_active = eq_enabled && preamp_db != 0.0;
        let eq_active = eq_enabled && eq_gains.iter().any(|&g| g != 0.0);
        let bass_active = eq_enabled && bass_db != 0.0;
        let loudness_active = loudness_db != 0.0;
        let limiter_active = preamp_active || eq_active || bass_active || loudness_active || tuning_engaged;

        self.preamp.set_target(if preamp_active { db_to_linear(preamp_db) } else { 1.0 });
        if self.preamp.is_active() {
            self.preamp.apply(samples, frames, self.channels);
        }

        if eq_active {
            if !self.eq_was_active {
                self.eq_bank.reset();
            }
            if !self.applied_gains_valid || self.applied_gains != *eq_gains {
                for (b, (&freq, &gain)) in BAND_FREQS.iter().zip(eq_gains.iter()).enumerate() {
                    self.eq_bank.set_peaking(b, freq, gain, BAND_Q, self.sample_rate);
                }
                self.applied_gains = *eq_gains;
                self.applied_gains_valid = true;
            }
            self.eq_bank.process(samples, frames);
        }
        self.eq_was_active = eq_active;

        if bass_active {
            if !self.bass_was_active {
                self.bass_bank.reset();
            }
            if self.applied_bass_db != bass_db {
                self.bass_bank.set_low_shelf(0, SHELF_FREQ, bass_db, SHELF_Q, self.sample_rate);
                self.applied_bass_db = bass_db;
            }
            self.bass_bank.process(samples, frames);
        }
        self.bass_was_active = bass_active;

        self.loudness.set_target(if loudness_active { db_to_linear(loudness_db) } else { 1.0 });
        if self.loudness.is_active() {
            self.loudness.apply(samples, frames, self.channels);
        }

        if limiter_active || self.limiter.is_engaged() {
            self.limiter.process(samples, frames, self.channels);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dsp_chain_flat_is_identity() {
        let mut chain = DspChain::new();
        chain.configure(48_000, 2, 0.0, 0.0);
        let original = [0.25_f32, -0.5, 0.75, -0.125];
        let mut buf = original;
        chain.process(&mut buf, 2, false, 0.0, &[0.0; 5], 0.0, 0.0, false);
        assert_eq!(buf, original);
    }

    #[test]
    fn soft_limiter_keeps_output_under_ceiling() {
        let mut limiter = SoftLimiter::new();
        limiter.configure(48_000);
        let mut buf = [5.0_f32; 512];
        limiter.process(&mut buf, 256, 2);
        assert!(buf.iter().all(|&s| s.abs() <= SoftLimiter::CEILING));
    }
}
