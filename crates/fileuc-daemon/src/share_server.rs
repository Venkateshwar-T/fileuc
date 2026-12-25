use std::collections::HashMap;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::net::{IpAddr, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tempfile::NamedTempFile;
use zip::write::SimpleFileOptions;
use zip::ZipWriter;

#[derive(Debug, Clone, PartialEq)]
pub enum ShareServerEvent {
    ClientConnected,
    DownloadStarted,
    DownloadFinished,
    Error(String),
}

pub struct ShareServerHandle {
    pub url: String,
    pub file_name: String,
    pub file_size: u64,
    pub local_ip: IpAddr,
    pub port: u16,
    pub token: String,
    pub rx: Receiver<ShareServerEvent>,
    shutdown: Arc<AtomicBool>,
    client_streams: Arc<std::sync::Mutex<HashMap<u64, TcpStream>>>,
    thread: Option<JoinHandle<()>>,
}

impl ShareServerHandle {
    pub fn stop(&mut self) {
        self.shutdown.store(true, Ordering::SeqCst);
        if let Ok(mut streams) = self.client_streams.lock() {
            for (_, stream) in streams.drain() {
                let _ = stream.shutdown(std::net::Shutdown::Both);
            }
        }
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

impl Drop for ShareServerHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

pub fn get_local_lan_ip() -> Option<IpAddr> {
    // 1. Query UDP routing table with well-known targets
    for probe in &["8.8.8.8:80", "1.1.1.1:80", "223.5.5.5:80"] {
        if let Ok(socket) = UdpSocket::bind("0.0.0.0:0") {
            if socket.connect(probe).is_ok() {
                if let Ok(addr) = socket.local_addr() {
                    let ip = addr.ip();
                    if !ip.is_loopback() && !ip.is_unspecified() {
                        return Some(ip);
                    }
                }
            }
        }
    }

    // 2. Query Windows Wi-Fi adapter IPv4
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        if let Ok(output) = std::process::Command::new("powershell")
            .args(&[
                "-NoProfile",
                "-Command",
                "(Get-NetIPAddress -AddressFamily IPv4 -InterfaceAlias 'Wi-Fi*' -ErrorAction SilentlyContinue | Select-Object -ExpandProperty IPAddress -First 1)",
            ])
            .creation_flags(0x08000000)
            .output()
        {
            if output.status.success() {
                let s = String::from_utf8_lossy(&output.stdout).trim().to_string();
                if let Ok(ip) = s.parse::<IpAddr>() {
                    if !ip.is_loopback() {
                        return Some(ip);
                    }
                }
            }
        }

        // 3. Fallback: query any active non-loopback IPv4 connection
        if let Ok(output) = std::process::Command::new("powershell")
            .args(&[
                "-NoProfile",
                "-Command",
                "(Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue | Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } | Select-Object -ExpandProperty IPAddress -First 1)",
            ])
            .creation_flags(0x08000000)
            .output()
        {
            if output.status.success() {
                let s = String::from_utf8_lossy(&output.stdout).trim().to_string();
                if let Ok(ip) = s.parse::<IpAddr>() {
                    if !ip.is_loopback() {
                        return Some(ip);
                    }
                }
            }
        }
    }

    None
}

pub fn generate_token() -> String {
    #[link(name = "advapi32")]
    extern "system" {
        #[link_name = "SystemFunction036"]
        fn RtlGenRandom(buffer: *mut u8, length: u32) -> u8;
    }

    static FALLBACK_SEQ: AtomicU64 = AtomicU64::new(1);

    let mut bytes = [0u8; 16];
    let success = unsafe { RtlGenRandom(bytes.as_mut_ptr(), bytes.len() as u32) };
    if success != 0 {
        bytes.iter().map(|b| format!("{:02x}", b)).collect()
    } else {
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let seq = FALLBACK_SEQ.fetch_add(1, Ordering::Relaxed) as u128;
        let pid = std::process::id() as u128;
        let mixed = now ^ (seq << 64) ^ (pid << 32) ^ 0x5a5a_a5a5_c3c3_3c3c_5a5a_a5a5_c3c3_3c3c;
        format!("{:032x}", mixed)
    }
}

pub fn constant_time_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let max_len = ab.len().max(bb.len());
    let mut diff = ab.len() ^ bb.len();
    for i in 0..max_len {
        let x = ab.get(i).copied().unwrap_or(0);
        let y = bb.get(i).copied().unwrap_or(0);
        diff |= (x ^ y) as usize;
    }
    diff == 0
}

pub(crate) fn bind_local_listener() -> Result<(IpAddr, TcpListener, u16), String> {
    let local_ip = get_local_lan_ip().unwrap_or(IpAddr::V4(std::net::Ipv4Addr::new(127, 0, 0, 1)));
    let listener = TcpListener::bind("0.0.0.0:0")
        .map_err(|e| format!("Failed to bind TCP listener: {}", e))?;
    listener
        .set_nonblocking(true)
        .map_err(|e| format!("Failed to set nonblocking: {}", e))?;
    let port = listener
        .local_addr()
        .map(|a| a.port())
        .map_err(|e| format!("Failed to get local port: {}", e))?;
    Ok((local_ip, listener, port))
}

#[derive(Clone)]
enum SharePayload {
    File {
        target_path: PathBuf,
        display_name: String,
        file_size: u64,
        _temp_guard: Arc<Option<NamedTempFile>>,
    },
    Text {
        content: Arc<String>,
        display_name: String,
        is_link: bool,
    },
}

pub fn start_share_server(files: &[PathBuf]) -> Result<ShareServerHandle, String> {
    if files.is_empty() {
        return Err("No files specified for sharing".to_string());
    }

    // Prepare shared file (direct single file or zip package)
    let (target_path, display_name, file_size, temp_guard) = if files.len() == 1 {
        let path = &files[0];
        let meta = std::fs::metadata(path).map_err(|e| format!("Cannot read file: {}", e))?;
        let name = path
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_else(|| "shared_file".to_string());
        (path.clone(), name, meta.len(), None)
    } else {
        let mut temp_file = NamedTempFile::new().map_err(|e| format!("Temp file error: {}", e))?;
        {
            let mut zip = ZipWriter::new(&mut temp_file);
            let options = SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Deflated);

            for f in files {
                if let Ok(mut src) = File::open(f) {
                    let name = f
                        .file_name()
                        .map(|s| s.to_string_lossy().to_string())
                        .unwrap_or_else(|| "file".to_string());
                    if zip.start_file(&name, options).is_ok() {
                        let _ = std::io::copy(&mut src, &mut zip);
                    }
                }
            }
            zip.finish().map_err(|e| format!("Zip error: {}", e))?;
        }
        let size = temp_file.as_file().metadata().map(|m| m.len()).unwrap_or(0);
        let path = temp_file.path().to_path_buf();
        (path, "Shared_Files.zip".to_string(), size, Some(temp_file))
    };

    let payload = SharePayload::File {
        target_path,
        display_name: display_name.clone(),
        file_size,
        _temp_guard: Arc::new(temp_guard),
    };
    start_server_with_payload(payload, display_name, file_size)
}

