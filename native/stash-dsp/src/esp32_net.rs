//! Zero-allocation Rust TCP/UDP audio streaming engine for ESP32 Hi-Fi DACs.
//!
//! Replaces the JVM `LinkedBlockingQueue<AudioChunk>` + `ByteArray` allocations
//! with a bounded pool of reusable native buffers and a dedicated OS sender
//! thread (`std::net::TcpStream` + `std::net::UdpSocket`).

use std::collections::VecDeque;
use std::io::{BufRead, BufReader, Write};
use std::net::{IpAddr, SocketAddr, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use crate::esp32::{self, Esp32DspState};
use crate::pcm::SampleFormat;

const QUEUE_CAPACITY: usize = 64;
const CONTROL_PORT: u16 = 8889;

struct AudioPacket {
    buf: Vec<u8>,
    len: usize,
    sample_rate_hz: u32,
    flush_epoch: u64,
}

struct SharedQueue {
    pending: VecDeque<AudioPacket>,
    pool: Vec<Vec<u8>>,
    closed: bool,
}

/// Native ESP32 TCP/UDP audio streamer handle.
pub struct Esp32StreamerEngine {
    queue: Arc<(Mutex<SharedQueue>, Condvar)>,
    connected: Arc<AtomicBool>,
    generation: Arc<AtomicU64>,
    flush_epoch: Arc<AtomicU64>,
    flush_pending: Arc<AtomicBool>,
    host: Mutex<String>,
    port: Mutex<u16>,
    sender_thread: Mutex<Option<JoinHandle<()>>>,
    dsp_state: Mutex<Esp32DspState>,
}

impl Default for Esp32StreamerEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl Esp32StreamerEngine {
    pub fn new() -> Self {
        let mut pool = Vec::with_capacity(QUEUE_CAPACITY);
        for _ in 0..16 {
            pool.push(Vec::with_capacity(16_384));
        }
        Self {
            queue: Arc::new((
                Mutex::new(SharedQueue {
                    pending: VecDeque::with_capacity(QUEUE_CAPACITY),
                    pool,
                    closed: false,
                }),
                Condvar::new(),
            )),
            connected: Arc::new(AtomicBool::new(false)),
            generation: Arc::new(AtomicU64::new(0)),
            flush_epoch: Arc::new(AtomicU64::new(0)),
            flush_pending: Arc::new(AtomicBool::new(false)),
            host: Mutex::new(String::from("192.168.4.1")),
            port: Mutex::new(8888),
            sender_thread: Mutex::new(None),
            dsp_state: Mutex::new(Esp32DspState::default()),
        }
    }

    pub fn is_connected(&self) -> bool {
        self.connected.load(Ordering::Acquire)
    }

    pub fn has_capacity(&self) -> bool {
        if !self.is_connected() {
            return false;
        }
        let (lock, _) = &*self.queue;
        let guard = lock.lock().unwrap_or_else(|e| e.into_inner());
        guard.pending.len() < QUEUE_CAPACITY.saturating_sub(4)
    }

    /// Connects to the ESP32 TCP server, reads optional greeting, and spawns the native sender thread.
    ///
    /// Returns `Ok(greeting_line)` on success.
    pub fn connect(&self, host: &str, port: u16) -> Result<Option<String>, String> {
        self.disconnect();

        let addr_str = format!("{host}:{port}");
        let stream = TcpStream::connect_timeout(
            &addr_str
                .parse::<SocketAddr>()
                .or_else(|_| {
                    use std::net::ToSocketAddrs;
                    addr_str
                        .to_socket_addrs()
                        .map_err(|e| format!("DNS error: {e}"))?
                        .next()
                        .ok_or_else(|| "No address resolved".to_string())
                })?,
            Duration::from_millis(3000),
        )
        .map_err(|e| format!("TCP connect failed: {e}"))?;

        let _ = stream.set_nodelay(true);
        let _ = stream.set_write_timeout(Some(Duration::from_millis(2000)));

        // Read optional greeting line with 1.2s timeout.
        let mut greeting = None;
        let _ = stream.set_read_timeout(Some(Duration::from_millis(1200)));
        if let Ok(clone_for_read) = stream.try_clone() {
            let mut reader = BufReader::new(clone_for_read);
            let mut line = String::new();
            if reader.read_line(&mut line).is_ok() {
                let trimmed = line.trim().to_string();
                if !trimmed.is_empty() {
                    greeting = Some(trimmed);
                }
            }
        }
        let _ = stream.set_read_timeout(None);

        {
            let mut h = self.host.lock().unwrap_or_else(|e| e.into_inner());
            *h = host.to_string();
        }
        {
            let mut p = self.port.lock().unwrap_or_else(|e| e.into_inner());
            *p = port;
        }

        let conn_gen = self.generation.fetch_add(1, Ordering::AcqRel) + 1;
        {
            let (lock, cvar) = &*self.queue;
            let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
            q.pending.clear();
            q.closed = false;
            cvar.notify_all();
        }
        {
            let mut dsp = self.dsp_state.lock().unwrap_or_else(|e| e.into_inner());
            dsp.reset();
        }
        self.connected.store(true, Ordering::Release);

        let queue_arc = Arc::clone(&self.queue);
        let connected_arc = Arc::clone(&self.connected);
        let gen_arc = Arc::clone(&self.generation);
        let flush_epoch_arc = Arc::clone(&self.flush_epoch);
        let flush_pending_arc = Arc::clone(&self.flush_pending);
        let host_owned = host.to_string();

        let handle = thread::Builder::new()
            .name("esp32-rust-tx".to_string())
            .spawn(move || {
                Self::sender_loop(
                    stream,
                    host_owned,
                    conn_gen,
                    queue_arc,
                    connected_arc,
                    gen_arc,
                    flush_epoch_arc,
                    flush_pending_arc,
                );
            })
            .map_err(|e| format!("Failed to spawn sender thread: {e}"))?;

        let mut st = self.sender_thread.lock().unwrap_or_else(|e| e.into_inner());
        *st = Some(handle);

        Ok(greeting)
    }

    pub fn disconnect(&self) {
        self.generation.fetch_add(1, Ordering::AcqRel);
        self.connected.store(false, Ordering::Release);
        {
            let (lock, cvar) = &*self.queue;
            let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
            q.closed = true;
            while let Some(pkt) = q.pending.pop_front() {
                if q.pool.len() < QUEUE_CAPACITY {
                    q.pool.push(pkt.buf);
                }
            }
            cvar.notify_all();
        }
        let old = {
            let mut st = self.sender_thread.lock().unwrap_or_else(|e| e.into_inner());
            st.take()
        };
        if let Some(handle) = old {
            let _ = handle.join();
        }
    }

    pub fn clear_pending(&self) {
        self.flush_epoch.fetch_add(1, Ordering::AcqRel);
        self.flush_pending.store(true, Ordering::Release);
        {
            let mut dsp = self.dsp_state.lock().unwrap_or_else(|e| e.into_inner());
            dsp.reset();
        }
        let (lock, cvar) = &*self.queue;
        let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
        while let Some(pkt) = q.pending.pop_front() {
            if q.pool.len() < QUEUE_CAPACITY {
                q.pool.push(pkt.buf);
            }
        }
        cvar.notify_all();
    }

    /// Converts PCM directly into a pooled buffer and enqueues it for the native TCP sender.
    ///
    /// Returns `Some((bytes_written, updated_smoothed_gain))` or `None` if disconnected / dropped.
    pub fn write_pcm(
        &self,
        src: &[u8],
        format: SampleFormat,
        sample_rate_hz: u32,
        target_gain: f32,
        smoothed_gain: f32,
        unity_gain: bool,
    ) -> Option<(usize, f32)> {
        if !self.is_connected() {
            return None;
        }
        let frame_bytes = format.bytes_per_sample() * 2;
        let frame_count = src.len() / frame_bytes;
        let byte_count = frame_count * 8;
        if byte_count == 0 {
            return Some((0, smoothed_gain));
        }

        let (lock, cvar) = &*self.queue;
        let mut buf = {
            let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
            let deadline = Duration::from_millis(150);
            while q.pending.len() >= QUEUE_CAPACITY && !q.closed {
                let (guard, timeout) = cvar
                    .wait_timeout(q, deadline)
                    .unwrap_or_else(|e| e.into_inner());
                q = guard;
                if timeout.timed_out() {
                    return None;
                }
            }
            if q.closed {
                return None;
            }
            let mut b = q.pool.pop().unwrap_or_else(|| Vec::with_capacity(byte_count));
            if b.len() < byte_count {
                b.resize(byte_count, 0);
            }
            b
        };

        let (written, new_gain) = {
            let mut dsp = self.dsp_state.lock().unwrap_or_else(|e| e.into_inner());
            esp32::pack_int32_le_with_state(
                src,
                format,
                sample_rate_hz,
                &mut buf[..byte_count],
                target_gain,
                smoothed_gain,
                unity_gain,
                &mut dsp,
            )
        };
        if written == 0 {
            let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
            if q.pool.len() < QUEUE_CAPACITY {
                q.pool.push(buf);
            }
            return Some((0, new_gain));
        }

        let epoch = self.flush_epoch.load(Ordering::Acquire);
        {
            let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
            if !q.closed {
                q.pending.push_back(AudioPacket {
                    buf,
                    len: written,
                    sample_rate_hz,
                    flush_epoch: epoch,
                });
                cvar.notify_one();
            }
        }
        Some((written, new_gain))
    }

    #[allow(clippy::too_many_arguments)]
    fn sender_loop(
        mut stream: TcpStream,
        host: String,
        expected_gen: u64,
        queue: Arc<(Mutex<SharedQueue>, Condvar)>,
        connected: Arc<AtomicBool>,
        gen_arc: Arc<AtomicU64>,
        flush_epoch_arc: Arc<AtomicU64>,
        flush_pending_arc: Arc<AtomicBool>,
    ) {
        let mut configured_rate = 0_u32;
        let (lock, cvar) = &*queue;

        loop {
            if gen_arc.load(Ordering::Acquire) != expected_gen {
                break;
            }
            if flush_pending_arc.swap(false, Ordering::AcqRel) {
                let _ = Self::send_udp_command(&host, "FLUSH", 150);
                configured_rate = 0;
            }
            let packet = {
                let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
                while q.pending.is_empty() && !q.closed && !flush_pending_arc.load(Ordering::Acquire) {
                    let (guard, _) = cvar
                        .wait_timeout(q, Duration::from_millis(250))
                        .unwrap_or_else(|e| e.into_inner());
                    q = guard;
                    if gen_arc.load(Ordering::Acquire) != expected_gen {
                        return;
                    }
                }
                if q.closed || gen_arc.load(Ordering::Acquire) != expected_gen {
                    break;
                }
                if flush_pending_arc.load(Ordering::Acquire) {
                    continue;
                }
                q.pending.pop_front()
            };

            let Some(pkt) = packet else {
                continue;
            };
            if pkt.flush_epoch != flush_epoch_arc.load(Ordering::Acquire) {
                let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
                if q.pool.len() < QUEUE_CAPACITY {
                    q.pool.push(pkt.buf);
                }
                cvar.notify_one();
                continue;
            }

            if pkt.sample_rate_hz != configured_rate && pkt.sample_rate_hz > 0 {
                let cmd = format!("RATE:{}", pkt.sample_rate_hz);
                let _ = Self::send_udp_command(&host, &cmd, 500);
                configured_rate = pkt.sample_rate_hz;
            }

            let write_res = stream.write_all(&pkt.buf[..pkt.len]);
            {
                let mut q = lock.lock().unwrap_or_else(|e| e.into_inner());
                if q.pool.len() < QUEUE_CAPACITY {
                    q.pool.push(pkt.buf);
                }
                cvar.notify_one();
            }

            if write_res.is_err() {
                connected.store(false, Ordering::Release);
                break;
            }
        }
    }

    fn send_udp_command(host: &str, cmd: &str, timeout_ms: u64) -> Result<String, String> {
        let udp = UdpSocket::bind("0.0.0.0:0").map_err(|e| e.to_string())?;
        let _ = udp.set_read_timeout(Some(Duration::from_millis(timeout_ms)));
        let target: SocketAddr = if let Ok(ip) = host.parse::<IpAddr>() {
            SocketAddr::new(ip, CONTROL_PORT)
        } else {
            use std::net::ToSocketAddrs;
            format!("{host}:{CONTROL_PORT}")
                .to_socket_addrs()
                .map_err(|e| e.to_string())?
                .next()
                .ok_or_else(|| "No address".to_string())?
        };
        udp.send_to(cmd.as_bytes(), target).map_err(|e| e.to_string())?;
        let mut resp = [0u8; 128];
        let (n, _) = udp.recv_from(&mut resp).map_err(|e| e.to_string())?;
        Ok(String::from_utf8_lossy(&resp[..n]).trim().to_string())
    }
}

impl Drop for Esp32StreamerEngine {
    fn drop(&mut self) {
        self.disconnect();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;
    use std::net::TcpListener;

    #[test]
    fn streams_pcm_over_loopback_tcp_with_zero_drops() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();

        let server = thread::spawn(move || {
            let (mut conn, _) = listener.accept().unwrap();
            conn.write_all(b"HIFI_CONNECTED MODE:1\n").unwrap();
            let mut received = [0u8; 16];
            conn.read_exact(&mut received).unwrap();
            received
        });

        let engine = Esp32StreamerEngine::new();
        let greeting = engine.connect("127.0.0.1", port).unwrap();
        assert_eq!(greeting.as_deref(), Some("HIFI_CONNECTED MODE:1"));
        assert!(engine.is_connected());

        // 2 stereo INT16 frames = 8 bytes -> 16 bytes INT32 LE
        let src = [0x01u8, 0x00, 0x02, 0x00, 0x03, 0x00, 0x04, 0x00];
        let (written, _) = engine
            .write_pcm(&src, SampleFormat::Int16, 44_100, 1.0, 1.0, true)
            .unwrap();
        assert_eq!(written, 16);

        let rx = server.join().unwrap();
        assert_eq!(rx[2..4], [0x01, 0x00]);
        assert_eq!(rx[6..8], [0x02, 0x00]);
        engine.disconnect();
    }
}
