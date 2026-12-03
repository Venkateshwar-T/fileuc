use crate::receive_server::{read_http_head, send_http_text};
use crate::share_server::{
    bind_local_listener, constant_time_eq, escape_html, format_size, generate_token,
    get_local_lan_ip, parse_byte_range,
};
use fileuc_types::qr_encode::QrCode;
use fileuc_types::MobileDownloadUiState;
use std::collections::HashMap;
use std::io::Write;
use std::net::{IpAddr, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const MAX_CONCURRENT_CLIENTS: usize = 4;
const STREAM_CHUNK_BYTES: usize = 64 * 1024;
const DEFAULT_IDLE_TTL_SECS: u64 = 600;
const GRACE_STOP_TTL_SECS: u64 = 60;

#[cfg(has_bundled_apk)]
pub const BUNDLED_APK: Option<&'static [u8]> = Some(include_bytes!(env!("FILEUC_BUNDLED_APK_PATH")));
#[cfg(not(has_bundled_apk))]
pub const BUNDLED_APK: Option<&'static [u8]> = None;

pub struct ApkServerHandle {
    pub url: String,
    pub local_ip: IpAddr,
    pub port: u16,
    pub token: String,
    pub apk_size_bytes: u64,
    pub version: String,
    qr_svg_path: String,
    qr_size: usize,
    expires_at_unix: Arc<AtomicU64>,
    shutdown: Arc<AtomicBool>,
    client_streams: Arc<Mutex<HashMap<u64, TcpStream>>>,
    thread: Option<JoinHandle<()>>,
}

impl ApkServerHandle {
    pub fn start(apk_bytes: &'static [u8], version: &str) -> Result<Self, String> {
        let (local_ip, listener, port) = bind_local_listener()?;
        let token = generate_token();
        let url = format!("http://{}:{}/app/{}", local_ip, port, token);
        let (qr_svg_path, qr_size) = QrCode::encode_text(&url)
            .map(|qr| (qr.to_svg_path(), qr.size))
            .unwrap_or_default();

        let apk_size_bytes = apk_bytes.len() as u64;
        let version_owned = version.to_string();
        let expires_at_unix = Arc::new(AtomicU64::new(now_unix() + DEFAULT_IDLE_TTL_SECS));
        let shutdown = Arc::new(AtomicBool::new(false));
        let client_streams = Arc::new(Mutex::new(HashMap::<u64, TcpStream>::new()));

        let shutdown_clone = shutdown.clone();
        let client_streams_clone = client_streams.clone();
        let token_clone = token.clone();
        let version_clone = version_owned.clone();
        let expires_clone = expires_at_unix.clone();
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
                        let ver = version_clone.clone();
                        let exp = expires_clone.clone();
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

                            handle_client(&mut stream, apk_bytes, &ver, &tok, &exp);
                        });
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(30));
                    }
                    Err(_) => break,
                }
            }
        });

        Ok(Self {
            url,
            local_ip,
            port,
            token,
            apk_size_bytes,
            version: version_owned,
            qr_svg_path,
            qr_size,
            expires_at_unix,
            shutdown,
            client_streams,
            thread: Some(thread),
        })
    }

    pub fn ui_state(&self) -> MobileDownloadUiState {
        MobileDownloadUiState {
            active: true,
            available: true,
            url: self.url.clone(),
            qr_svg_path: self.qr_svg_path.clone(),
            qr_size: self.qr_size,
            apk_size_bytes: self.apk_size_bytes,
            version: self.version.clone(),
            expires_at_unix: self.expires_at_unix.load(Ordering::Relaxed),
        }
    }

    pub fn refresh_ttl(&self) {
        self.expires_at_unix
            .store(now_unix() + DEFAULT_IDLE_TTL_SECS, Ordering::Relaxed);
    }

    pub fn schedule_grace_stop(&self) {
        let target = now_unix() + GRACE_STOP_TTL_SECS;
        let current = self.expires_at_unix.load(Ordering::Relaxed);
        if target < current {
            self.expires_at_unix.store(target, Ordering::Relaxed);
        }
    }

    pub fn is_expired(&self) -> bool {
        now_unix() >= self.expires_at_unix.load(Ordering::Relaxed)
    }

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

impl Drop for ApkServerHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