pub fn start_text_share_server(text: &str, is_link: bool) -> Result<ShareServerHandle, String> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return Err("Cannot share empty clipboard text".to_string());
    }
    let display_name = if is_link {
        "Clipboard Link".to_string()
    } else {
        "Clipboard Text".to_string()
    };
    let byte_len = text.len() as u64;
    let payload = SharePayload::Text {
        content: Arc::new(text.to_string()),
        display_name: display_name.clone(),
        is_link,
    };
    start_server_with_payload(payload, display_name, byte_len)
}

fn start_server_with_payload(
    payload: SharePayload,
    display_name: String,
    file_size: u64,
) -> Result<ShareServerHandle, String> {
    let (local_ip, listener, port) = bind_local_listener()?;
    let token = generate_token();
    let url = format!("http://{}:{}/s/{}", local_ip, port, token);

    let (tx, rx) = mpsc::channel();
    let shutdown = Arc::new(AtomicBool::new(false));
    let shutdown_clone = shutdown.clone();
    let token_clone = token.clone();

    let client_streams = Arc::new(std::sync::Mutex::new(HashMap::<u64, TcpStream>::new()));
    let client_streams_clone = client_streams.clone();
    let stream_id_counter = Arc::new(AtomicU64::new(1));
    let active_connections = Arc::new(AtomicUsize::new(0));

    let thread = thread::spawn(move || {
        while !shutdown_clone.load(Ordering::Relaxed) {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    const MAX_CONCURRENT_CLIENTS: usize = 8;
                    if active_connections.load(Ordering::Relaxed) >= MAX_CONCURRENT_CLIENTS {
                        let _ = stream.set_nonblocking(false);
                        let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
                        let _ = stream.write_all(b"HTTP/1.1 503 Service Unavailable\r\nRetry-After: 5\r\nContent-Length: 11\r\nConnection: close\r\n\r\nServer Busy");
                        let _ = stream.flush();
                        let _ = stream.shutdown(std::net::Shutdown::Write);
                        continue;
                    }

                    active_connections.fetch_add(1, Ordering::Relaxed);
                    let stream_id = stream_id_counter.fetch_add(1, Ordering::Relaxed);

                    let _ = stream.set_nonblocking(false);
                    if let Ok(cloned_sock) = stream.try_clone() {
                        let _ = cloned_sock.set_nonblocking(false);
                        if let Ok(mut lock) = client_streams_clone.lock() {
                            lock.insert(stream_id, cloned_sock);
                        }
                    }
                    let payload_sub = payload.clone();
                    let tok = token_clone.clone();
                    let tx_sub = tx.clone();
                    let streams_for_worker = client_streams_clone.clone();
                    let counter_for_worker = active_connections.clone();

                    thread::spawn(move || {
                        struct StreamGuard {
                            id: u64,
                            streams: Arc<std::sync::Mutex<HashMap<u64, TcpStream>>>,
                            counter: Arc<AtomicUsize>,
                        }
                        impl Drop for StreamGuard {
                            fn drop(&mut self) {
                                self.counter.fetch_sub(1, Ordering::Relaxed);
                                if let Ok(mut map) = self.streams.lock() {
                                    map.remove(&self.id);
                                }
                            }
                        }

                        let _guard = StreamGuard {
                            id: stream_id,
                            streams: streams_for_worker,
                            counter: counter_for_worker,
                        };

                        handle_client(&mut stream, &payload_sub, &tok, &tx_sub);
                    });
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(30));
                }
                Err(e) => {
                    let _ = tx.send(ShareServerEvent::Error(format!("Accept error: {}", e)));
                    break;
                }
            }
        }
    });

    Ok(ShareServerHandle {
        url,
        file_name: display_name,
        file_size,
        local_ip,
        port,
        token,
        rx,
        shutdown,
        client_streams,
        thread: Some(thread),
    })
}

