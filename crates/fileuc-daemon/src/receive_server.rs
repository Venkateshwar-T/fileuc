use crate::clipboard;
use crate::share_server::{bind_local_listener, constant_time_eq, escape_html, generate_token};
use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{BufWriter, Read, Write};
use std::net::{IpAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

const MAX_CONCURRENT_CLIENTS: usize = 4;
const MAX_UPLOAD_BYTES: u64 = 4 * 1024 * 1024 * 1024;
const MAX_FILES_PER_REQUEST: usize = 100;
pub(crate) const MAX_TEXT_BYTES: usize = 256 * 1024;
const MAX_HTTP_HEADER_BYTES: usize = 16 * 1024;
const STREAM_BUF_SIZE: usize = 64 * 1024;
const FREE_SPACE_SAFETY_MARGIN: u64 = 64 * 1024 * 1024;

pub(crate) trait HttpByteStream: Read + Write {
    fn set_read_timeout_secs(&self, secs: u64);
}

impl HttpByteStream for TcpStream {
    fn set_read_timeout_secs(&self, secs: u64) {
        let _ = self.set_read_timeout(Some(Duration::from_secs(secs)));
    }
}

static PART_SEQ: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Clone, PartialEq)]
pub enum ReceiveServerEvent {
    ClientConnected,
    UploadProgress { percent: u8 },
    FilesReceived { count: usize, first_path: PathBuf },
    TextReceived,
    Error(String),
}

pub struct ReceiveServerHandle {
    pub url: String,
    pub save_dir: PathBuf,
    pub local_ip: IpAddr,
    pub port: u16,
    pub token: String,
    pub rx: Receiver<ReceiveServerEvent>,
    shutdown: Arc<AtomicBool>,
    client_streams: Arc<Mutex<HashMap<u64, TcpStream>>>,
    thread: Option<JoinHandle<()>>,
}

impl ReceiveServerHandle {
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

impl Drop for ReceiveServerHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

pub fn start_receive_server(save_dir: PathBuf) -> Result<ReceiveServerHandle, String> {
    fs::create_dir_all(&save_dir)
        .map_err(|e| format!("Cannot create receive folder '{}': {}", save_dir.display(), e))?;

    let (local_ip, listener, port) = bind_local_listener()?;
    let token = generate_token();
    let url = format!("http://{}:{}/r/{}", local_ip, port, token);

    let (tx, rx) = mpsc::channel();
    let shutdown = Arc::new(AtomicBool::new(false));
    let shutdown_clone = shutdown.clone();
    let token_clone = token.clone();
    let save_dir_clone = save_dir.clone();

    let client_streams = Arc::new(Mutex::new(HashMap::<u64, TcpStream>::new()));
    let client_streams_clone = client_streams.clone();
    let stream_id_counter = Arc::new(AtomicU64::new(1));
    let active_connections = Arc::new(AtomicUsize::new(0));

    let thread = thread::spawn(move || {
        while !shutdown_clone.load(Ordering::Relaxed) {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    if active_connections.load(Ordering::Relaxed) >= MAX_CONCURRENT_CLIENTS {
                        let _ = stream.set_nonblocking(false);
                        let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
                        let _ = send_http_text(
                            &mut stream,
                            "503 Service Unavailable",
                            "text/plain; charset=utf-8",
                            "Server Busy",
                        );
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

                    let tok = token_clone.clone();
                    let dir = save_dir_clone.clone();
                    let tx_sub = tx.clone();
                    let streams_for_worker = client_streams_clone.clone();
                    let counter_for_worker = active_connections.clone();

                    thread::spawn(move || {
                        struct StreamGuard {
                            id: u64,
                            streams: Arc<Mutex<HashMap<u64, TcpStream>>>,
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

                        handle_client(&mut stream, &dir, &tok, &tx_sub);
                    });
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(30));
                }
                Err(e) => {
                    let _ = tx.send(ReceiveServerEvent::Error(format!("Accept error: {}", e)));
                    break;
                }
            }
        }
    });

    Ok(ReceiveServerHandle {
        url,
        save_dir,
        local_ip,
        port,
        token,
        rx,
        shutdown,
        client_streams,
        thread: Some(thread),
    })
}

pub(crate) fn send_http_text<S: Write>(
    stream: &mut S,
    status: &str,
    content_type: &str,
    body: &str,
) -> std::io::Result<()> {
    let header = format!(
        "HTTP/1.1 {status}\r\n\
         Content-Type: {content_type}\r\n\
         X-Content-Type-Options: nosniff\r\n\
         Content-Length: {}\r\n\
         Connection: close\r\n\
         Cache-Control: no-cache, no-store\r\n\r\n",
        body.len()
    );
    stream.write_all(header.as_bytes())?;
    stream.write_all(body.as_bytes())?;
    stream.flush()
}

