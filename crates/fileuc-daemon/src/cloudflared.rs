use std::io::{BufRead, BufReader};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

const CREATE_NO_WINDOW: u32 = 0x08000000;
const DEFAULT_CLOUDFLARED_SIZE_BYTES: u64 = 56_000_000;

pub fn get_cloudflared_dir() -> PathBuf {
    if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
        PathBuf::from(local_app_data).join("FileUC").join("bin")
    } else if let Ok(userprofile) = std::env::var("USERPROFILE") {
        PathBuf::from(userprofile)
            .join("AppData")
            .join("Local")
            .join("FileUC")
            .join("bin")
    } else {
        PathBuf::from(".").join("bin")
    }
}

pub fn get_cloudflared_path() -> PathBuf {
    get_cloudflared_dir().join("cloudflared.exe")
}

pub fn is_cloudflared_installed() -> bool {
    let path = get_cloudflared_path();
    if let Ok(meta) = std::fs::metadata(&path) {
        meta.is_file() && meta.len() > 10_000_000 // Official binary is ~50MB
    } else {
        false
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum DownloadProgress {
    Starting,
    Progress(u8),
    Completed,
    Error(String),
}

static DOWNLOAD_IN_PROGRESS: AtomicBool = AtomicBool::new(false);

fn probe_content_length(url: &str) -> Option<u64> {
    let mut cmd = Command::new("curl.exe");
    cmd.args(["-sI", "-L", "--connect-timeout", "5", "--max-time", "8", url]);
    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let output = cmd.output().ok()?;
    if !output.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&output.stdout);
    let mut found = None;
    for line in text.lines() {
        let trimmed = line.trim();
        if trimmed.to_ascii_lowercase().starts_with("content-length:") {
            if let Some(val) = trimmed.split(':').nth(1) {
                if let Ok(bytes) = val.trim().parse::<u64>() {
                    if bytes > 1_000_000 {
                        found = Some(bytes);
                    }
                }
            }
        }
    }
    found
}

pub fn start_download(tx: Sender<DownloadProgress>) -> thread::JoinHandle<Result<(), String>> {
    thread::spawn(move || {
        struct DownloadGuard;
        impl Drop for DownloadGuard {
            fn drop(&mut self) {
                DOWNLOAD_IN_PROGRESS.store(false, Ordering::SeqCst);
            }
        }

        if DOWNLOAD_IN_PROGRESS
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            let msg = "cloudflared download already in progress".to_string();
            let _ = tx.send(DownloadProgress::Error(msg.clone()));
            return Err(msg);
        }
        let _guard = DownloadGuard;

        let dir = get_cloudflared_dir();
        if let Err(e) = std::fs::create_dir_all(&dir) {
            let msg = format!("Failed to create bin dir: {}", e);
            let _ = tx.send(DownloadProgress::Error(msg.clone()));
            return Err(msg);
        }

        let target_path = get_cloudflared_path();
        if is_cloudflared_installed() {
            let _ = tx.send(DownloadProgress::Completed);
            return Ok(());
        }

        let tmp_path = dir.join(format!("cloudflared.{}.tmp", std::process::id()));
        let _ = std::fs::remove_file(&tmp_path);
        let _ = tx.send(DownloadProgress::Starting);

        let url = "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe";
        let expected_total = probe_content_length(url).unwrap_or(DEFAULT_CLOUDFLARED_SIZE_BYTES);

        let mut cmd = Command::new("curl.exe");
        cmd.arg("-L")
            .arg("-f")
            .arg("-s")
            .arg("-S")
            .arg("--connect-timeout")
            .arg("12")
            .arg("--speed-limit")
            .arg("8192")
            .arg("--speed-time")
            .arg("30")
            .arg("--max-time")
            .arg("240")
            .arg("-o")
            .arg(&tmp_path)
            .arg(url)
            .stdout(Stdio::null())
            .stderr(Stdio::piped());

        #[cfg(windows)]
        {
            cmd.creation_flags(CREATE_NO_WINDOW);
        }

        let mut child = match cmd.spawn() {
            Ok(c) => c,
            Err(e) => {
                let _ = std::fs::remove_file(&tmp_path);
                let msg = format!("Failed to invoke curl: {}", e);
                let _ = tx.send(DownloadProgress::Error(msg.clone()));
                return Err(msg);
            }
        };

        let mut stderr_handle = child.stderr.take().map(|err| {
            thread::spawn(move || {
                let mut s = String::new();
                let mut reader = BufReader::new(err);
                let _ = std::io::Read::read_to_string(&mut reader, &mut s);
                s
            })
        });

        let mut last_pct: u8 = 0;
        let dl_started = Instant::now();
        let status = loop {
            match child.try_wait() {
                Ok(Some(s)) => break Ok(s),
                Ok(None) => {
                    let bytes = std::fs::metadata(&tmp_path).map(|m| m.len()).unwrap_or(0);
                    let next_pct = if bytes > 0 {
                        ((bytes.saturating_mul(92)) / expected_total.max(1)).clamp(2, 92) as u8
                    } else if dl_started.elapsed() > Duration::from_millis(500) {
                        1
                    } else {
                        0
                    };
                    if next_pct > last_pct {
                        last_pct = next_pct;
                        let _ = tx.send(DownloadProgress::Progress(next_pct));
                    }
                    thread::sleep(Duration::from_millis(100));
                }
                Err(e) => break Err(e),
            }
        };

        let stderr_msg = stderr_handle
            .take()
            .and_then(|h| h.join().ok())
            .unwrap_or_default();

        let status = match status {
            Ok(s) => s,
            Err(e) => {
                let _ = std::fs::remove_file(&tmp_path);
                let msg = format!("Download interrupted: {}", e);
                let _ = tx.send(DownloadProgress::Error(msg.clone()));
                return Err(msg);
            }
        };

        if !status.success() {
            let _ = std::fs::remove_file(&tmp_path);
            let detail = stderr_msg.lines().last().unwrap_or("").trim();
            let msg = if detail.is_empty() {
                format!("Download failed (exit {:?})", status.code())
            } else {
                format!("Download failed: {}", detail)
            };
            let _ = tx.send(DownloadProgress::Error(msg.clone()));
            return Err(msg);
        }

        // Verify downloaded file size
        if let Ok(meta) = std::fs::metadata(&tmp_path) {
            if meta.len() < 10_000_000 {
                let _ = std::fs::remove_file(&tmp_path);
                let msg = "Downloaded file is corrupted or too small".to_string();
                let _ = tx.send(DownloadProgress::Error(msg.clone()));
                return Err(msg);
            }
        } else {
            let msg = "Downloaded file not found".to_string();
            let _ = tx.send(DownloadProgress::Error(msg.clone()));
            return Err(msg);
        }

        let _ = tx.send(DownloadProgress::Progress(95));

        // Verify Authenticode signature belongs to Cloudflare before placing binary
        #[cfg(windows)]
        {
            let mut sig_cmd = Command::new("powershell");
            sig_cmd
                .args([
                    "-NoProfile",
                    "-NonInteractive",
                    "-WindowStyle",
                    "Hidden",
                    "-Command",
                    "$s = Get-AuthenticodeSignature -LiteralPath $env:FILEUC_CF_TMP; if ($s.Status -eq 'Valid' -and $s.SignerCertificate -and $s.SignerCertificate.Subject -match 'Cloudflare') { exit 0 } else { exit 1 }",
                ])
                .env("FILEUC_CF_TMP", &tmp_path)
                .creation_flags(CREATE_NO_WINDOW);
            let sig_ok = sig_cmd.status().map(|s| s.success()).unwrap_or(false);
            if !sig_ok {
                let _ = std::fs::remove_file(&tmp_path);
                let msg = "Downloaded cloudflared failed Authenticode signature check".to_string();
                let _ = tx.send(DownloadProgress::Error(msg.clone()));
                return Err(msg);
            }
        }

        // Rename tmp to target
        if let Err(e) = std::fs::rename(&tmp_path, &target_path) {
            // Try remove and rename if target exists
            let _ = std::fs::remove_file(&target_path);
            if let Err(e2) = std::fs::rename(&tmp_path, &target_path) {
                let _ = std::fs::remove_file(&tmp_path);
                let msg = format!("Failed to save cloudflared: {} ({})", e, e2);
                let _ = tx.send(DownloadProgress::Error(msg.clone()));
                return Err(msg);
            }
        }

        let _ = tx.send(DownloadProgress::Completed);
        Ok(())
    })
}

