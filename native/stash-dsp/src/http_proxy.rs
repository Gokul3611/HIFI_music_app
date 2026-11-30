//! Native HTTP/1.1 range-request file streamer for CastMediaServer.
//!
//! Serves local audio & artwork files directly from Rust (`std::net::TcpListener`)
//! with 64 KB zero-allocation transfer buffers, eliminating JVM `DataSource` and
//! `ByteArray` heap churn when casting local files.

use std::collections::HashMap;
use std::fs::File;
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

#[derive(Clone)]
struct LocalEntry {
    path: PathBuf,
    mime: String,
    length: u64,
}

/// Native local HTTP file server for cast speakers.
pub struct LocalCastHttpServer {
    entries: Arc<Mutex<HashMap<String, LocalEntry>>>,
    running: Arc<AtomicBool>,
    port: u16,
    accept_thread: Option<JoinHandle<()>>,
}

impl LocalCastHttpServer {
    /// Starts listening on `bind_ip:0` with a 128-bit hex token.
    pub fn start(bind_ip: &str, token: String) -> Result<Self, String> {
        let addr: SocketAddr = format!("{bind_ip}:0")
            .parse()
            .map_err(|e| format!("Invalid bind IP: {e}"))?;
        let listener = TcpListener::bind(addr).map_err(|e| format!("Bind failed: {e}"))?;
        let port = listener
            .local_addr()
            .map_err(|e| format!("Local addr failed: {e}"))?
            .port();
        let _ = listener.set_nonblocking(true);

        let entries = Arc::new(Mutex::new(HashMap::new()));
        let running = Arc::new(AtomicBool::new(true));

        let entries_bg = Arc::clone(&entries);
        let running_bg = Arc::clone(&running);

        let accept_thread = thread::Builder::new()
            .name("stash-cast-http".to_string())
            .spawn(move || {
                while running_bg.load(Ordering::Acquire) {
                    match listener.accept() {
                        Ok((stream, _)) => {
                            let entries_c = Arc::clone(&entries_bg);
                            let token_c = token.clone();
                            thread::spawn(move || {
                                handle_client(stream, &token_c, &entries_c);
                            });
                        }
                        Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                            thread::sleep(Duration::from_millis(15));
                        }
                        Err(_) => break,
                    }
                }
            })
            .map_err(|e| format!("Thread spawn failed: {e}"))?;

        Ok(Self {
            entries,
            running,
            port,
            accept_thread: Some(accept_thread),
        })
    }

    pub const fn port(&self) -> u16 {
        self.port
    }

    /// Registers a local file path under `key`, returning true on success.
    pub fn register_file(&self, key: String, path: PathBuf, mime: String) -> bool {
        let Ok(meta) = std::fs::metadata(&path) else {
            return false;
        };
        let mut map = self.entries.lock().unwrap_or_else(|e| e.into_inner());
        map.insert(
            key,
            LocalEntry {
                path,
                mime,
                length: meta.len(),
            },
        );
        true
    }

    pub fn stop(&mut self) {
        self.running.store(false, Ordering::Release);
        if let Some(h) = self.accept_thread.take() {
            let _ = h.join();
        }
    }
}

impl Drop for LocalCastHttpServer {
    fn drop(&mut self) {
        self.stop();
    }
}

fn handle_client(mut stream: TcpStream, expected_token: &str, entries: &Mutex<HashMap<String, LocalEntry>>) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_nodelay(true);

    let Ok(clone) = stream.try_clone() else {
        return;
    };
    let mut reader = BufReader::new(clone);
    let mut request_line = String::new();
    if reader.read_line(&mut request_line).is_err() {
        return;
    }

    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("");
    if method != "GET" && method != "HEAD" {
        let _ = stream.write_all(b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n");
        return;
    }

    let mut range_header: Option<String> = None;
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line).is_err() || line.trim().is_empty() {
            break;
        }
        if let Some((k, v)) = line.split_once(':')
            && k.trim().eq_ignore_ascii_case("range")
        {
            range_header = Some(v.trim().to_string());
        }
    }

    // Expected path: `/<token>/m/<key>` or `/<token>/a/<key>`
    let trimmed = path.trim_start_matches('/');
    let mut segs = trimmed.splitn(3, '/');
    let tok = segs.next().unwrap_or("");
    let _kind = segs.next().unwrap_or("");
    let key = segs.next().unwrap_or("");
    if tok != expected_token || key.is_empty() {
        let _ = stream.write_all(b"HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n");
        return;
    }

    let entry = {
        let map = entries.lock().unwrap_or_else(|e| e.into_inner());
        map.get(key).cloned()
    };
    let Some(entry) = entry else {
        let _ = stream.write_all(b"HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n");
        return;
    };

    let Ok(mut file) = File::open(&entry.path) else {
        let _ = stream.write_all(b"HTTP/1.1 500 Internal Server Error\r\nConnection: close\r\n\r\n");
        return;
    };

    let total = entry.length;
    let (start, end, is_partial) = parse_range(range_header.as_deref(), total);
    let len = end.saturating_sub(start) + 1;

    let headers = if is_partial {
        format!(
            "HTTP/1.1 206 Partial Content\r\nContent-Type: {}\r\nContent-Length: {}\r\nContent-Range: bytes {}-{}/{}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
            entry.mime, len, start, end, total
        )
    } else {
        format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
            entry.mime, total
        )
    };
    if stream.write_all(headers.as_bytes()).is_err() || method == "HEAD" {
        return;
    }

    if file.seek(SeekFrom::Start(start)).is_err() {
        return;
    }
    let mut buf = [0u8; 65_536];
    let mut remaining = if is_partial { len } else { total };
    while remaining > 0 {
        let to_read = (remaining as usize).min(buf.len());
        match file.read(&mut buf[..to_read]) {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                if stream.write_all(&buf[..n]).is_err() {
                    break;
                }
                remaining -= n as u64;
            }
        }
    }
}

fn parse_range(header: Option<&str>, total: u64) -> (u64, u64, bool) {
    if total == 0 {
        return (0, 0, false);
    }
    let Some(h) = header else {
        return (0, total - 1, false);
    };
    let Some(spec) = h.strip_prefix("bytes=") else {
        return (0, total - 1, false);
    };
    let Some((s, e)) = spec.split_once('-') else {
        return (0, total - 1, false);
    };
    let start = s.trim().parse::<u64>().unwrap_or(0).min(total - 1);
    let end = e
        .trim()
        .parse::<u64>()
        .unwrap_or(total - 1)
        .min(total - 1)
        .max(start);
    (start, end, true)
}
