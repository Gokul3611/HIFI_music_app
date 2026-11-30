//! Pure-Rust core audio, networking, parsing & canonicalization primitives for Stash.
//!
//! All business logic lives here with zero FFI/JNI dependencies so it can be
//! thoroughly tested on the host with `cargo test`.

pub mod canonical;
pub mod dsp;
pub mod esp32;
pub mod esp32_net;
pub mod flac;
pub mod http_proxy;
pub mod pcm;