pub(crate) fn read_http_head<S: HttpByteStream>(
    stream: &mut S,
) -> Option<(String, HashMap<String, String>, Vec<u8>)> {
    let deadline = Instant::now() + Duration::from_secs(10);
    stream.set_read_timeout_secs(5);
    let mut raw = Vec::with_capacity(2048);
    let mut chunk = [0u8; 2048];
    let mut header_end = None;

    while raw.len() < MAX_HTTP_HEADER_BYTES {
        if Instant::now() > deadline {
            return None;
        }
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => {
                raw.extend_from_slice(&chunk[..n]);
                if let Some(pos) = find_subsequence(&raw, b"\r\n\r\n") {
                    header_end = Some((pos, 4));
                    break;
                }
                if let Some(pos) = find_subsequence(&raw, b"\n\n") {
                    header_end = Some((pos, 2));
                    break;
                }
            }
            Err(_) => return None,
        }
    }
    stream.set_read_timeout_secs(30);

    let (end_pos, sep_len) = header_end?;
    let head_str = std::str::from_utf8(&raw[..end_pos]).ok()?;
    let leftover = raw[end_pos + sep_len..].to_vec();

    let mut lines = head_str.lines();
    let request_line = lines.next()?.trim().to_string();
    let mut headers = HashMap::new();
    for line in lines.take(64) {
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }

    Some((request_line, headers, leftover))
}

fn handle_client(
    stream: &mut TcpStream,
    save_dir: &Path,
    token: &str,
    tx: &Sender<ReceiveServerEvent>,
) {
    let _ = stream.set_nonblocking(false);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));

    let Some((request_line, headers, leftover)) = read_http_head(stream) else {
        return;
    };

    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let method = parts[0];
    let raw_path = parts[1];
    let clean_path = raw_path.split('?').next().unwrap_or(raw_path).trim_end_matches('/');

    if clean_path == "/favicon.ico" {
        let _ = stream.write_all(b"HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n");
        let _ = stream.flush();
        let _ = stream.shutdown(std::net::Shutdown::Write);
        return;
    }

    if (method == "GET" || method == "HEAD") && clean_path.starts_with("/r/") {
        let req_tok = clean_path.strip_prefix("/r/").unwrap_or("");
        if !constant_time_eq(req_tok, token) {
            let _ = send_http_text(stream, "403 Forbidden", "text/plain; charset=utf-8", "Forbidden");
            let _ = stream.shutdown(std::net::Shutdown::Write);
            return;
        }
        let _ = tx.send(ReceiveServerEvent::ClientConnected);
        let html = generate_receive_html(save_dir, token);
        let header = format!(
            "HTTP/1.1 200 OK\r\n\
             Content-Type: text/html; charset=utf-8\r\n\
             X-Content-Type-Options: nosniff\r\n\
             Content-Security-Policy: default-src 'self' 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'\r\n\
             Content-Length: {}\r\n\
             Connection: close\r\n\
             Cache-Control: no-cache, no-store\r\n\r\n",
            html.len()
        );
        if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
            let _ = stream.write_all(html.as_bytes());
        }
        let _ = stream.flush();
    } else if method == "POST" && clean_path.starts_with("/upload/") {
        let req_tok = clean_path.strip_prefix("/upload/").unwrap_or("");
        if !constant_time_eq(req_tok, token) {
            let _ = send_http_text(stream, "403 Forbidden", "text/plain; charset=utf-8", "Forbidden");
            let _ = stream.shutdown(std::net::Shutdown::Write);
            return;
        }
        handle_multipart_upload(stream, &headers, leftover, save_dir, tx);
    } else if method == "POST" && clean_path.starts_with("/text/") {
        let req_tok = clean_path.strip_prefix("/text/").unwrap_or("");
        if !constant_time_eq(req_tok, token) {
            let _ = send_http_text(stream, "403 Forbidden", "text/plain; charset=utf-8", "Forbidden");
            let _ = stream.shutdown(std::net::Shutdown::Write);
            return;
        }
        handle_text_receive(stream, &headers, leftover, tx);
    } else if clean_path.starts_with("/r") || clean_path.starts_with("/upload") || clean_path.starts_with("/text") {
        let _ = send_http_text(stream, "403 Forbidden", "text/plain; charset=utf-8", "Forbidden");
    } else {
        let _ = send_http_text(stream, "404 Not Found", "text/plain; charset=utf-8", "Not Found");
    }

    let _ = stream.shutdown(std::net::Shutdown::Write);
}

fn handle_text_receive(
    stream: &mut TcpStream,
    headers: &HashMap<String, String>,
    leftover: Vec<u8>,
    tx: &Sender<ReceiveServerEvent>,
) {
    let Some(content_len) = headers
        .get("content-length")
        .and_then(|v| v.parse::<usize>().ok())
    else {
        let _ = send_http_text(
            stream,
            "411 Length Required",
            "application/json",
            "{\"error\":\"Content-Length required\"}",
        );
        return;
    };

    if content_len == 0 {
        let _ = send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Text cannot be empty\"}",
        );
        return;
    }

    if content_len > MAX_TEXT_BYTES {
        let _ = send_http_text(
            stream,
            "413 Payload Too Large",
            "application/json",
            "{\"error\":\"Text exceeds 256 KB limit\"}",
        );
        return;
    }

    let mut body = Vec::with_capacity(content_len);
    let take_from_leftover = content_len.min(leftover.len());
    body.extend_from_slice(&leftover[..take_from_leftover]);

    let body_deadline = Instant::now() + Duration::from_secs(15);
    while body.len() < content_len {
        if Instant::now() > body_deadline {
            let _ = send_http_text(
                stream,
                "408 Request Timeout",
                "application/json",
                "{\"error\":\"Text upload timed out\"}",
            );
            return;
        }
        let mut tmp = [0u8; 4096];
        let to_read = (content_len - body.len()).min(tmp.len());
        match stream.read(&mut tmp[..to_read]) {
            Ok(0) => {
                let _ = send_http_text(
                    stream,
                    "400 Bad Request",
                    "application/json",
                    "{\"error\":\"Incomplete request body\"}",
                );
                return;
            }
            Ok(n) => body.extend_from_slice(&tmp[..n]),
            Err(_) => {
                let _ = send_http_text(
                    stream,
                    "400 Bad Request",
                    "application/json",
                    "{\"error\":\"Read failed\"}",
                );
                return;
            }
        }
    }

    let Ok(text) = String::from_utf8(body) else {
        let _ = send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Invalid UTF-8 text\"}",
        );
        return;
    };

    if text.trim().is_empty() {
        let _ = send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Text cannot be whitespace only\"}",
        );
        return;
    }

    if !clipboard::set_clipboard_text(&text) {
        let _ = send_http_text(
            stream,
            "500 Internal Server Error",
            "application/json",
            "{\"error\":\"Failed to update Windows clipboard\"}",
        );
        return;
    }

    let _ = tx.send(ReceiveServerEvent::TextReceived);
    let _ = send_http_text(stream, "200 OK", "application/json", "{\"ok\":true}");
}