pub struct CloudflareTunnel {
    child: Arc<Mutex<Option<Child>>>,
    pub rx_url: Receiver<Result<String, String>>,
    stopped: Arc<AtomicBool>,
}

fn find_system_ssh() -> Option<PathBuf> {
    let sys_ssh = PathBuf::from(r"C:\Windows\System32\OpenSSH\ssh.exe");
    if sys_ssh.is_file() {
        return Some(sys_ssh);
    }
    if let Ok(path_var) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let cand = dir.join("ssh.exe");
            if cand.is_file() {
                return Some(cand);
            }
        }
    }
    None
}

fn spawn_line_reader<R: std::io::Read + Send + 'static>(pipe: R) -> Receiver<Option<String>> {
    let (tx, rx) = channel();
    thread::spawn(move || {
        let mut reader = BufReader::new(pipe);
        let mut line = String::new();
        loop {
            line.clear();
            match reader.read_line(&mut line) {
                Ok(0) | Err(_) => {
                    let _ = tx.send(None);
                    break;
                }
                Ok(_) => {
                    if tx.send(Some(line.clone())).is_err() {
                        break;
                    }
                }
            }
        }
    });
    rx
}

fn drain_receiver_bg(rx: Receiver<Option<String>>, stopped: Arc<AtomicBool>) {
    thread::spawn(move || {
        while !stopped.load(Ordering::SeqCst) {
            match rx.recv_timeout(Duration::from_millis(250)) {
                Ok(Some(_)) => {}
                Ok(None) | Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => break,
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {}
            }
        }
    });
}

