//! Thin, zero-allocation JNI translation layer for `stash-dsp`.
//!
//! No DSP or codec business logic lives here. Every entry point wraps execution
//! in `catch_unwind` so panics never unwind across the FFI boundary.

use std::cell::RefCell;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

use jni::JNIEnv;
use jni::objects::{JByteArray, JByteBuffer, JClass, JFloatArray, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jfloat, jint, jlong, jlongArray, jstring};

use stash_dsp::canonical;
use stash_dsp::dsp::DspChain;
use stash_dsp::esp32;
use stash_dsp::esp32_net::Esp32StreamerEngine;
use stash_dsp::flac;
use stash_dsp::http_proxy::LocalCastHttpServer;
use stash_dsp::pcm::{self, Quantizer, SampleFormat};

thread_local! {
    static SCRATCH_F32: RefCell<Vec<f32>> = RefCell::new(Vec::with_capacity(4096));
    static SCRATCH_U8: RefCell<Vec<u8>> = RefCell::new(Vec::with_capacity(16_384));
}

#[repr(transparent)]
pub struct QuantizerHandle(*mut Quantizer);

#[repr(transparent)]
pub struct DspChainHandle(*mut DspChain);

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_version(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    2
}

// ── Quantizer & PcmCodec ────────────────────────────────────────────────────

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_quantizerCreate(
    _env: JNIEnv,
    _class: JClass,
    format_ordinal: jint,
    seed: jlong,
) -> jlong {
    catch_unwind(|| {
        let Some(fmt) = SampleFormat::from_ordinal(format_ordinal) else {
            return 0;
        };
        let Some(q) = Quantizer::new(fmt, seed as u64) else {
            return 0;
        };
        Box::into_raw(Box::new(q)) as jlong
    })
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_quantizerDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(|| {
        if handle != 0 {
            // SAFETY: `handle` was created by `quantizerCreate` via `Box::into_raw` and is freed once.
            unsafe {
                drop(Box::from_raw(handle as *mut Quantizer));
            }
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_quantizerReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(|| {
        if let Some(q) = unsafe { (handle as *mut Quantizer).as_mut() } {
            q.reset();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_quantizerIsDithering(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    catch_unwind(|| {
        let Some(q) = (unsafe { (handle as *const Quantizer).as_ref() }) else {
            return JNI_FALSE;
        };
        if q.is_dithering() { JNI_TRUE } else { JNI_FALSE }
    })
    .unwrap_or(JNI_FALSE)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_quantizerQuantize(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample: jfloat,
) -> jint {
    catch_unwind(|| {
        let Some(q) = (unsafe { (handle as *mut Quantizer).as_mut() }) else {
            return 0;
        };
        q.quantize(sample)
    })
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_pcmDecodeDirect(
    env: JNIEnv,
    _class: JClass,
    src_buf: JByteBuffer,
    src_offset: jint,
    src_len: jint,
    format_ordinal: jint,
    count: jint,
    dst: JFloatArray,
) -> jboolean {
    let res = catch_unwind(AssertUnwindSafe(|| -> Option<()> {
        if src_offset < 0 || src_len < 0 || count < 0 {
            return None;
        }
        let fmt = SampleFormat::from_ordinal(format_ordinal)?;
        let ptr = env.get_direct_buffer_address(&src_buf).ok()?;
        let cap = env.get_direct_buffer_capacity(&src_buf).ok()?;
        let off = src_offset as usize;
        let len = src_len as usize;
        if off.checked_add(len)? > cap {
            return None;
        }
        // SAFETY: `off + len <= cap` was verified against `get_direct_buffer_capacity`.
        let src_slice = unsafe { slice::from_raw_parts(ptr.add(off), len) };
        let count_usize = count as usize;

        SCRATCH_F32.with(|cell| {
            let mut tmp = cell.borrow_mut();
            if tmp.len() < count_usize {
                tmp.resize(count_usize, 0.0);
            }
            pcm::decode(src_slice, fmt, count_usize, &mut tmp[..count_usize]).ok()?;
            env.set_float_array_region(&dst, 0, &tmp[..count_usize]).ok()?;
            Some(())
        })
    }));
    match res {
        Ok(Some(())) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_pcmEncodeDirect(
    env: JNIEnv,
    _class: JClass,
    src: JFloatArray,
    count: jint,
    format_ordinal: jint,
    dst_buf: JByteBuffer,
    dst_offset: jint,
    dst_len: jint,
    quantizer_handle: jlong,
) -> jint {
    let res = catch_unwind(AssertUnwindSafe(|| -> Option<jint> {
        if dst_offset < 0 || dst_len < 0 || count < 0 {
            return None;
        }
        let fmt = SampleFormat::from_ordinal(format_ordinal)?;
        let count_usize = count as usize;
        let ptr = env.get_direct_buffer_address(&dst_buf).ok()?;
        let cap = env.get_direct_buffer_capacity(&dst_buf).ok()?;
        let off = dst_offset as usize;
        let len = dst_len as usize;
        if off.checked_add(len)? > cap {
            return None;
        }
        // SAFETY: `off + len <= cap` was verified against `get_direct_buffer_capacity`.
        let dst_slice = unsafe { slice::from_raw_parts_mut(ptr.add(off), len) };
        let q = if quantizer_handle == 0 {
            None
        } else {
            // SAFETY: caller passes a valid handle from `quantizerCreate` or 0.
            unsafe { (quantizer_handle as *mut Quantizer).as_mut() }
        };

        SCRATCH_F32.with(|cell| {
            let mut tmp = cell.borrow_mut();
            if tmp.len() < count_usize {
                tmp.resize(count_usize, 0.0);
            }
            env.get_float_array_region(&src, 0, &mut tmp[..count_usize]).ok()?;
            let written = pcm::encode(&tmp[..count_usize], count_usize, fmt, dst_slice, q).ok()?;
            jint::try_from(written).ok()
        })
    }));
    res.ok().flatten().unwrap_or(-1)
}

// ── FloatDspChain ───────────────────────────────────────────────────────────

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_dspCreate(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    catch_unwind(|| Box::into_raw(Box::new(DspChain::new())) as jlong).unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_dspDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(|| {
        if handle != 0 {
            // SAFETY: `handle` was created by `dspCreate` via `Box::into_raw` and is freed once.
            unsafe {
                drop(Box::from_raw(handle as *mut DspChain));
            }
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_dspConfigure(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    channels: jint,
    preamp_db: jfloat,
    loudness_db: jfloat,
) {
    let _ = catch_unwind(|| {
        if sample_rate <= 0 || channels <= 0 {
            return;
        }
        if let Some(chain) = unsafe { (handle as *mut DspChain).as_mut() } {
            chain.configure(sample_rate as usize, channels as usize, preamp_db, loudness_db);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_dspReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    preamp_db: jfloat,
    loudness_db: jfloat,
) {
    let _ = catch_unwind(|| {
        if let Some(chain) = unsafe { (handle as *mut DspChain).as_mut() } {
            chain.reset(preamp_db, loudness_db);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_dspIsTailActive(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    catch_unwind(|| {
        let Some(chain) = (unsafe { (handle as *const DspChain).as_ref() }) else {
            return JNI_FALSE;
        };
        if chain.is_tail_active() { JNI_TRUE } else { JNI_FALSE }
    })
    .unwrap_or(JNI_FALSE)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_dspProcess(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    samples: JFloatArray,
    frames: jint,
    channels: jint,
    eq_enabled: jboolean,
    preamp_db: jfloat,
    eq_gains: JFloatArray,
    bass_db: jfloat,
    loudness_db: jfloat,
    tuning_engaged: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| -> Option<()> {
        if frames <= 0 || channels <= 0 {
            return None;
        }
        let chain = unsafe { (handle as *mut DspChain).as_mut() }?;
        let total = (frames as usize).checked_mul(channels as usize)?;
        let mut gains = [0.0_f32; 5];
        env.get_float_array_region(&eq_gains, 0, &mut gains).ok()?;

        SCRATCH_F32.with(|cell| {
            let mut tmp = cell.borrow_mut();
            if tmp.len() < total {
                tmp.resize(total, 0.0);
            }
            env.get_float_array_region(&samples, 0, &mut tmp[..total]).ok()?;
            chain.process(
                &mut tmp[..total],
                frames as usize,
                eq_enabled == JNI_TRUE,
                preamp_db,
                &gains,
                bass_db,
                loudness_db,
                tuning_engaged == JNI_TRUE,
            );
            env.set_float_array_region(&samples, 0, &tmp[..total]).ok()?;
            Some(())
        })
    }));
}

// ── ESP32 Wi-Fi DAC PCM Packer ──────────────────────────────────────────────

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32PackPcmDirect(
    env: JNIEnv,
    _class: JClass,
    src_buf: JByteBuffer,
    src_offset: jint,
    src_len: jint,
    format_ordinal: jint,
    out_bytes: JByteArray,
    target_gain: jfloat,
    smoothed_gain: jfloat,
    unity_gain: jboolean,
) -> jlong {
    let res = catch_unwind(AssertUnwindSafe(|| -> Option<jlong> {
        if src_offset < 0 || src_len < 0 {
            return None;
        }
        let fmt = SampleFormat::from_ordinal(format_ordinal)?;
        let ptr = env.get_direct_buffer_address(&src_buf).ok()?;
        let cap = env.get_direct_buffer_capacity(&src_buf).ok()?;
        let off = src_offset as usize;
        let len = src_len as usize;
        if off.checked_add(len)? > cap {
            return None;
        }
        let src_slice = unsafe { slice::from_raw_parts(ptr.add(off), len) };
        let out_len = env.get_array_length(&out_bytes).ok()? as usize;

        SCRATCH_U8.with(|cell| {
            let mut tmp = cell.borrow_mut();
            if tmp.len() < out_len {
                tmp.resize(out_len, 0);
            }
            let (written, new_gain) = esp32::pack_int32_le(
                src_slice,
                fmt,
                &mut tmp[..out_len],
                target_gain,
                smoothed_gain,
                unity_gain == JNI_TRUE,
            );
            if written > 0 {
                // SAFETY: `u8` and `i8` have identical size and alignment.
                let signed = unsafe {
                    slice::from_raw_parts(tmp.as_ptr() as *const i8, written)
                };
                env.set_byte_array_region(&out_bytes, 0, signed).ok()?;
            }
            let packed = ((new_gain.to_bits() as u64) << 32) | ((written as u32) as u64);
            Some(packed as jlong)
        })
    }));
    res.ok().flatten().unwrap_or(-1)
}

// ── Layer 1: Full Rust ESP32 TCP/UDP Streaming Engine ───────────────────────

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32NetCreate(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    catch_unwind(|| Box::into_raw(Box::new(Esp32StreamerEngine::new())) as jlong).unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32NetDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(|| {
        if handle != 0 {
            unsafe { drop(Box::from_raw(handle as *mut Esp32StreamerEngine)); }
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32NetConnect(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    host: JString,
    port: jint,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| -> jstring {
        let Some(engine) = (unsafe { (handle as *const Esp32StreamerEngine).as_ref() }) else {
            return std::ptr::null_mut();
        };
        let Ok(host_str) = env.get_string(&host) else {
            return std::ptr::null_mut();
        };
        let host_rust: String = host_str.into();
        match engine.connect(&host_rust, port as u16) {
            Ok(Some(greeting)) => env
                .new_string(format!("OK:{greeting}"))
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Ok(None) => env
                .new_string("OK:")
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Err(err) => env
                .new_string(format!("ERR:{err}"))
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut()),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32NetDisconnect(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(|| {
        if let Some(engine) = unsafe { (handle as *const Esp32StreamerEngine).as_ref() } {
            engine.disconnect();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32NetIsConnected(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    catch_unwind(|| {
        let Some(engine) = (unsafe { (handle as *const Esp32StreamerEngine).as_ref() }) else {
            return JNI_FALSE;
        };
        if engine.is_connected() { JNI_TRUE } else { JNI_FALSE }
    })
    .unwrap_or(JNI_FALSE)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32NetHasCapacity(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    catch_unwind(|| {
        let Some(engine) = (unsafe { (handle as *const Esp32StreamerEngine).as_ref() }) else {
            return JNI_FALSE;
        };
        if engine.has_capacity() { JNI_TRUE } else { JNI_FALSE }
    })
    .unwrap_or(JNI_FALSE)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32NetClearPending(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(|| {
        if let Some(engine) = unsafe { (handle as *const Esp32StreamerEngine).as_ref() } {
            engine.clear_pending();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_esp32NetWritePcmDirect(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    src_buf: JByteBuffer,
    src_offset: jint,
    src_len: jint,
    format_ordinal: jint,
    sample_rate_hz: jint,
    target_gain: jfloat,
    smoothed_gain: jfloat,
    unity_gain: jboolean,
) -> jlong {
    let res = catch_unwind(AssertUnwindSafe(|| -> Option<jlong> {
        if src_offset < 0 || src_len < 0 || sample_rate_hz <= 0 {
            return None;
        }
        let engine = unsafe { (handle as *const Esp32StreamerEngine).as_ref() }?;
        let fmt = SampleFormat::from_ordinal(format_ordinal)?;
        let ptr = env.get_direct_buffer_address(&src_buf).ok()?;
        let cap = env.get_direct_buffer_capacity(&src_buf).ok()?;
        let off = src_offset as usize;
        let len = src_len as usize;
        if off.checked_add(len)? > cap {
            return None;
        }
        let src_slice = unsafe { slice::from_raw_parts(ptr.add(off), len) };
        let (written, new_gain) = engine.write_pcm(
            src_slice,
            fmt,
            sample_rate_hz as u32,
            target_gain,
            smoothed_gain,
            unity_gain == JNI_TRUE,
        )?;
        let packed = ((new_gain.to_bits() as u64) << 32) | ((written as u32) as u64);
        Some(packed as jlong)
    }));
    res.ok().flatten().unwrap_or(-1)
}

// ── Layer 2 & 3: Canonicalization & FLAC Scanner (StashCommonNative) ────────

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_common_native_StashCommonNative_canonicalTitle(
    mut env: JNIEnv,
    _class: JClass,
    title: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| -> jstring {
        let Ok(s) = env.get_string(&title) else {
            return std::ptr::null_mut();
        };
        let r: String = s.into();
        let out = canonical::canonical_title(&r);
        env.new_string(out).map(|js| js.into_raw()).unwrap_or(std::ptr::null_mut())
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_common_native_StashCommonNative_canonicalArtist(
    mut env: JNIEnv,
    _class: JClass,
    artist: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| -> jstring {
        let Ok(s) = env.get_string(&artist) else {
            return std::ptr::null_mut();
        };
        let r: String = s.into();
        let out = canonical::canonical_artist(&r);
        env.new_string(out).map(|js| js.into_raw()).unwrap_or(std::ptr::null_mut())
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_common_native_StashCommonNative_flacReadFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jlongArray {
    catch_unwind(AssertUnwindSafe(|| -> jlongArray {
        let Ok(p) = env.get_string(&path) else {
            return std::ptr::null_mut();
        };
        let path_str: String = p.into();
        let Some(lengths) = flac::read_file(std::path::Path::new(&path_str)) else {
            return std::ptr::null_mut();
        };
        let Ok(arr) = env.new_long_array(3) else {
            return std::ptr::null_mut();
        };
        let vals = [
            lengths.sample_rate as jlong,
            lengths.header_samples as jlong,
            lengths.frame_samples as jlong,
        ];
        if env.set_long_array_region(&arr, 0, &vals).is_err() {
            return std::ptr::null_mut();
        }
        arr.into_raw()
    }))
    .unwrap_or(std::ptr::null_mut())
}

// ── Layer 4: Local HTTP Cast Streamer ───────────────────────────────────────

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_castHttpStart(
    mut env: JNIEnv,
    _class: JClass,
    bind_ip: JString,
    token: JString,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| -> jlong {
        let Ok(ip) = env.get_string(&bind_ip) else {
            return 0;
        };
        let Ok(tok) = env.get_string(&token) else {
            return 0;
        };
        let ip_s: String = ip.into();
        let tok_s: String = tok.into();
        match LocalCastHttpServer::start(&ip_s, tok_s) {
            Ok(srv) => Box::into_raw(Box::new(srv)) as jlong,
            Err(_) => 0,
        }
    }))
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_castHttpStop(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = catch_unwind(|| {
        if handle != 0 {
            unsafe { drop(Box::from_raw(handle as *mut LocalCastHttpServer)); }
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_castHttpPort(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    catch_unwind(|| {
        let Some(srv) = (unsafe { (handle as *const LocalCastHttpServer).as_ref() }) else {
            return 0;
        };
        srv.port() as jint
    })
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_castHttpRegisterFile(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    key: JString,
    path: JString,
    mime: JString,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| -> jboolean {
        let Some(srv) = (unsafe { (handle as *const LocalCastHttpServer).as_ref() }) else {
            return JNI_FALSE;
        };
        let (Ok(k), Ok(p), Ok(m)) = (env.get_string(&key), env.get_string(&path), env.get_string(&mime)) else {
            return JNI_FALSE;
        };
        let ks: String = k.into();
        let ps: String = p.into();
        let ms: String = m.into();
        if srv.register_file(ks, std::path::PathBuf::from(ps), ms) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }))
    .unwrap_or(JNI_FALSE)
}