pub fn escape_html(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for c in input.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(c),
        }
    }
    out
}

fn percent_encode_rfc5987(input: &str) -> String {
    let mut out = String::new();
    for b in input.bytes() {
        if b.is_ascii_alphanumeric()
            || matches!(
                b,
                b'!' | b'#' | b'$' | b'&' | b'+' | b'-' | b'.' | b'^' | b'_' | b'`' | b'|' | b'~'
            )
        {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

pub(crate) fn parse_byte_range(spec: &str, file_size: u64) -> Option<(u64, u64)> {
    if file_size == 0 {
        return None;
    }
    let clean = spec.trim();
    let clean = clean
        .strip_prefix("bytes=")
        .or_else(|| {
            if clean.len() >= 6 && clean[..6].eq_ignore_ascii_case("bytes=") {
                Some(&clean[6..])
            } else {
                None
            }
        })
        .unwrap_or(clean)
        .trim();

    let (first, second) = clean.split_once('-')?;
    if second.contains('-') {
        return None;
    }
    let first = first.trim();
    let second = second.trim();

    if first.is_empty() {
        let suffix = second.parse::<u64>().ok()?;
        if suffix == 0 {
            return None;
        }
        let start = file_size.saturating_sub(suffix);
        let end = file_size.saturating_sub(1);
        if start <= end {
            Some((start, end))
        } else {
            None
        }
    } else {
        let start = first.parse::<u64>().ok()?;
        if start >= file_size {
            return None;
        }
        let end = if second.is_empty() {
            file_size.saturating_sub(1)
        } else {
            second.parse::<u64>().ok()?.min(file_size.saturating_sub(1))
        };
        if start <= end {
            Some((start, end))
        } else {
            None
        }
    }
}

fn handle_client(
    stream: &mut TcpStream,
    payload: &SharePayload,
    token: &str,
    tx: &Sender<ShareServerEvent>,
) {
    let _ = stream.set_nonblocking(false);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(300)));

    let Some((request_line, headers, _leftover)) = crate::receive_server::read_http_head(stream)
    else {
        return;
    };

    let range_header = headers.get("range").and_then(|val| {
        val.find('=').map(|idx| val[idx + 1..].trim().to_string())
    });

    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }

    let method = parts[0];
    let raw_path = parts[1];
    let clean_path = raw_path.split('?').next().unwrap_or(raw_path).trim_end_matches('/');

    if clean_path == "/favicon.ico" {
        let no_content = "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n";
        let _ = stream.write_all(no_content.as_bytes());
        let _ = stream.flush();
        let _ = stream.shutdown(std::net::Shutdown::Write);
        return;
    }

    let is_share_page = clean_path
        .strip_prefix("/s/")
        .map(|t| constant_time_eq(t, token))
        .unwrap_or(false);

    if (method == "GET" || method == "HEAD") && is_share_page {
        let _ = tx.send(ShareServerEvent::ClientConnected);
        let html = match payload {
            SharePayload::File {
                display_name,
                file_size,
                ..
            } => generate_mobile_html(display_name, *file_size, token),
            SharePayload::Text {
                content,
                display_name,
                is_link,
            } => generate_text_share_html(display_name, content, *is_link, token),
        };
        let header = format!(
            "HTTP/1.1 200 OK\r\n\
            Content-Type: text/html; charset=utf-8\r\n\
            Content-Length: {}\r\n\
            X-Content-Type-Options: nosniff\r\n\
            Content-Security-Policy: default-src 'self' 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'\r\n\
            Connection: close\r\n\
            Cache-Control: no-cache, no-store\r\n\r\n",
            html.len()
        );
        if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
            let _ = stream.write_all(html.as_bytes());
        }
        let _ = stream.flush();
    } else if (method == "GET" || method == "HEAD")
        && clean_path
            .strip_prefix("/d/")
            .and_then(|rest| rest.split('/').next())
            .map(|t| constant_time_eq(t, token))
            .unwrap_or(false)
    {
        if let SharePayload::File {
            target_path,
            display_name,
            file_size,
            ..
        } = payload
        {
            let file_size = *file_size;
            let _ = tx.send(ShareServerEvent::DownloadStarted);
            let ascii_fallback: String = display_name
                .chars()
                .map(|c| {
                    if c.is_ascii_alphanumeric() || c == '.' || c == '_' || c == '-' {
                        c
                    } else {
                        '_'
                    }
                })
                .collect();
            let rfc5987_filename = percent_encode_rfc5987(display_name);

            if let Some(ref range_str) = range_header {
                if let Some((start, end)) = parse_byte_range(range_str, file_size) {
                    let content_length = end - start + 1;
                    let header = format!(
                        "HTTP/1.1 206 Partial Content\r\n\
                        Content-Type: application/octet-stream\r\n\
                        Content-Disposition: attachment; filename=\"{}\"; filename*=UTF-8''{}\r\n\
                        X-Content-Type-Options: nosniff\r\n\
                        Accept-Ranges: bytes\r\n\
                        Content-Range: bytes {}-{}/{}\r\n\
                        Content-Length: {}\r\n\
                        Connection: close\r\n\
                        Cache-Control: no-cache, no-store\r\n\r\n",
                        ascii_fallback, rfc5987_filename, start, end, file_size, content_length
                    );
                    if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
                        if let Ok(mut file) = File::open(target_path) {
                            if file.seek(SeekFrom::Start(start)).is_ok() {
                                let mut take_stream = file.take(content_length);
                                if let Ok(copied) = std::io::copy(&mut take_stream, stream) {
                                    if stream.flush().is_ok()
                                        && copied == content_length
                                        && end + 1 >= file_size
                                    {
                                        let _ = tx.send(ShareServerEvent::DownloadFinished);
                                    }
                                }
                            }
                        }
                    }
                } else {
                    let err_resp = format!(
                        "HTTP/1.1 416 Range Not Satisfiable\r\n\
                        Content-Range: bytes */{}\r\n\
                        Content-Length: 0\r\n\
                        Connection: close\r\n\r\n",
                        file_size
                    );
                    let _ = stream.write_all(err_resp.as_bytes());
                    let _ = stream.flush();
                }
            } else if let Ok(file) = File::open(target_path) {
                let header = format!(
                    "HTTP/1.1 200 OK\r\n\
                    Content-Type: application/octet-stream\r\n\
                    Content-Disposition: attachment; filename=\"{}\"; filename*=UTF-8''{}\r\n\
                    X-Content-Type-Options: nosniff\r\n\
                    Accept-Ranges: bytes\r\n\
                    Content-Length: {}\r\n\
                    Connection: close\r\n\
                    Cache-Control: no-cache, no-store\r\n\r\n",
                    ascii_fallback, rfc5987_filename, file_size
                );
                if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
                    let mut limited = file.take(file_size);
                    if let Ok(copied) = std::io::copy(&mut limited, stream) {
                        if stream.flush().is_ok() && copied == file_size {
                            let _ = tx.send(ShareServerEvent::DownloadFinished);
                        }
                    }
                }
            } else {
                let not_found = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                let _ = stream.write_all(not_found.as_bytes());
                let _ = stream.flush();
            }
        } else {
            let not_found = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            let _ = stream.write_all(not_found.as_bytes());
            let _ = stream.flush();
        }
    } else if (method == "GET" || method == "HEAD")
        && clean_path
            .strip_prefix("/api/info/")
            .map(|t| constant_time_eq(t, token))
            .unwrap_or(false)
    {
        let _ = tx.send(ShareServerEvent::ClientConnected);
        let json = match payload {
            SharePayload::File {
                display_name,
                file_size,
                ..
            } => serde_json::json!({
                "kind": "file",
                "name": display_name,
                "size": *file_size,
                "download_path": format!("/d/{}/{}", token, percent_encode_rfc5987(display_name)),
                "notify_path": format!("/api/notify/{}", token),
            })
            .to_string(),
            SharePayload::Text {
                content,
                display_name,
                is_link,
            } => serde_json::json!({
                "kind": "text",
                "title": display_name,
                "text": content.as_str(),
                "is_link": *is_link,
                "notify_path": format!("/api/notify/{}", token),
            })
            .to_string(),
        };
        let header = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nX-Content-Type-Options: nosniff\r\nContent-Length: {}\r\nCache-Control: no-cache, no-store\r\nConnection: close\r\n\r\n",
            json.len()
        );
        if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
            let _ = stream.write_all(json.as_bytes());
        }
        let _ = stream.flush();
    } else if clean_path.is_empty()
        || clean_path == "/s"
        || clean_path.starts_with("/s/")
        || clean_path == "/d"
        || clean_path.starts_with("/d/")
        || clean_path == "/api/info"
        || clean_path.starts_with("/api/info/")
    {
        let forbidden = "HTTP/1.1 403 Forbidden\r\nX-Content-Type-Options: nosniff\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        let _ = stream.write_all(forbidden.as_bytes());
        let _ = stream.flush();
    } else if method == "POST"
        && clean_path
            .strip_prefix("/api/notify/")
            .map(|t| constant_time_eq(t, token))
            .unwrap_or(false)
    {
        let _ = tx.send(ShareServerEvent::DownloadStarted);
        if matches!(payload, SharePayload::Text { .. }) {
            let _ = tx.send(ShareServerEvent::DownloadFinished);
        }
        let json = "{\"status\":\"ok\"}";
        let response = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nX-Content-Type-Options: nosniff\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
            json.len(),
            json
        );
        let _ = stream.write_all(response.as_bytes());
        let _ = stream.flush();
    } else if clean_path == "/api/notify" || clean_path.starts_with("/api/notify/") {
        let forbidden = "HTTP/1.1 403 Forbidden\r\nX-Content-Type-Options: nosniff\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        let _ = stream.write_all(forbidden.as_bytes());
        let _ = stream.flush();
    } else {
        let not_found = "HTTP/1.1 404 Not Found\r\nX-Content-Type-Options: nosniff\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        let _ = stream.write_all(not_found.as_bytes());
        let _ = stream.flush();
    }

    let _ = stream.shutdown(std::net::Shutdown::Write);
}

