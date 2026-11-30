//! Fast native FLAC frame-end scanner matching `com.stash.core.data.audio.FlacAudioEnd`.
//!
//! Uses a 256-entry CRC-8 lookup table and reads only the metadata blocks plus
//! up to `MAX_TAIL_BYTES` at the end of the file, without decoding audio samples.

use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;

pub const MAX_TAIL_BYTES: usize = 1024 * 1024;
const MIN_TAIL_BYTES: usize = 64 * 1024;
const MAX_METADATA_BLOCKS: usize = 1024;
const STREAMINFO_BYTES: usize = 34;
const MIN_BLOCK: u32 = 16;
const MIN_HEADER_BYTES: usize = 6;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FlacLengths {
    pub sample_rate: u32,
    pub header_samples: u64,
    pub frame_samples: u64,
}

struct StreamInfo {
    max_block: u32,
    max_frame_bytes: u32,
    sample_rate: u32,
    channels: u8,
    bits_per_sample: u8,
    total_samples: u64,
    audio_start: u64,
}

struct Frame {
    at: u64,
    start_sample: u64,
    end_sample: u64,
}

const CRC8_TABLE: [u8; 256] = {
    let mut table = [0u8; 256];
    let mut i = 0;
    while i < 256 {
        let mut crc = i as u8;
        let mut bit = 0;
        while bit < 8 {
            if (crc & 0x80) != 0 {
                crc = (crc << 1) ^ 0x07;
            } else {
                crc <<= 1;
            }
            bit += 1;
        }
        table[i] = crc;
        i += 1;
    }
    table
};

#[inline]
pub fn crc8(buf: &[u8]) -> u8 {
    let mut crc = 0u8;
    for &b in buf {
        crc = CRC8_TABLE[(crc ^ b) as usize];
    }
    crc
}

pub fn read_file(path: &Path) -> Option<FlacLengths> {
    let mut file = File::open(path).ok()?;
    let length = file.metadata().ok()?.len();
    let info = read_stream_info(&mut file, length)?;
    let available = length.checked_sub(info.audio_start)?;
    if available < MIN_HEADER_BYTES as u64 {
        return None;
    }
    let wanted = if info.max_frame_bytes > 0 {
        3 * (info.max_frame_bytes as u64) + (MIN_HEADER_BYTES as u64)
    } else {
        MAX_TAIL_BYTES as u64
    };
    let window = available
        .min(wanted.clamp(MIN_TAIL_BYTES as u64, MAX_TAIL_BYTES as u64)) as usize;
    let window_start = length - (window as u64);
    file.seek(SeekFrom::Start(window_start)).ok()?;
    let mut tail = vec![0u8; window];
    file.read_exact(&mut tail).ok()?;
    let end = last_frame_end(&tail, window_start, &info)?;
    Some(FlacLengths {
        sample_rate: info.sample_rate,
        header_samples: info.total_samples,
        frame_samples: end,
    })
}

fn audio_marker_at(file: &mut File, length: u64) -> Option<u64> {
    if length < 4 {
        return None;
    }
    let head_len = length.min(10) as usize;
    let mut head = vec![0u8; head_len];
    file.seek(SeekFrom::Start(0)).ok()?;
    file.read_exact(&mut head).ok()?;

    let mut at = 0u64;
    if head.len() >= 10 && &head[0..3] == b"ID3" {
        let size = (((head[6] & 0x7F) as u64) << 21)
            | (((head[7] & 0x7F) as u64) << 14)
            | (((head[8] & 0x7F) as u64) << 7)
            | ((head[9] & 0x7F) as u64);
        let footer = if (head[5] & 0x10) != 0 { 10 } else { 0 };
        at = 10 + size + footer;
    }
    if at + 4 > length {
        return None;
    }
    let mut marker = [0u8; 4];
    file.seek(SeekFrom::Start(at)).ok()?;
    file.read_exact(&mut marker).ok()?;
    if &marker == b"fLaC" { Some(at) } else { None }
}

fn read_stream_info(file: &mut File, length: u64) -> Option<StreamInfo> {
    let mut pos = audio_marker_at(file, length)? + 4;
    let mut info: Option<StreamInfo> = None;
    let mut block_hdr = [0u8; 4];

    for block in 0..MAX_METADATA_BLOCKS {
        if pos + 4 > length {
            return None;
        }
        file.seek(SeekFrom::Start(pos)).ok()?;
        file.read_exact(&mut block_hdr).ok()?;
        let last = (block_hdr[0] & 0x80) != 0;
        let block_type = block_hdr[0] & 0x7F;
        let size = ((block_hdr[1] as u64) << 16)
            | ((block_hdr[2] as u64) << 8)
            | (block_hdr[3] as u64);

        if block == 0 {
            if block_type != 0 || size < STREAMINFO_BYTES as u64 || pos + 4 + (STREAMINFO_BYTES as u64) > length {
                return None;
            }
            let mut b = [0u8; STREAMINFO_BYTES];
            file.seek(SeekFrom::Start(pos + 4)).ok()?;
            file.read_exact(&mut b).ok()?;
            info = Some(parse_stream_info(&b)?);
        }
        pos += 4 + size;
        if pos > length {
            return None;
        }
        if last {
            return info.map(|mut s| {
                s.audio_start = pos;
                s
            });
        }
    }
    None
}