pub fn start_or_refresh(slot: &Mutex<Option<ApkServerHandle>>) {
    let Some(apk_bytes) = BUNDLED_APK else {
        write_download_state_file(&MobileDownloadUiState {
            active: false,
            available: false,
            ..Default::default()
        });
        return;
    };

    let current_ip = get_local_lan_ip();
    {
        let guard = slot.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(ref existing) = *guard {
            let same_ip = current_ip.map_or(true, |ip| ip == existing.local_ip);
            if same_ip && !existing.is_expired() {
                existing.refresh_ttl();
                write_download_state_file(&existing.ui_state());
                return;
            }
        }
    }

    let prev = {
        let mut guard = slot.lock().unwrap_or_else(|e| e.into_inner());
        guard.take()
    };
    if let Some(mut handle) = prev {
        handle.stop();
    }

    match ApkServerHandle::start(apk_bytes, env!("CARGO_PKG_VERSION")) {
        Ok(handle) => {
            write_download_state_file(&handle.ui_state());
            let mut guard = slot.lock().unwrap_or_else(|e| e.into_inner());
            *guard = Some(handle);
        }
        Err(_) => {
            clear_download_state_file();
        }
    }
}

pub fn schedule_grace_stop(slot: &Mutex<Option<ApkServerHandle>>) {
    let guard = slot.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(ref handle) = *guard {
        handle.schedule_grace_stop();
    }
}

pub fn cleanup_if_expired(slot: &Mutex<Option<ApkServerHandle>>) {
    let expired_handle = {
        let mut guard = slot.lock().unwrap_or_else(|e| e.into_inner());
        if guard.as_ref().is_some_and(ApkServerHandle::is_expired) {
            guard.take()
        } else {
            None
        }
    };
    if let Some(mut handle) = expired_handle {
        handle.stop();
        clear_download_state_file();
    }
}

pub fn shutdown_and_clear(slot: &Mutex<Option<ApkServerHandle>>) {
    let handle = {
        let mut guard = slot.lock().unwrap_or_else(|e| e.into_inner());
        guard.take()
    };
    if let Some(mut h) = handle {
        h.stop();
    }
    clear_download_state_file();
}

fn handle_client(
    stream: &mut TcpStream,
    apk_bytes: &[u8],
    version: &str,
    token: &str,
    expires_at_unix: &AtomicU64,
) {
    let _ = stream.set_nonblocking(false);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));

    let Some((request_line, headers, _)) = read_http_head(stream) else {
        return;
    };

    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let method = parts[0];
    let raw_path = parts[1];
    let clean_path = raw_path
        .split('?')
        .next()
        .unwrap_or(raw_path)
        .trim_end_matches('/');

    let portal_prefix = format!("/app/{token}");
    let is_portal = constant_time_eq(clean_path, &portal_prefix);
    let is_download = clean_path
        .strip_prefix("/app/")
        .and_then(|rest| rest.strip_suffix("/download"))
        .is_some_and(|t| constant_time_eq(t, token));

    if (method == "GET" || method == "HEAD") && is_portal {
        touch_ttl(expires_at_unix);
        let html = render_portal_html(version, apk_bytes.len() as u64, token);
        let header = format!(
            "HTTP/1.1 200 OK\r\n\
             Content-Type: text/html; charset=utf-8\r\n\
             Content-Length: {}\r\n\
             Connection: close\r\n\
             Cache-Control: no-cache, no-store\r\n\r\n",
            html.len()
        );
        if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
            let _ = stream.write_all(html.as_bytes());
        }
        let _ = stream.flush();
    } else if (method == "GET" || method == "HEAD") && is_download {
        touch_ttl(expires_at_unix);
        serve_apk_bytes(stream, method, apk_bytes, headers.get("range").map(String::as_str));
    } else {
        let _ = send_http_text(
            stream,
            "404 Not Found",
            "text/plain; charset=utf-8",
            "Not Found",
        );
    }

    let _ = stream.shutdown(std::net::Shutdown::Write);
}