fn try_start_cloudflared(
    local_port: u16,
    child_ref: &Arc<Mutex<Option<Child>>>,
    stopped: &Arc<AtomicBool>,
) -> Result<String, String> {
    let exe_path = get_cloudflared_path();
    if !is_cloudflared_installed() {
        return Err("cloudflared is not installed".to_string());
    }

    let mut cmd = Command::new(&exe_path);
    cmd.arg("tunnel")
        .arg("--no-autoupdate")
        .arg("--no-prechecks")
        .arg("--edge-ip-version")
        .arg("4")
        .arg("--protocol")
        .arg("http2")
        .arg("--url")
        .arg(format!("http://127.0.0.1:{}", local_port))
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let mut child = cmd
        .spawn()
        .map_err(|e| format!("Failed to spawn cloudflared: {}", e))?;

    if stopped.load(Ordering::SeqCst) {
        let _ = child.kill();
        let _ = child.wait();
        return Err("Cancelled".to_string());
    }

    let stderr = child.stderr.take();
    let stdout = child.stdout.take();
    {
        let mut lock = child_ref.lock().unwrap_or_else(|e| e.into_inner());
        if stopped.load(Ordering::SeqCst) {
            let _ = child.kill();
            let _ = child.wait();
            return Err("Cancelled".to_string());
        }
        *lock = Some(child);
    }

    if let Some(out) = stdout {
        let out_rx = spawn_line_reader(out);
        drain_receiver_bg(out_rx, stopped.clone());
    }

    let err_rx = match stderr {
        Some(err) => spawn_line_reader(err),
        None => return Err("cloudflared stderr unavailable".to_string()),
    };

    let deadline = Instant::now() + Duration::from_secs(12);
    let mut found_url: Option<String> = None;
    let mut found_at: Option<Instant> = None;
    let mut edge_registered = false;
    let mut last_err_line: Option<String> = None;

    while !stopped.load(Ordering::SeqCst) {
        if let Some(t) = found_at {
            if edge_registered || t.elapsed() >= Duration::from_secs(3) {
                break;
            }
        } else if Instant::now() >= deadline {
            break;
        }

        match err_rx.recv_timeout(Duration::from_millis(150)) {
            Ok(Some(line)) => {
                if found_url.is_none() {
                    if let Some(url) = extract_trycloudflare_url(&line) {
                        found_url = Some(url);
                        found_at = Some(Instant::now());
                    }
                }
                if line.contains("Registered tunnel connection") {
                    edge_registered = true;
                }
                let lower = line.to_ascii_lowercase();
                if lower.contains("status 429")
                    || lower.contains("tunnelstore request failed")
                    || lower.contains("failed to request quick tunnel")
                    || lower.contains("context deadline exceeded")
                {
                    last_err_line = Some(line.trim().to_string());
                    break;
                }
            }
            Ok(None) | Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => break,
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {}
        }
    }

    if stopped.load(Ordering::SeqCst) {
        return Err("Cancelled".to_string());
    }

    if let Some(base_url) = found_url {
        drain_receiver_bg(err_rx, stopped.clone());
        for _ in 0..8 {
            if stopped.load(Ordering::SeqCst) {
                return Err("Cancelled".to_string());
            }
            thread::sleep(Duration::from_millis(100));
        }
        Ok(base_url)
    } else {
        // Kill failed/timed-out cloudflared child before trying fallback
        if let Some(mut c) = child_ref.lock().ok().and_then(|mut lock| lock.take()) {
            let _ = c.kill();
            let _ = c.wait();
        }
        Err(last_err_line.unwrap_or_else(|| "Cloudflare quick tunnel unavailable".to_string()))
    }
}