struct PartFileGuard {
    part_path: PathBuf,
    writer: Option<BufWriter<File>>,
    committed: bool,
}

impl PartFileGuard {
    fn create_temp(dir: &Path) -> Result<Self, String> {
        let seq = PART_SEQ.fetch_add(1, Ordering::Relaxed);
        let pid = std::process::id();
        let part_path = dir.join(format!(".fileuc_recv_{}_{}.part", pid, seq));
        let file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&part_path)
            .map_err(|e| format!("Failed to create temp part file: {}", e))?;
        Ok(Self {
            part_path,
            writer: Some(BufWriter::with_capacity(STREAM_BUF_SIZE, file)),
            committed: false,
        })
    }

    fn write_all(&mut self, bytes: &[u8]) -> std::io::Result<()> {
        if let Some(ref mut w) = self.writer {
            w.write_all(bytes)?;
        }
        Ok(())
    }

    fn commit_to(mut self, dir: &Path, safe_filename: &str) -> Result<PathBuf, String> {
        if let Some(mut w) = self.writer.take() {
            w.flush().map_err(|e| format!("Flush error: {}", e))?;
        }
        for attempt in 0..1000u32 {
            let candidate = numbered_candidate_path(dir, safe_filename, attempt);
            match fs::hard_link(&self.part_path, &candidate) {
                Ok(()) => {
                    let _ = fs::remove_file(&self.part_path);
                    self.committed = true;
                    return Ok(candidate);
                }
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(_) if !candidate.exists() => match fs::rename(&self.part_path, &candidate) {
                    Ok(()) => {
                        self.committed = true;
                        return Ok(candidate);
                    }
                    Err(_) if candidate.exists() => continue,
                    Err(e) => {
                        return Err(format!("Failed to finalize file: {}", e));
                    }
                },
                Err(_) => continue,
            }
        }
        Err("Too many filename collisions in receive folder".to_string())
    }
}

impl Drop for PartFileGuard {
    fn drop(&mut self) {
        self.writer.take();
        if !self.committed {
            let _ = fs::remove_file(&self.part_path);
        }
    }
}

pub(crate) fn handle_multipart_upload<S: Read + Write>(
    stream: &mut S,
    headers: &HashMap<String, String>,
    leftover: Vec<u8>,
    save_dir: &Path,
    tx: &Sender<ReceiveServerEvent>,
) {
    let Some(content_type) = headers.get("content-type") else {
        let _ = send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Missing Content-Type\"}",
        );
        return;
    };

    let Some(boundary) = extract_boundary(content_type) else {
        let _ = send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Missing multipart boundary\"}",
        );
        return;
    };

    let expected_len = headers
        .get("content-length")
        .and_then(|v| v.parse::<u64>().ok());

    if let Some(len) = expected_len {
        if len > MAX_UPLOAD_BYTES {
            let _ = send_http_text(
                stream,
                "413 Payload Too Large",
                "application/json",
                "{\"error\":\"Upload exceeds 4 GB limit\"}",
            );
            return;
        }
        if let Some(free) = available_disk_bytes(save_dir) {
            if len.saturating_add(FREE_SPACE_SAFETY_MARGIN) > free {
                let _ = send_http_text(
                    stream,
                    "507 Insufficient Storage",
                    "application/json",
                    "{\"error\":\"Not enough free disk space\"}",
                );
                return;
            }
        }
    } else if let Some(free) = available_disk_bytes(save_dir) {
        if free < FREE_SPACE_SAFETY_MARGIN {
            let _ = send_http_text(
                stream,
                "507 Insufficient Storage",
                "application/json",
                "{\"error\":\"Not enough free disk space\"}",
            );
            return;
        }
    }

    let _ = fs::create_dir_all(save_dir);
    let mut reader = StreamSource::new(stream, leftover, expected_len);

    match stream_multipart_parts(&mut reader, &boundary, save_dir, expected_len, tx) {
        Ok(saved_paths) => {
            if saved_paths.is_empty() {
                let _ = send_http_text(
                    stream,
                    "400 Bad Request",
                    "application/json",
                    "{\"error\":\"No files found in upload\"}",
                );
                return;
            }
            let count = saved_paths.len();
            let first_path = saved_paths[0].clone();
            let _ = tx.send(ReceiveServerEvent::FilesReceived { count, first_path });
            let json = format!("{{\"ok\":true,\"count\":{}}}", count);
            let _ = send_http_text(stream, "200 OK", "application/json", &json);
        }
        Err(UploadError::PayloadTooLarge) => {
            let _ = send_http_text(
                stream,
                "413 Payload Too Large",
                "application/json",
                "{\"error\":\"Upload exceeds size or file count limit\"}",
            );
        }
        Err(UploadError::BadRequest(msg)) => {
            let json = format!("{{\"error\":\"{}\"}}", escape_json(&msg));
            let _ = send_http_text(stream, "400 Bad Request", "application/json", &json);
        }
        Err(UploadError::Io(msg)) => {
            let _ = tx.send(ReceiveServerEvent::Error(msg.clone()));
            let json = format!("{{\"error\":\"{}\"}}", escape_json(&msg));
            let _ = send_http_text(
                stream,
                "500 Internal Server Error",
                "application/json",
                &json,
            );
        }
    }
}