fn serve_apk_bytes(
    stream: &mut TcpStream,
    method: &str,
    apk_bytes: &[u8],
    range_header: Option<&str>,
) {
    let total_len = apk_bytes.len() as u64;

    if let Some(range_spec) = range_header {
        if let Some((start, end)) = parse_byte_range(range_spec, total_len) {
            let content_len = end.saturating_sub(start).saturating_add(1);
            let header = format!(
                "HTTP/1.1 206 Partial Content\r\n\
                 Content-Type: application/vnd.android.package-archive\r\n\
                 Content-Disposition: attachment; filename=\"FileUC-Mobile.apk\"\r\n\
                 Accept-Ranges: bytes\r\n\
                 Content-Range: bytes {start}-{end}/{total_len}\r\n\
                 Content-Length: {content_len}\r\n\
                 Connection: close\r\n\
                 Cache-Control: no-cache, no-store\r\n\r\n"
            );
            if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
                write_chunked(stream, &apk_bytes[start as usize..=end as usize]);
            }
            let _ = stream.flush();
            return;
        }

        let err_resp = format!(
            "HTTP/1.1 416 Range Not Satisfiable\r\n\
             Content-Range: bytes */{total_len}\r\n\
             Content-Length: 0\r\n\
             Connection: close\r\n\r\n"
        );
        let _ = stream.write_all(err_resp.as_bytes());
        let _ = stream.flush();
        return;
    }

    let header = format!(
        "HTTP/1.1 200 OK\r\n\
         Content-Type: application/vnd.android.package-archive\r\n\
         Content-Disposition: attachment; filename=\"FileUC-Mobile.apk\"\r\n\
         Accept-Ranges: bytes\r\n\
         Content-Length: {total_len}\r\n\
         Connection: close\r\n\
         Cache-Control: no-cache, no-store\r\n\r\n"
    );
    if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
        write_chunked(stream, apk_bytes);
    }
    let _ = stream.flush();
}

fn write_chunked(stream: &mut TcpStream, bytes: &[u8]) {
    for chunk in bytes.chunks(STREAM_CHUNK_BYTES) {
        if stream.write_all(chunk).is_err() {
            break;
        }
    }
}

fn touch_ttl(expires_at_unix: &AtomicU64) {
    let min_expiry = now_unix() + DEFAULT_IDLE_TTL_SECS;
    let _ = expires_at_unix.fetch_max(min_expiry, Ordering::Relaxed);
}

fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn local_state_dir() -> PathBuf {
    fileuc_types::local_state_dir()
}

fn write_download_state_file(state: &MobileDownloadUiState) {
    let path = local_state_dir().join("mobile_download_state.json");
    if let Ok(json) = serde_json::to_vec(state) {
        let _ = fileuc_types::atomic_write_file(&path, &json);
    }
}

pub fn clear_download_state_file() {
    let path = local_state_dir().join("mobile_download_state.json");
    let empty = MobileDownloadUiState {
        active: false,
        available: BUNDLED_APK.is_some(),
        ..Default::default()
    };
    if let Ok(json) = serde_json::to_vec(&empty) {
        let _ = fileuc_types::atomic_write_file(&path, &json);
    }
}