fn parse_stream_info(b: &[u8; STREAMINFO_BYTES]) -> Option<StreamInfo> {
    let max_block = ((b[2] as u32) << 8) | (b[3] as u32);
    let max_frame_bytes = ((b[7] as u32) << 16) | ((b[8] as u32) << 8) | (b[9] as u32);
    let rate = ((b[10] as u32) << 12) | ((b[11] as u32) << 4) | ((b[12] as u32) >> 4);
    let channels = ((b[12] >> 1) & 0x07) + 1;
    let bits_per_sample = (((b[12] & 0x01) << 4) | (b[13] >> 4)) + 1;
    let total_samples = (((b[13] & 0x0F) as u64) << 32)
        | ((b[14] as u64) << 24)
        | ((b[15] as u64) << 16)
        | ((b[16] as u64) << 8)
        | (b[17] as u64);
    if rate == 0 || max_block < MIN_BLOCK {
        return None;
    }
    Some(StreamInfo {
        max_block,
        max_frame_bytes,
        sample_rate: rate,
        channels,
        bits_per_sample,
        total_samples,
        audio_start: 0,
    })
}

fn last_frame_end(tail: &[u8], tail_start: u64, info: &StreamInfo) -> Option<u64> {
    let mut waiting: Vec<Frame> = Vec::new();
    let mut i = tail.len().checked_sub(2)?;
    loop {
        if tail[i] == 0xFF && (tail[i + 1] & 0xFE) == 0xF8
            && let Some(frame) = parse_frame_header(tail, i, tail_start + (i as u64), info)
        {
            if let Some(confirmed) = waiting
                .iter()
                .filter(|w| w.start_sample == frame.end_sample)
                .max_by_key(|w| w.end_sample)
            {
                return Some(confirmed.end_sample);
            }
            if frame.at == info.audio_start && frame.start_sample == 0 {
                return Some(frame.end_sample);
            }
            waiting.push(frame);
        }
        if i == 0 {
            break;
        }
        i -= 1;
    }
    None
}

fn parse_frame_header(buf: &[u8], p: usize, at: u64, info: &StreamInfo) -> Option<Frame> {
    if p + MIN_HEADER_BYTES > buf.len() {
        return None;
    }
    let variable = (buf[p + 1] & 0x01) == 1;
    let block_code = buf[p + 2] >> 4;
    let rate_code = buf[p + 2] & 0x0F;
    let channel_code = buf[p + 3] >> 4;
    let size_code = (buf[p + 3] >> 1) & 0x07;
    if (buf[p + 3] & 0x01) != 0 || block_code == 0 || rate_code == 15 || size_code == 3 {
        return None;
    }
    let channels = match channel_code {
        0..=7 => channel_code + 1,
        8..=10 => 2,
        _ => return None,
    };
    if channels != info.channels {
        return None;
    }
    let bits = match size_code {
        0 => info.bits_per_sample,
        1 => 8,
        2 => 12,
        4 => 16,
        5 => 20,
        6 => 24,
        _ => 32,
    };
    if bits != info.bits_per_sample {
        return None;
    }

    let mut q = p + 4;
    let first = buf[q];
    q += 1;
    let extra = match first {
        x if (x & 0x80) == 0 => 0,
        x if (x & 0xE0) == 0xC0 => 1,
        x if (x & 0xF0) == 0xE0 => 2,
        x if (x & 0xF8) == 0xF0 => 3,
        x if (x & 0xFC) == 0xF8 => 4,
        x if (x & 0xFE) == 0xFC => 5,
        0xFE => 6,
        _ => return None,
    };
    if !variable && extra > 5 {
        return None;
    }
    let mut number = if extra == 0 {
        first as u64
    } else {
        (first & (0x3F >> extra)) as u64
    };
    for _ in 0..extra {
        let c = *buf.get(q)?;
        q += 1;
        if (c & 0xC0) != 0x80 {
            return None;
        }
        number = (number << 6) | ((c & 0x3F) as u64);
    }

    let block_size = match block_code {
        1 => 192,
        2..=5 => 576 << (block_code - 2),
        6 => {
            let v = (*buf.get(q)? as u32) + 1;
            q += 1;
            v
        }
        7 => {
            let hi = *buf.get(q)? as u32;
            let lo = *buf.get(q + 1)? as u32;
            q += 2;
            ((hi << 8) | lo) + 1
        }
        _ => 256 << (block_code - 8),
    };
    if block_size > info.max_block {
        return None;
    }

    let rate = match rate_code {
        0 => info.sample_rate,
        1 => 88_200,
        2 => 176_400,
        3 => 192_000,
        4 => 8_000,
        5 => 16_000,
        6 => 22_050,
        7 => 24_000,
        8 => 32_000,
        9 => 44_100,
        10 => 48_000,
        11 => 96_000,
        12 => {
            let v = (*buf.get(q)? as u32) * 1_000;
            q += 1;
            v
        }
        13 => {
            let hi = *buf.get(q)? as u32;
            let lo = *buf.get(q + 1)? as u32;
            q += 2;
            (hi << 8) | lo
        }
        _ => {
            let hi = *buf.get(q)? as u32;
            let lo = *buf.get(q + 1)? as u32;
            q += 2;
            ((hi << 8) | lo) * 10
        }
    };
    if rate != info.sample_rate {
        return None;
    }

    let expected_crc = *buf.get(q)?;
    if crc8(&buf[p..q]) != expected_crc {
        return None;
    }

    let start = if variable {
        number
    } else {
        number * (info.max_block as u64)
    };
    Some(Frame {
        at,
        start_sample: start,
        end_sample: start + (block_size as u64),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crc8_matches_flac_spec_vector() {
        // Known FLAC header prefix CRC-8 check (poly 0x07).
        assert_eq!(crc8(&[0xFF, 0xF8, 0xCC, 0x1C, 0x00]), 0x56);
    }
}