pub(crate) fn format_size(bytes: u64) -> String {
    if bytes < 1024 {
        format!("{} B", bytes)
    } else if bytes < 1024 * 1024 {
        format!("{:.1} KB", bytes as f64 / 1024.0)
    } else if bytes < 1024 * 1024 * 1024 {
        format!("{:.1} MB", bytes as f64 / (1024.0 * 1024.0))
    } else {
        format!("{:.2} GB", bytes as f64 / (1024.0 * 1024.0 * 1024.0))
    }
}

fn generate_mobile_html(file_name: &str, file_size: u64, token: &str) -> String {
    let size_str = format_size(file_size);
    let escaped_name = escape_html(file_name);
    let download_url = format!("/d/{}/{}", token, percent_encode_rfc5987(file_name));

    format!(r#"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>Download {escaped_name} • FileUC</title>
<style>
:root {{
  --bg: #0c0c10;
  --surface: #15151c;
  --text: #f4f4f7;
  --sub: #9898a8;
  --border: rgba(255,255,255,.11);
  --primary: #7066e0;
  --primary-hover: #6156d6;
  --success: #22c55e;
}}
@media (prefers-color-scheme: light) {{
  :root {{
    --bg: #fafafa;
    --surface: #ffffff;
    --text: #14141b;
    --sub: #626274;
    --border: rgba(17,17,24,.12);
    --primary: #7066e0;
    --primary-hover: #5d52d4;
    --success: #16a34a;
  }}
}}
* {{ box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }}
body {{
  background: var(--bg);
  color: var(--text);
  font-family: system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
  min-height: 100svh;
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: max(28px, env(safe-area-inset-top)) 22px max(32px, env(safe-area-inset-bottom));
  -webkit-font-smoothing: antialiased;
}}
main {{ width: 100%; max-width: 440px; display: flex; flex-direction: column; flex: 1; }}
.brand {{
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 22px;
  border-bottom: 1px solid var(--border);
  margin-bottom: 32px;
}}
.brand-left {{ display: flex; align-items: center; gap: 10px; }}
.brand-logo {{ width: 30px; height: 30px; flex-shrink: 0; display: block; }}
.brand-name {{ font-size: 17px; font-weight: 700; letter-spacing: -.02em; }}
.live-pill {{ display: inline-flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 500; color: var(--sub); }}
.dot {{ width: 7px; height: 7px; border-radius: 50%; background: var(--primary); }}
h1 {{
  font-size: 26px;
  font-weight: 700;
  letter-spacing: -.03em;
  line-height: 1.2;
  margin-bottom: 8px;
  word-break: break-word;
}}
.meta {{
  font-size: 14px;
  color: var(--sub);
  padding-bottom: 22px;
  border-bottom: 1px solid var(--border);
  margin-bottom: 24px;
}}
.btn {{
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  width: 100%;
  min-height: 48px;
  background: var(--primary);
  color: #fff;
  text-decoration: none;
  font-size: 14.5px;
  font-weight: 600;
  padding: 13px 18px;
  border-radius: 12px;
  border: none;
  cursor: pointer;
  transition: background-color 0.15s ease;
}}
.btn:hover {{ background: var(--primary-hover); }}
.btn:active {{ transform: scale(0.99); }}
.btn svg {{ width: 19px; height: 19px; }}
.status-pill {{
  display: none;
  margin-top: 16px;
  padding: 12px 0;
  border-top: 1px solid var(--border);
  border-bottom: 1px solid var(--border);
  color: var(--success);
  font-size: 14px;
  font-weight: 500;
}}
.footer {{
  margin-top: auto;
  padding-top: 32px;
  font-size: 12px;
  color: var(--sub);
  text-align: center;
}}
</style>
</head>
<body>
<main>
  <header class="brand">
    <div class="brand-left">
      <svg class="brand-logo" viewBox="0 0 24 24" aria-hidden="true">
        <circle cx="12" cy="12" r="11.5" style="fill:#7066e0"/>
        <path d="M6.14 9.82h5.98V6.36c0-1.14 1.03-.22 1.03-.22l5.75 5.06c.92.8.92 1.6 0 1.6l-5.75 5.06s-1.03.92-1.03-.22v-3.46H6.14c-1.04 0-1.04-1.03-1.04-1.03v-2.3s0-1.03 1.04-1.03Z" style="fill:#ffffff"/>
      </svg>
      <span class="brand-name">FileUC</span>
    </div>
    <span class="live-pill"><span class="dot"></span><span>Direct Transfer</span></span>
  </header>
  <h1>{escaped_name}</h1>
  <div class="meta">{size_str} · Ready to download</div>
  <a id="dl-btn" href="{download_url}" class="btn" onclick="startDownload()">
    <svg fill="none" stroke="currentColor" stroke-width="2.2" viewBox="0 0 24 24">
      <path stroke-linecap="round" stroke-linejoin="round" d="M4 16v1a3 3 0 003 3h10a3 3 0 003-3v-1m-4-4l-4 4m0 0l-4-4m4 4V4"></path>
    </svg>
    Download to Device
  </a>
  <div id="status-pill" class="status-pill">Download started. Check your notifications.</div>
  <div class="footer">Transferred directly with FileUC</div>
</main>
<script>
function startDownload() {{
  const pill = document.getElementById('status-pill');
  if (pill) pill.style.display = 'block';
  fetch('/api/notify/{token}', {{ method: 'POST' }}).catch(() => {{}});
}}
</script>
</body>
</html>"#, escaped_name = escaped_name, size_str = size_str, download_url = download_url, token = token)
}

fn generate_text_share_html(title: &str, content: &str, is_link: bool, token: &str) -> String {
    let escaped_title = escape_html(title);
    let escaped_content = escape_html(content);
    let char_count = content.chars().count();
    let subtitle = if is_link {
        format!("{} chars • Ready to Copy Link", char_count)
    } else {
        format!("{} chars • Clipboard Preview", char_count)
    };
    let copy_label = if is_link { "Copy Link" } else { "Copy Text" };
    let trimmed = content.trim();
    let safe_href = if is_link
        && (trimmed.starts_with("http://") || trimmed.starts_with("https://"))
    {
        Some(escape_html(trimmed))
    } else {
        None
    };
    let open_link_html = match safe_href {
        Some(ref href) => format!(
            r#"<a href="{href}" target="_blank" rel="noopener noreferrer" class="btn secondary-btn">Open Link</a>"#,
            href = href
        ),
        None => String::new(),
    };

    format!(r#"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>{escaped_title} • FileUC</title>
<style>
:root {{
  --bg: #0c0c10;
  --surface: #15151c;
  --text: #f4f4f7;
  --sub: #9898a8;
  --border: rgba(255,255,255,.11);
  --primary: #7066e0;
  --primary-hover: #6156d6;
  --success: #22c55e;
}}
@media (prefers-color-scheme: light) {{
  :root {{
    --bg: #fafafa;
    --surface: #ffffff;
    --text: #14141b;
    --sub: #626274;
    --border: rgba(17,17,24,.12);
    --primary: #7066e0;
    --primary-hover: #5d52d4;
    --success: #16a34a;
  }}
}}
* {{ box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }}
body {{
  background: var(--bg);
  color: var(--text);
  font-family: system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
  min-height: 100svh;
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: max(28px, env(safe-area-inset-top)) 22px max(32px, env(safe-area-inset-bottom));
  -webkit-font-smoothing: antialiased;
}}
main {{ width: 100%; max-width: 440px; display: flex; flex-direction: column; flex: 1; }}
.brand {{
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 22px;
  border-bottom: 1px solid var(--border);
  margin-bottom: 32px;
}}
.brand-left {{ display: flex; align-items: center; gap: 10px; }}
.brand-logo {{ width: 30px; height: 30px; flex-shrink: 0; display: block; }}
.brand-name {{ font-size: 17px; font-weight: 700; letter-spacing: -.02em; }}
.live-pill {{ display: inline-flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 500; color: var(--sub); }}
.dot {{ width: 7px; height: 7px; border-radius: 50%; background: var(--primary); }}
h1 {{ font-size: 26px; font-weight: 700; letter-spacing: -.03em; line-height: 1.2; margin-bottom: 8px; }}
.meta {{ font-size: 14px; color: var(--sub); margin-bottom: 20px; }}
.preview-box {{
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 12px;
  padding: 14px;
  text-align: left;
  font-size: 14px;
  line-height: 1.5;
  color: var(--text);
  max-height: 260px;
  overflow-y: auto;
  white-space: pre-wrap;
  word-break: break-word;
  margin-bottom: 18px;
  user-select: all;
}}
.btn {{
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  width: 100%;
  min-height: 48px;
  background: var(--primary);
  color: #fff;
  text-decoration: none;
  font-size: 14.5px;
  font-weight: 600;
  padding: 13px 18px;
  border-radius: 12px;
  border: none;
  cursor: pointer;
  transition: background-color 0.15s ease;
}}
.btn:hover {{ background: var(--primary-hover); }}
.btn:active {{ transform: scale(0.99); }}
.btn.secondary-btn {{
  margin-top: 10px;
  background: transparent;
  color: var(--text);
  border: 1px solid var(--border);
}}
.btn.secondary-btn:hover {{ background: var(--surface); }}
.status-pill {{
  display: none;
  margin-top: 16px;
  padding: 12px 0;
  border-top: 1px solid var(--border);
  border-bottom: 1px solid var(--border);
  color: var(--success);
  font-size: 14px;
  font-weight: 500;
}}
.footer {{
  margin-top: auto;
  padding-top: 32px;
  font-size: 12px;
  color: var(--sub);
  text-align: center;
}}
</style>
</head>
<body>
<main>
  <header class="brand">
    <div class="brand-left">
      <svg class="brand-logo" viewBox="0 0 24 24" aria-hidden="true">
        <circle cx="12" cy="12" r="11.5" style="fill:#7066e0"/>
        <path d="M6.14 9.82h5.98V6.36c0-1.14 1.03-.22 1.03-.22l5.75 5.06c.92.8.92 1.6 0 1.6l-5.75 5.06s-1.03.92-1.03-.22v-3.46H6.14c-1.04 0-1.04-1.03-1.04-1.03v-2.3s0-1.03 1.04-1.03Z" style="fill:#ffffff"/>
      </svg>
      <span class="brand-name">FileUC</span>
    </div>
    <span class="live-pill"><span class="dot"></span><span>Direct Transfer</span></span>
  </header>
  <h1>{escaped_title}</h1>
  <div class="meta">{subtitle}</div>
  <div id="text-preview" class="preview-box">{escaped_content}</div>
  <button id="copy-btn" type="button" class="btn" onclick="copyText()">
    {copy_label}
  </button>
  {open_link_html}
  <div id="status-pill" class="status-pill">Copied to clipboard.</div>
  <div class="footer">Shared from PC via FileUC</div>
</main>
<script>
async function copyText() {{
  const el = document.getElementById('text-preview');
  const raw = el ? el.textContent : '';
  let ok = false;
  if (navigator.clipboard && window.isSecureContext) {{
    try {{
      await navigator.clipboard.writeText(raw);
      ok = true;
    }} catch {{}}
  }}
  if (!ok) {{
    const ta = document.createElement('textarea');
    ta.value = raw;
    ta.setAttribute('readonly', '');
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    ta.setSelectionRange(0, raw.length);
    try {{
      ok = document.execCommand('copy');
    }} catch {{}}
    document.body.removeChild(ta);
  }}
  const btn = document.getElementById('copy-btn');
  const pill = document.getElementById('status-pill');
  if (ok) {{
    if (btn) btn.textContent = '✓ Copied!';
    if (pill) pill.style.display = 'block';
    fetch('/api/notify/{token}', {{ method: 'POST' }}).catch(() => {{}});
  }}
}}
</script>
</body>
</html>"#,
        escaped_title = escaped_title,
        subtitle = subtitle,
        escaped_content = escaped_content,
        copy_label = copy_label,
        open_link_html = open_link_html,
        token = token
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_constant_time_eq() {
        assert!(constant_time_eq("abc123", "abc123"));
        assert!(!constant_time_eq("abc123", "abc124"));
        assert!(!constant_time_eq("abc", "abcd"));
    }

    #[test]
    fn test_text_share_server_html_and_notify() {
        let mut handle = start_text_share_server("Hello <script> & link", false).unwrap();
        let addr = format!("127.0.0.1:{}", handle.port);

        // 1. GET share page
        let mut s = TcpStream::connect(&addr).unwrap();
        let req = format!("GET /s/{} HTTP/1.1\r\nHost: localhost\r\n\r\n", handle.token);
        s.write_all(req.as_bytes()).unwrap();
        let mut resp = String::new();
        s.read_to_string(&mut resp).unwrap();

        assert!(resp.starts_with("HTTP/1.1 200 OK"));
        assert!(resp.contains("Copy Text"));
        assert!(resp.contains("Hello &lt;script&gt; &amp; link"));
        assert!(!resp.contains("Download to Device"));

        // 2. POST notify -> DownloadStarted + DownloadFinished
        let mut s2 = TcpStream::connect(&addr).unwrap();
        let notify = format!(
            "POST /api/notify/{} HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n",
            handle.token
        );
        s2.write_all(notify.as_bytes()).unwrap();
        let mut resp2 = String::new();
        s2.read_to_string(&mut resp2).unwrap();
        assert!(resp2.starts_with("HTTP/1.1 200 OK"));

        let ev1 = handle.rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let ev2 = handle.rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let ev3 = handle.rx.recv_timeout(Duration::from_secs(2)).unwrap();
        assert_eq!(ev1, ShareServerEvent::ClientConnected);
        assert_eq!(ev2, ShareServerEvent::DownloadStarted);
        assert_eq!(ev3, ShareServerEvent::DownloadFinished);

        // 3. GET /api/info returns structured JSON; wrong token returns 403
        let mut s_info = TcpStream::connect(&addr).unwrap();
        let info_req = format!("GET /api/info/{} HTTP/1.1\r\nHost: localhost\r\n\r\n", handle.token);
        s_info.write_all(info_req.as_bytes()).unwrap();
        let mut info_resp = String::new();
        s_info.read_to_string(&mut info_resp).unwrap();
        assert!(info_resp.starts_with("HTTP/1.1 200 OK"));
        let (_, json_body) = info_resp.split_once("\r\n\r\n").unwrap();
        let parsed: serde_json::Value = serde_json::from_str(json_body).unwrap();
        assert_eq!(parsed["kind"], "text");
        assert_eq!(parsed["text"], "Hello <script> & link");
        assert_eq!(parsed["is_link"], false);

        let mut s_bad = TcpStream::connect(&addr).unwrap();
        s_bad
            .write_all(b"GET /api/info/wrongtoken HTTP/1.1\r\nHost: localhost\r\n\r\n")
            .unwrap();
        let mut bad_resp = String::new();
        s_bad.read_to_string(&mut bad_resp).unwrap();
        assert!(bad_resp.starts_with("HTTP/1.1 403 Forbidden"));

        // Unauthenticated GET / and GET /s must also return 403 Forbidden
        let mut s_root = TcpStream::connect(&addr).unwrap();
        s_root.write_all(b"GET / HTTP/1.1\r\nHost: localhost\r\n\r\n").unwrap();
        let mut root_resp = String::new();
        s_root.read_to_string(&mut root_resp).unwrap();
        assert!(root_resp.starts_with("HTTP/1.1 403 Forbidden"));

        let mut s_bare = TcpStream::connect(&addr).unwrap();
        s_bare.write_all(b"GET /s HTTP/1.1\r\nHost: localhost\r\n\r\n").unwrap();
        let mut bare_resp = String::new();
        s_bare.read_to_string(&mut bare_resp).unwrap();
        assert!(bare_resp.starts_with("HTTP/1.1 403 Forbidden"));

        handle.stop();
    }

    #[test]
    fn test_parse_byte_range_edge_cases() {
        assert_eq!(parse_byte_range("bytes=-0", 100), None);
        assert_eq!(parse_byte_range("bytes=--5", 100), None);
        assert_eq!(parse_byte_range("bytes=-10", 100), Some((90, 99)));
        assert_eq!(parse_byte_range("bytes=0-9", 100), Some((0, 9)));
        assert_eq!(parse_byte_range("bytes=95-", 100), Some((95, 99)));
        assert_eq!(parse_byte_range("bytes=100-", 100), None);
        assert_eq!(parse_byte_range("bytes=10-5", 100), None);
        assert_eq!(parse_byte_range("bytes=0-0", 0), None);
    }
}