enum UploadError {
    PayloadTooLarge,
    BadRequest(String),
    Io(String),
}

struct StreamSource<'a, S: Read> {
    stream: &'a mut S,
    buf: Vec<u8>,
    scratch: Vec<u8>,
    bytes_received: u64,
    max_bytes: u64,
    eof: bool,
    window_start: Instant,
    window_bytes: u64,
}

impl<'a, S: Read> StreamSource<'a, S> {
    fn new(stream: &'a mut S, initial: Vec<u8>, expected_len: Option<u64>) -> Self {
        let initial_len = initial.len() as u64;
        Self {
            stream,
            buf: initial,
            scratch: vec![0u8; STREAM_BUF_SIZE],
            bytes_received: initial_len,
            max_bytes: expected_len.unwrap_or(MAX_UPLOAD_BYTES).min(MAX_UPLOAD_BYTES),
            eof: false,
            window_start: Instant::now(),
            window_bytes: 0,
        }
    }

    fn fill(&mut self) -> Result<usize, UploadError> {
        if self.eof {
            return Ok(0);
        }
        if self.bytes_received >= self.max_bytes {
            self.eof = true;
            return Ok(0);
        }

        if self.window_start.elapsed() >= Duration::from_secs(30) {
            if self.window_bytes < 16 * 1024 {
                return Err(UploadError::Io("Upload stalled or too slow".into()));
            }
            self.window_start = Instant::now();
            self.window_bytes = 0;
        }

        match self.stream.read(&mut self.scratch) {
            Ok(0) => {
                self.eof = true;
                Ok(0)
            }
            Ok(n) => {
                let next_total = self.bytes_received.saturating_add(n as u64);
                if next_total > MAX_UPLOAD_BYTES {
                    return Err(UploadError::PayloadTooLarge);
                }
                let allowed = ((self.max_bytes - self.bytes_received) as usize).min(n);
                self.buf.extend_from_slice(&self.scratch[..allowed]);
                self.bytes_received += allowed as u64;
                self.window_bytes += allowed as u64;
                Ok(allowed)
            }
            Err(e) => Err(UploadError::Io(format!("Network read error: {}", e))),
        }
    }
}

