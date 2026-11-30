//! Pure-Rust core audio & DSP primitives for Stash.
//!
//! All business logic lives here with zero FFI/JNI dependencies so it can be
//! thoroughly tested on the host with `cargo test`.

pub mod dsp;
pub mod esp32;
pub mod pcm;