fn try_start_localhost_run(
    local_port: u16,
    child_ref: &Arc<Mutex<Option<Child>>>,
    stopped: &Arc<AtomicBool>,
) -> Result<String, String> {
    let ssh_path =
        find_system_ssh().ok_or_else(|| "Fallback SSH tunnel client not found".to_string())?;

    let mut cmd = Command::new(&ssh_path);
    cmd.args([
        "-o",
        "StrictHostKeyChecking=no",
        "-o",
        "UserKnownHostsFile=NUL",
        "-o",
        "BatchMode=yes",
        "-o",
        "ConnectTimeout=10",
        "-o",
        "ServerAliveInterval=15",
        "-o",
        "ExitOnForwardFailure=yes",
        "-T",
        "-R",
        &format!("80:127.0.0.1:{}", local_port),
        "nokey@localhost.run",
        "--",
        "--output",
        "json",
    ])
    .stdout(Stdio::piped())
    .stderr(Stdio::piped());

    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let mut child = cmd
        .spawn()
        .map_err(|e| format!("Failed to start fallback tunnel: {}", e))?;

    if stopped.load(Ordering::SeqCst) {
        let _ = child.kill();
        let _ = child.wait();
        return Err("Cancelled".to_string());
    }

    let stdout = child.stdout.take();
    let stderr = child.stderr.take();
    {
        let mut lock = child_ref.lock().unwrap_or_else(|e| e.into_inner());
        if stopped.load(Ordering::SeqCst) {
            let _ = child.kill();
            let _ = child.wait();
            return Err("Cancelled".to_string());
        }
        *lock = Some(child);
    }

    if let Some(err) = stderr {
        let err_rx = spawn_line_reader(err);
        drain_receiver_bg(err_rx, stopped.clone());
    }

    let out_rx = match stdout {
        Some(out) => spawn_line_reader(out),
        None => return Err("Fallback tunnel stdout unavailable".to_string()),
    };

    let deadline = Instant::now() + Duration::from_secs(14);
    let mut found_url: Option<String> = None;

    while !stopped.load(Ordering::SeqCst) && Instant::now() < deadline {
        match out_rx.recv_timeout(Duration::from_millis(150)) {
            Ok(Some(line)) => {
                if let Some(url) = extract_localhost_run_url(&line) {
                    found_url = Some(url);
                    break;
                }
            }
            Ok(None) | Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => break,
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {}
        }
    }

    if stopped.load(Ordering::SeqCst) {
        return Err("Cancelled".to_string());
    }

    if let Some(base_url) = found_url {
        drain_receiver_bg(out_rx, stopped.clone());
        for _ in 0..3 {
            if stopped.load(Ordering::SeqCst) {
                return Err("Cancelled".to_string());
            }
            thread::sleep(Duration::from_millis(100));
        }
        Ok(base_url)
    } else {
        if let Some(mut c) = child_ref.lock().ok().and_then(|mut lock| lock.take()) {
            let _ = c.kill();
            let _ = c.wait();
        }
        Err("No internet / tunnel server unreachable".to_string())
    }
}