fn stream_multipart_parts<S: Read>(
    src: &mut StreamSource<'_, S>,
    boundary: &str,
    save_dir: &Path,
    expected_len: Option<u64>,
    tx: &Sender<ReceiveServerEvent>,
) -> Result<Vec<PathBuf>, UploadError> {
    let first_marker = format!("--{}", boundary).into_bytes();
    let part_marker = format!("\r\n--{}", boundary).into_bytes();

    // 1. Seek initial boundary `--{boundary}`
    loop {
        if let Some(pos) = find_subsequence(&src.buf, &first_marker) {
            let after = pos + first_marker.len();
            while src.buf.len() < after + 2 && !src.eof {
                src.fill()?;
            }
            if src.buf.len() >= after + 2 && &src.buf[after..after + 2] == b"--" {
                return Ok(Vec::new());
            }
            if src.buf.len() >= after + 2 && &src.buf[after..after + 2] == b"\r\n" {
                src.buf.drain(..after + 2);
                break;
            }
            if src.buf.len() >= after + 1 && src.buf[after] == b'\n' {
                src.buf.drain(..after + 1);
                break;
            }
            return Err(UploadError::BadRequest("Malformed multipart boundary".into()));
        }
        if src.buf.len() > 64 * 1024 {
            return Err(UploadError::BadRequest("Invalid multipart preamble".into()));
        }
        if src.fill()? == 0 {
            return Err(UploadError::BadRequest("Missing initial multipart boundary".into()));
        }
    }

    let mut saved = Vec::new();
    let mut last_pct: u8 = 0;
    let mut last_progress_emit = Instant::now();

    loop {
        // 2. Read part headers up to `\r\n\r\n`
        let header_end = loop {
            if let Some(pos) = find_subsequence(&src.buf, b"\r\n\r\n") {
                break (pos, 4);
            }
            if src.buf.len() > 8 * 1024 {
                return Err(UploadError::BadRequest("Part headers too large".into()));
            }
            if src.fill()? == 0 {
                return Err(UploadError::BadRequest("Unexpected EOF in part headers".into()));
            }
        };

        let header_bytes = src.buf[..header_end.0].to_vec();
        src.buf.drain(..header_end.0 + header_end.1);
        let header_text = String::from_utf8_lossy(&header_bytes);
        let maybe_filename = extract_part_filename(&header_text);

        let mut guard = if let Some(ref raw_name) = maybe_filename {
            if saved.len() >= MAX_FILES_PER_REQUEST {
                return Err(UploadError::PayloadTooLarge);
            }
            let safe_name = sanitize_filename(raw_name);
            Some((
                safe_name,
                PartFileGuard::create_temp(save_dir).map_err(UploadError::Io)?,
            ))
        } else {
            None
        };

        // 3. Stream part payload until next `\r\n--{boundary}` followed by `--`, `\r\n`, or `\n`
        let is_last_part = loop {
            if let Some(pos) = find_subsequence(&src.buf, &part_marker) {
                let after = pos + part_marker.len();
                while src.buf.len() < after + 2 && !src.eof {
                    src.fill()?;
                }
                let is_closing =
                    src.buf.len() >= after + 2 && &src.buf[after..after + 2] == b"--";
                let is_crlf =
                    src.buf.len() >= after + 2 && &src.buf[after..after + 2] == b"\r\n";
                let is_lf = src.buf.len() >= after + 1 && src.buf[after] == b'\n';

                if !is_closing && !is_crlf && !is_lf {
                    if let Some((_, ref mut pf)) = guard {
                        pf.write_all(&src.buf[..after.min(src.buf.len())])
                            .map_err(|e| UploadError::Io(format!("Disk write error: {}", e)))?;
                    }
                    src.buf.drain(..after.min(src.buf.len()));
                    continue;
                }

                if let Some((_, ref mut pf)) = guard {
                    pf.write_all(&src.buf[..pos])
                        .map_err(|e| UploadError::Io(format!("Disk write error: {}", e)))?;
                }
                let consume = if is_closing || is_crlf {
                    after + 2
                } else {
                    after + 1
                };
                src.buf.drain(..consume.min(src.buf.len()));

                if let Some((safe_name, pf)) = guard.take() {
                    let final_path = pf.commit_to(save_dir, &safe_name).map_err(UploadError::Io)?;
                    saved.push(final_path);
                }
                break is_closing;
            }

            // Safely flush everything except the tail that could contain a split boundary
            let keep_tail = part_marker.len() + 4;
            if src.buf.len() > keep_tail {
                let flush_len = src.buf.len() - keep_tail;
                if let Some((_, ref mut pf)) = guard {
                    pf.write_all(&src.buf[..flush_len])
                        .map_err(|e| UploadError::Io(format!("Disk write error: {}", e)))?;
                }
                src.buf.drain(..flush_len);
            }

            if let Some(total) = expected_len {
                if total > 0 {
                    let pct = ((src.bytes_received.saturating_mul(100)) / total).min(99) as u8;
                    if pct >= last_pct.saturating_add(2)
                        || last_progress_emit.elapsed() >= Duration::from_millis(250)
                    {
                        last_pct = pct;
                        last_progress_emit = Instant::now();
                        let _ = tx.send(ReceiveServerEvent::UploadProgress { percent: pct });
                    }
                }
            }

            if src.fill()? == 0 {
                return Err(UploadError::BadRequest(
                    "Upload ended before multipart terminator".into(),
                ));
            }
        };

        if is_last_part {
            let _ = tx.send(ReceiveServerEvent::UploadProgress { percent: 100 });
            break;
        }
    }

    Ok(saved)
}

