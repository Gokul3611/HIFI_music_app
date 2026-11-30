//! Thin JNI translation layer for `stash-dsp`.
//!
//! No DSP or codec business logic lives here. Every entry point wraps execution
//! in `catch_unwind` so panics never unwind across the FFI boundary.

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::slice;

use jni::JNIEnv;
use jni::objects::{JByteBuffer, JClass, JFloatArray};
use jni::sys::{jboolean, jint, jlong, JNI_FALSE, JNI_TRUE};

use stash_dsp::pcm::{self, Quantizer, SampleFormat};

#[repr(transparent)]
pub struct QuantizerHandle(*mut Quantizer);

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_media_native_StashDspNative_version(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    1
}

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
    sample: f32,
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
        let mut tmp = vec![0.0f32; count_usize];
        pcm::decode(src_slice, fmt, count_usize, &mut tmp).ok()?;
        env.set_float_array_region(&dst, 0, &tmp).ok()?;
        Some(())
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
        let mut tmp = vec![0.0f32; count_usize];
        env.get_float_array_region(&src, 0, &mut tmp).ok()?;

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
        let written = pcm::encode(&tmp, count_usize, fmt, dst_slice, q).ok()?;
        jint::try_from(written).ok()
    }));
    res.ok().flatten().unwrap_or(-1)
}