impl CloudflareTunnel {
    pub fn start(local_port: u16, path_suffix: &str) -> Result<Self, String> {
        let (tx, rx) = channel();
        let path_suffix = path_suffix.to_string();

        if !is_cloudflared_installed() && find_system_ssh().is_none() {
            return Err("cloudflared is not installed".to_string());
        }

        let child_holder = Arc::new(Mutex::new(None));
        let child_ref = child_holder.clone();
        let stopped = Arc::new(AtomicBool::new(false));
        let stopped_clone = stopped.clone();

        thread::spawn(move || {
            if stopped_clone.load(Ordering::SeqCst) {
                return;
            }

            let base_res = match try_start_cloudflared(local_port, &child_ref, &stopped_clone) {
                Ok(url) => Ok(url),
                Err(_) if !stopped_clone.load(Ordering::SeqCst) => {
                    try_start_localhost_run(local_port, &child_ref, &stopped_clone)
                }
                Err(e) => Err(e),
            };

            if stopped_clone.load(Ordering::SeqCst) {
                return;
            }

            match base_res {
                Ok(base_url) => {
                    let trimmed = base_url.trim_end_matches('/');
                    let full_url = if path_suffix.starts_with('/') {
                        format!("{}{}", trimmed, path_suffix)
                    } else {
                        format!("{}/{}", trimmed, path_suffix)
                    };
                    let _ = tx.send(Ok(full_url));
                }
                Err(e) => {
                    let _ = tx.send(Err(e));
                }
            }
        });

        Ok(Self {
            child: child_holder,
            rx_url: rx,
            stopped,
        })
    }

    pub fn stop(&mut self) {
        self.stopped.store(true, Ordering::SeqCst);
        let taken = self.child.lock().ok().and_then(|mut lock| lock.take());
        if let Some(mut child) = taken {
            thread::spawn(move || {
                let _ = child.kill();
                let _ = child.wait();
            });
        }
    }
}

impl Drop for CloudflareTunnel {
    fn drop(&mut self) {
        self.stop();
    }
}

fn extract_trycloudflare_url(line: &str) -> Option<String> {
    if let Some(idx) = line.find("https://") {
        let remainder = &line[idx..];
        let end_idx = remainder
            .find(|c: char| c.is_whitespace() || c == '|' || c == '"' || c == '\'' || c == '>')
            .unwrap_or(remainder.len());
        let candidate = &remainder[..end_idx];
        if candidate.contains(".trycloudflare.com") {
            return Some(candidate.to_string());
        }
    }
    None
}

fn extract_localhost_run_url(line: &str) -> Option<String> {
    let trimmed = line.trim();
    if trimmed.starts_with('{') {
        if let Ok(val) = serde_json::from_str::<serde_json::Value>(trimmed) {
            if let Some(addr) = val
                .get("data")
                .and_then(|d| d.get("address"))
                .and_then(|a| a.as_str())
                .filter(|s| !s.is_empty())
            {
                if addr.starts_with("https://") {
                    return Some(addr.to_string());
                }
                return Some(format!("https://{}", addr));
            }
        }
    }
    if let Some(idx) = trimmed.find("https://") {
        let remainder = &trimmed[idx..];
        let end_idx = remainder
            .find(|c: char| c.is_whitespace() || c == '|' || c == '"' || c == '\'' || c == '>')
            .unwrap_or(remainder.len());
        let candidate = &remainder[..end_idx];
        if candidate.contains(".lhr.life") || candidate.contains(".localhost.run") {
            return Some(candidate.to_string());
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_extract_trycloudflare_url() {
        let log1 = "2026-11-15T12:00:00Z INF |  https://purple-sunset-zone.trycloudflare.com  |";
        assert_eq!(
            extract_trycloudflare_url(log1),
            Some("https://purple-sunset-zone.trycloudflare.com".to_string())
        );

        let log2 = "Your quick Tunnel has been created! Visit it at: https://my-subdomain.trycloudflare.com";
        assert_eq!(
            extract_trycloudflare_url(log2),
            Some("https://my-subdomain.trycloudflare.com".to_string())
        );

        let log3 = "Connecting to edge...";
        assert_eq!(extract_trycloudflare_url(log3), None);
    }

    #[test]
    fn test_extract_localhost_run_url() {
        let json_line = r#"{"specversion":"1.0","data":{"address":"ffd8a0b5234875.app.lhr.life","port":80}}"#;
        assert_eq!(
            extract_localhost_run_url(json_line),
            Some("https://ffd8a0b5234875.app.lhr.life".to_string())
        );

        let plain_line = "010ef62e593e00.app.lhr.life tunneled with tls termination, https://010ef62e593e00.app.lhr.life";
        assert_eq!(
            extract_localhost_run_url(plain_line),
            Some("https://010ef62e593e00.app.lhr.life".to_string())
        );

        assert_eq!(extract_localhost_run_url("Welcome to localhost.run"), None);
    }
}