fn find_subsequence(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn extract_boundary(content_type: &str) -> Option<String> {
    if !content_type
        .to_ascii_lowercase()
        .contains("multipart/form-data")
    {
        return None;
    }
    for segment in content_type.split(';') {
        let s = segment.trim();
        if let Some((k, v)) = s.split_once('=') {
            if k.trim().eq_ignore_ascii_case("boundary") {
                let b = v.trim().trim_matches('"').trim();
                if !b.is_empty() && b.len() <= 200 {
                    return Some(b.to_string());
                }
            }
        }
    }
    None
}

fn extract_part_filename(headers_block: &str) -> Option<String> {
    for line in headers_block.lines() {
        if line.to_ascii_lowercase().starts_with("content-disposition:") {
            let lower = line.to_ascii_lowercase();
            // Search delimiter- & quote-aware so `myfilename=` doesn't match and semicolons inside quotes are preserved.
            let mut search_from = 0usize;
            while let Some(rel) = lower[search_from..].find("filename=") {
                let pos = search_from + rel;
                let prev_ok = pos == 0
                    || matches!(
                        lower.as_bytes()[pos - 1],
                        b';' | b' ' | b'\t' | b':'
                    );
                if prev_ok {
                    let after = line[pos + "filename=".len()..].trim_start();
                    if let Some(quoted) = after.strip_prefix('"') {
                        if let Some(end_q) = quoted.find('"') {
                            let name = &quoted[..end_q];
                            if !name.is_empty() {
                                return Some(name.to_string());
                            }
                        }
                    } else {
                        let name = after.split(';').next().unwrap_or("").trim();
                        if !name.is_empty() {
                            return Some(name.to_string());
                        }
                    }
                }
                search_from = pos + "filename=".len();
            }
        }
    }
    None
}

pub fn sanitize_filename(raw: &str) -> String {
    let base = raw
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or("")
        .trim();

    let mut cleaned = String::with_capacity(base.len());
    for c in base.chars() {
        if c.is_control() {
            continue;
        }
        match c {
            '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' => cleaned.push('_'),
            _ => cleaned.push(c),
        }
    }

    let cleaned = cleaned.trim_end_matches(['.', ' ']).to_string();
    let cleaned = if cleaned.is_empty() || cleaned == "." || cleaned == ".." {
        "uploaded_file".to_string()
    } else {
        cleaned
    };

    // Split stem and extension (respect Windows reserved device names)
    let (stem, ext) = match cleaned.rsplit_once('.') {
        Some((s, e)) if !s.is_empty() => (s.to_string(), format!(".{}", e)),
        _ => (cleaned, String::new()),
    };

    // Check first dot-segment against Windows reserved device names (e.g. CON.tar.gz)
    let first_segment = stem.split('.').next().unwrap_or(&stem);
    let is_reserved = matches!(
        first_segment.to_ascii_uppercase().as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    );

    let safe_stem = if is_reserved {
        format!("_{}", stem)
    } else {
        stem
    };

    let truncated_stem = truncate_utf8_bytes(&safe_stem, 160);
    let truncated_ext = truncate_utf8_bytes(&ext, 24);
    let final_name = format!("{}{}", truncated_stem, truncated_ext);
    if final_name.is_empty() {
        "uploaded_file".to_string()
    } else {
        final_name
    }
}

fn truncate_utf8_bytes(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut idx = max_bytes;
    while idx > 0 && !s.is_char_boundary(idx) {
        idx -= 1;
    }
    &s[..idx]
}

fn numbered_candidate_path(dir: &Path, safe_filename: &str, attempt: u32) -> PathBuf {
    if attempt == 0 {
        return dir.join(safe_filename);
    }
    match safe_filename.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() => {
            dir.join(format!("{} ({}).{}", stem, attempt, ext))
        }
        _ => dir.join(format!("{} ({})", safe_filename, attempt)),
    }
}

fn available_disk_bytes(dir: &Path) -> Option<u64> {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        use windows::core::PCWSTR;
        use windows::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;

        let mut target = dir;
        while !target.exists() {
            target = target.parent()?;
        }
        let wide: Vec<u16> = target
            .as_os_str()
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let mut free_avail = 0u64;
        let ok = unsafe {
            GetDiskFreeSpaceExW(
                PCWSTR(wide.as_ptr()),
                Some(&mut free_avail),
                None,
                None,
            )
            .is_ok()
        };
        if ok {
            Some(free_avail)
        } else {
            None
        }
    }
    #[cfg(not(windows))]
    {
        let _ = dir;
        None
    }
}

fn escape_json(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            _ => out.push(c),
        }
    }
    out
}