fn render_portal_html(version: &str, size_bytes: u64, token: &str) -> String {
    let escaped_ver = escape_html(version);
    let size_str = format_size(size_bytes);
    let download_url = format!("/app/{token}/download");

    format!(
        r#"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<title>Download FileUC for Android</title>
<style>
:root {{
  --bg: #F5F6F8;
  --card: #FFFFFF;
  --text: #111827;
  --sub: #6B7280;
  --border: #E5E7EB;
  --primary: #7066E0;
  --primary-hover: #5E54D0;
  --accent-light: rgba(112, 102, 224, 0.12);
}}
@media (prefers-color-scheme: dark) {{
  :root {{
    --bg: #0F172A;
    --card: #1E293B;
    --text: #F8FAFC;
    --sub: #94A3B8;
    --border: #334155;
    --primary: #7066E0;
    --primary-hover: #8177EC;
    --accent-light: rgba(112, 102, 224, 0.20);
  }}
}}
* {{ box-sizing: border-box; margin: 0; padding: 0; }}
body {{
  background: var(--bg);
  color: var(--text);
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100vh;
  padding: 20px;
}}
.card {{
  background: var(--card);
  border: 1px solid var(--border);
  border-radius: 24px;
  padding: 32px 24px;
  width: 100%;
  max-width: 390px;
  text-align: center;
  box-shadow: 0 10px 25px -5px rgba(0, 0, 0, 0.08), 0 8px 10px -6px rgba(0, 0, 0, 0.03);
}}
.icon-box {{
  width: 68px;
  height: 68px;
  background: var(--accent-light);
  border-radius: 20px;
  display: flex;
  align-items: center;
  justify-content: center;
  margin: 0 auto 20px;
  color: var(--primary);
}}
.icon-box svg {{ width: 34px; height: 34px; }}
h1 {{
  font-size: 20px;
  font-weight: 700;
  margin-bottom: 6px;
}}
.meta {{
  font-size: 14px;
  color: var(--sub);
  margin-bottom: 24px;
}}
.btn {{
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  width: 100%;
  padding: 15px 20px;
  background: var(--primary);
  color: #FFFFFF;
  text-decoration: none;
  font-size: 15px;
  font-weight: 600;
  border-radius: 14px;
  transition: background-color 0.15s ease;
}}
.btn:hover {{ background: var(--primary-hover); }}
.steps {{
  margin-top: 22px;
  padding-top: 18px;
  border-top: 1px solid var(--border);
  font-size: 13px;
  color: var(--sub);
  line-height: 1.55;
  text-align: left;
}}
</style>
</head>
<body>
  <div class="card">
    <div class="icon-box">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
        <rect x="7" y="2" width="10" height="20" rx="2" ry="2"></rect>
        <line x1="12" y1="18" x2="12.01" y2="18"></line>
      </svg>
    </div>
    <h1>FileUC for Android</h1>
    <p class="meta">Version {escaped_ver} &bull; {size_str}</p>
    <a class="btn" href="{download_url}" download="FileUC-Mobile.apk">
      Download App
    </a>
    <div class="steps">
      1. Tap <strong>Download App</strong> above.<br>
      2. Open the downloaded file and allow installing apps from your browser if prompted.
    </div>
  </div>
</body>
</html>"#
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;

    static TEST_APK: &[u8] = b"PK\x03\x04MOCK_ANDROID_APK_PAYLOAD_1234567890";

    #[test]
    fn test_apk_portal_and_byte_range_download() {
        let mut handle = ApkServerHandle::start(TEST_APK, "0.2.0").expect("start apk server");
        let addr = format!("127.0.0.1:{}", handle.port);

        // 1. Wrong token returns 404
        let mut s_bad = TcpStream::connect(&addr).unwrap();
        write!(
            s_bad,
            "GET /app/wrongtoken HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
        )
        .unwrap();
        let mut bad_resp = String::new();
        s_bad.read_to_string(&mut bad_resp).unwrap();
        assert!(bad_resp.starts_with("HTTP/1.1 404 Not Found"));

        // 2. Valid portal page returns 200 HTML with download button
        let mut s_portal = TcpStream::connect(&addr).unwrap();
        write!(
            s_portal,
            "GET /app/{} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
            handle.token
        )
        .unwrap();
        let mut portal_resp = String::new();
        s_portal.read_to_string(&mut portal_resp).unwrap();
        assert!(portal_resp.starts_with("HTTP/1.1 200 OK"));
        assert!(portal_resp.contains("FileUC for Android"));
        assert!(portal_resp.contains(&format!("/app/{}/download", handle.token)));

        // 3. Full APK download returns exact bytes & APK content-type
        let mut s_dl = TcpStream::connect(&addr).unwrap();
        write!(
            s_dl,
            "GET /app/{}/download HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
            handle.token
        )
        .unwrap();
        let mut dl_raw = Vec::new();
        s_dl.read_to_end(&mut dl_raw).unwrap();
        let split = dl_raw
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .expect("http headers");
        let head = String::from_utf8_lossy(&dl_raw[..split]);
        let body = &dl_raw[split + 4..];
        assert!(head.starts_with("HTTP/1.1 200 OK"));
        assert!(head.contains("application/vnd.android.package-archive"));
        assert!(head.contains("filename=\"FileUC-Mobile.apk\""));
        assert_eq!(body, TEST_APK);

        // 4. Range request returns 206 Partial Content
        let mut s_range = TcpStream::connect(&addr).unwrap();
        write!(
            s_range,
            "GET /app/{}/download HTTP/1.1\r\nHost: localhost\r\nRange: bytes=0-3\r\nConnection: close\r\n\r\n",
            handle.token
        )
        .unwrap();
        let mut range_raw = Vec::new();
        s_range.read_to_end(&mut range_raw).unwrap();
        let split2 = range_raw
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .expect("range headers");
        let head2 = String::from_utf8_lossy(&range_raw[..split2]);
        let body2 = &range_raw[split2 + 4..];
        assert!(head2.starts_with("HTTP/1.1 206 Partial Content"));
        assert_eq!(body2, b"PK\x03\x04");

        handle.stop();
    }
}