fn generate_receive_html(save_dir: &Path, token: &str) -> String {
    let folder_label = save_dir
        .file_name()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "FileUC Received".to_string());
    let escaped_folder = escape_html(&folder_label);

    format!(
        r#"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>Send to PC • FileUC</title>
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
  --danger: #f87171;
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
    --danger: #dc2626;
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
h1 {{ font-size: 28px; font-weight: 700; letter-spacing: -.03em; line-height: 1.15; margin-bottom: 8px; }}
.meta {{ font-size: 14px; color: var(--sub); margin-bottom: 24px; }}
.btn {{
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  width: 100%;
  min-height: 48px;
  background: var(--primary);
  color: #fff;
  font-size: 14.5px;
  font-weight: 600;
  padding: 13px 18px;
  border-radius: 12px;
  border: none;
  cursor: pointer;
  transition: background-color 0.15s ease, opacity 0.15s ease;
}}
.btn:hover:not(:disabled) {{ background: var(--primary-hover); }}
.btn:active:not(:disabled) {{ transform: scale(0.99); }}
.btn:disabled {{ opacity: 0.45; cursor: not-allowed; }}
.progress-wrap {{
  display: none;
  margin-top: 16px;
  text-align: left;
}}
.progress-label {{
  display: flex;
  justify-content: space-between;
  font-size: 12.5px;
  color: var(--sub);
  margin-bottom: 8px;
  font-variant-numeric: tabular-nums;
}}
.progress-track {{
  width: 100%;
  height: 6px;
  background: var(--border);
  border-radius: 999px;
  overflow: hidden;
}}
.progress-fill {{
  height: 100%;
  width: 0%;
  background: var(--primary);
  border-radius: 999px;
  transition: width 0.15s linear;
}}
.divider {{
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 22px 0 18px;
  font-size: 12px;
  color: var(--sub);
}}
.divider::before, .divider::after {{
  content: "";
  flex: 1;
  height: 1px;
  background: var(--border);
}}
.note-box {{
  width: 100%;
  min-height: 92px;
  background: var(--surface);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: 12px;
  padding: 12px 14px;
  font-family: inherit;
  font-size: 14px;
  line-height: 1.45;
  resize: vertical;
  outline: none;
  margin-bottom: 12px;
  transition: border-color 0.15s ease;
}}
.note-box:focus {{ border-color: var(--primary); }}
.btn-secondary {{
  width: 100%;
  min-height: 48px;
  background: transparent;
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: 12px;
  padding: 12px 18px;
  font-family: inherit;
  font-size: 14px;
  font-weight: 600;
  cursor: pointer;
  transition: background-color 0.15s ease;
}}
.btn-secondary:hover:not(:disabled) {{ background: var(--surface); }}
.status-pill {{
  display: none;
  margin-top: 18px;
  padding: 12px 0;
  border-top: 1px solid var(--border);
  border-bottom: 1px solid var(--border);
  font-size: 14px;
  font-weight: 500;
}}
.status-ok {{ color: var(--success); }}
.status-err {{ color: var(--danger); }}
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
  <h1>Send to PC</h1>
  <div class="meta">Saving to {escaped_folder}</div>

  <input id="file-input" type="file" multiple style="display:none">
  <button id="pick-btn" type="button" class="btn" onclick="document.getElementById('file-input').click()">
    Select Files / Photos
  </button>

  <div id="progress-wrap" class="progress-wrap">
    <div class="progress-label">
      <span id="progress-text">Uploading...</span>
      <span id="progress-pct">0%</span>
    </div>
    <div class="progress-track">
      <div id="progress-fill" class="progress-fill"></div>
    </div>
  </div>

  <div class="divider">or</div>

  <textarea id="note-input" class="note-box" placeholder="Paste a link or quick note to send to your PC clipboard…"></textarea>
  <button id="note-btn" type="button" class="btn-secondary" onclick="sendNote()">Send Text to PC</button>

  <div id="status-pill" class="status-pill"></div>
  <div class="footer">Receiving directly via FileUC</div>
</main>
<script>
const TOKEN = "{token}";
const fileInput = document.getElementById('file-input');
const pickBtn = document.getElementById('pick-btn');
const noteBtn = document.getElementById('note-btn');
const progressWrap = document.getElementById('progress-wrap');
const progressFill = document.getElementById('progress-fill');
const progressText = document.getElementById('progress-text');
const progressPct = document.getElementById('progress-pct');
const statusPill = document.getElementById('status-pill');

function showStatus(msg, ok) {{
  statusPill.textContent = msg;
  statusPill.className = 'status-pill ' + (ok ? 'status-ok' : 'status-err');
  statusPill.style.display = 'block';
}}

fileInput.addEventListener('change', () => {{
  const files = fileInput.files;
  if (!files || files.length === 0) return;

  const fileCount = files.length;
  const formData = new FormData();
  for (let i = 0; i < fileCount; i++) {{
    formData.append('files', files[i], files[i].name);
  }}
  fileInput.value = '';

  pickBtn.disabled = true;
  statusPill.style.display = 'none';
  progressWrap.style.display = 'block';
  progressFill.style.width = '0%';
  progressPct.textContent = '0%';
  progressText.textContent = 'Sending ' + fileCount + (fileCount === 1 ? ' file...' : ' files...');

  const xhr = new XMLHttpRequest();
  xhr.open('POST', '/upload/' + TOKEN, true);
  xhr.upload.onprogress = (e) => {{
    if (e.lengthComputable && e.total > 0) {{
      const pct = Math.min(100, Math.round((e.loaded * 100) / e.total));
      progressFill.style.width = pct + '%';
      progressPct.textContent = pct + '%';
    }}
  }};
  xhr.onload = () => {{
    pickBtn.disabled = false;
    if (xhr.status >= 200 && xhr.status < 300) {{
      let savedCount = fileCount;
      try {{
        const data = JSON.parse(xhr.responseText);
        if (data && typeof data.count === 'number' && data.count > 0) {{
          savedCount = data.count;
        }}
      }} catch {{}}
      progressFill.style.width = '100%';
      progressPct.textContent = '100%';
      progressText.textContent = 'Sent ' + savedCount + (savedCount === 1 ? ' file' : ' files');
      showStatus('✓ Sent ' + savedCount + (savedCount === 1 ? ' file' : ' files') + ' to PC!', true);
    }} else {{
      progressText.textContent = 'Upload failed';
      let errMsg = 'Upload failed (' + xhr.status + ')';
      try {{
        const data = JSON.parse(xhr.responseText);
        if (data && data.error) errMsg = data.error;
      }} catch {{}}
      showStatus(errMsg, false);
    }}
  }};
  xhr.onerror = () => {{
    pickBtn.disabled = false;
    progressText.textContent = 'Upload failed';
    showStatus('Connection lost during upload', false);
  }};
  xhr.send(formData);
}});

async function sendNote() {{
  const ta = document.getElementById('note-input');
  const text = (ta.value || '').trim();
  if (!text) {{
    showStatus('Enter some text or a link first', false);
    return;
  }}
  noteBtn.disabled = true;
  try {{
    const res = await fetch('/text/' + TOKEN, {{
      method: 'POST',
      headers: {{ 'Content-Type': 'text/plain; charset=utf-8' }},
      body: ta.value
    }});
    if (res.ok) {{
      ta.value = '';
      showStatus('✓ Copied to PC Clipboard!', true);
    }} else {{
      let errMsg = 'Failed to send text';
      try {{
        const d = await res.json();
        if (d && d.error) errMsg = d.error;
      }} catch {{}}
      showStatus(errMsg, false);
    }}
  }} catch {{
    showStatus('Connection failed', false);
  }} finally {{
    noteBtn.disabled = false;
  }}
}}
</script>
</body>
</html>"#,
        escaped_folder = escaped_folder,
        token = token
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sanitize_filename_security() {
        assert_eq!(sanitize_filename("../../evil/..\\secret.txt"), "secret.txt");
        assert_eq!(sanitize_filename("CON.txt"), "_CON.txt");
        assert_eq!(sanitize_filename("CON.tar.gz"), "_CON.tar.gz");
        assert_eq!(sanitize_filename("nul"), "_nul");
        assert_eq!(sanitize_filename("a<b>c:d\"e|f?g*.png"), "a_b_c_d_e_f_g_.png");
        assert_eq!(sanitize_filename("   ...  "), "uploaded_file");
        assert_eq!(sanitize_filename("note.txt...   "), "note.txt");
        assert_eq!(
            extract_part_filename("Content-Disposition: form-data; name=\"files\"; filename=\"notes;final.txt\""),
            Some("notes;final.txt".to_string())
        );
    }

    #[test]
    fn test_receive_server_auth_upload_collision_and_partial_cleanup() {
        let tmp = tempfile::tempdir().unwrap();
        let mut handle = start_receive_server(tmp.path().to_path_buf()).unwrap();
        let addr = format!("127.0.0.1:{}", handle.port);

        // 1. Bad token returns 403
        {
            let mut s = TcpStream::connect(&addr).unwrap();
            s.write_all(b"GET /r/wrong_token HTTP/1.1\r\nHost: localhost\r\n\r\n").unwrap();
            let mut resp = String::new();
            s.read_to_string(&mut resp).unwrap();
            assert!(resp.starts_with("HTTP/1.1 403 Forbidden"));
        }

        // 2. Valid GET returns 200 HTML dropzone
        {
            let mut s = TcpStream::connect(&addr).unwrap();
            let req = format!("GET /r/{} HTTP/1.1\r\nHost: localhost\r\n\r\n", handle.token);
            s.write_all(req.as_bytes()).unwrap();
            let mut resp = String::new();
            s.read_to_string(&mut resp).unwrap();
            assert!(resp.starts_with("HTTP/1.1 200 OK"));
            assert!(resp.contains("Select Files / Photos"));
            assert!(resp.contains("Send Text to PC"));
            assert!(resp.contains("const fileCount = files.length;"));
            assert!(resp.contains("progressText.textContent = 'Sent ' + savedCount"));
        }

        // 3. Valid multipart upload twice -> hello.txt and hello (1).txt
        let boundary = "----FileUCTestBoundary123";
        let body = format!(
            "--{b}\r\nContent-Disposition: form-data; name=\"files\"; filename=\"../hello.txt\"\r\nContent-Type: text/plain\r\n\r\nhello world\r\n--{b}--\r\n",
            b = boundary
        );
        for expected_name in ["hello.txt", "hello (1).txt"] {
            let mut s = TcpStream::connect(&addr).unwrap();
            let req = format!(
                "POST /upload/{} HTTP/1.1\r\nHost: localhost\r\nContent-Type: multipart/form-data; boundary={}\r\nContent-Length: {}\r\n\r\n{}",
                handle.token,
                boundary,
                body.len(),
                body
            );
            s.write_all(req.as_bytes()).unwrap();
            let mut resp = String::new();
            s.read_to_string(&mut resp).unwrap();
            assert!(resp.starts_with("HTTP/1.1 200 OK"), "resp was: {resp}");
            let saved = tmp.path().join(expected_name);
            assert_eq!(fs::read_to_string(saved).unwrap(), "hello world");
        }

        // 4. Aborted multipart upload cleans up .part file
        {
            let mut s = TcpStream::connect(&addr).unwrap();
            let partial = format!(
                "--{b}\r\nContent-Disposition: form-data; name=\"files\"; filename=\"aborted.bin\"\r\nContent-Type: application/octet-stream\r\n\r\npartialbytes",
                b = boundary
            );
            let req = format!(
                "POST /upload/{} HTTP/1.1\r\nHost: localhost\r\nContent-Type: multipart/form-data; boundary={}\r\nContent-Length: 9999\r\n\r\n{}",
                handle.token,
                boundary,
                partial
            );
            s.write_all(req.as_bytes()).unwrap();
            let _ = s.shutdown(std::net::Shutdown::Both);
            drop(s);
            thread::sleep(Duration::from_millis(120));
            assert!(!tmp.path().join("aborted.bin").exists());
            let leftover_parts: Vec<_> = fs::read_dir(tmp.path())
                .unwrap()
                .filter_map(|e| e.ok())
                .filter(|e| e.file_name().to_string_lossy().ends_with(".part"))
                .collect();
            assert!(leftover_parts.is_empty(), "leftover .part files found");
        }

        // 5. Text > 256 KB returns 413
        {
            let mut s = TcpStream::connect(&addr).unwrap();
            let req = format!(
                "POST /text/{} HTTP/1.1\r\nHost: localhost\r\nContent-Length: 300000\r\n\r\n",
                handle.token
            );
            s.write_all(req.as_bytes()).unwrap();
            let mut resp = String::new();
            s.read_to_string(&mut resp).unwrap();
            assert!(resp.starts_with("HTTP/1.1 413 Payload Too Large"));
        }

        handle.stop();
    }
}
