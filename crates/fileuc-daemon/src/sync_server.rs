use crate::clipboard;
use crate::receive_server::{
    self, HttpByteStream, ReceiveServerEvent, MAX_TEXT_BYTES,
};
use crate::share_server::{constant_time_eq, generate_token, get_local_lan_ip};
use fileuc_hud::qr_encode::QrCode;
use fileuc_settings::store::PairedDeviceRecord;
use fileuc_types::{
    ClipboardPushPayload, PairRequest, PairResponse, PairingQrPayload, SyncPushEvent,
};
use mdns_sd::{ServiceDaemon, ServiceInfo};
use rustls::pki_types::{CertificateDer, PrivateKeyDer};
use rustls::{ServerConfig, ServerConnection, StreamOwned};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{Cursor, Read, Write};
use std::net::{IpAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex, RwLock};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tempfile::NamedTempFile;
use tungstenite::Message;
use zip::write::SimpleFileOptions;
use zip::ZipWriter;

const PAIRING_TTL: Duration = Duration::from_secs(120);
const OFFER_TTL: Duration = Duration::from_secs(900);
const MAX_SYNC_CLIENTS: usize = 16;
pub const MAX_PAIRED_DEVICES: usize = 2;

#[derive(Debug, Clone, PartialEq)]
pub enum SyncServerEvent {
    DevicePaired(PairedDeviceRecord),
    DeviceUnpaired(String),
    FilesReceived {
        device_name: String,
        count: usize,
        first_path: PathBuf,
    },
    ClipboardReceived {
        device_name: String,
    },
    PresenceChanged(Vec<String>),
    Error(String),
}

pub type PairingUiState = fileuc_types::MobilePairingUiState;

struct ActivePairing {
    secret: String,
    expires_at: Instant,
}

struct FileOfferEntry {
    token: String,
    target_device_id: Option<String>,
    target_path: PathBuf,
    display_name: String,
    file_size: u64,
    _temp_guard: Option<NamedTempFile>,
    expires_at: Instant,
}

struct SyncTlsStream(Box<StreamOwned<ServerConnection, TcpStream>>);

impl Read for SyncTlsStream {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.0.read(buf)
    }
}

impl Write for SyncTlsStream {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.0.write(buf)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.0.flush()
    }
}

impl HttpByteStream for SyncTlsStream {
    fn set_read_timeout_secs(&self, secs: u64) {
        let _ = self.0.sock.set_read_timeout(Some(Duration::from_secs(secs)));
    }
}

struct PrefixedStream<S> {
    prefix: Cursor<Vec<u8>>,
    inner: S,
}

impl<S: Read> Read for PrefixedStream<S> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let pos = self.prefix.position() as usize;
        if pos < self.prefix.get_ref().len() {
            return self.prefix.read(buf);
        }
        self.inner.read(buf)
    }
}

impl<S: Write> Write for PrefixedStream<S> {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.inner.write(buf)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.inner.flush()
    }
}

struct SyncSharedState {
    pc_id: String,
    pc_name: String,
    fp_hex: String,
    paired_devices: RwLock<Vec<PairedDeviceRecord>>,
    save_dir: RwLock<PathBuf>,
    pairing: Mutex<Option<ActivePairing>>,
    ws_clients: Mutex<HashMap<String, (u64, Sender<SyncPushEvent>)>>,
    next_ws_id: AtomicU64,
    offers: Mutex<HashMap<String, FileOfferEntry>>,
    client_streams: Mutex<HashMap<u64, TcpStream>>,
    next_stream_id: AtomicU64,
    tx: Sender<SyncServerEvent>,
}

pub struct SyncServerHandle {
    pub port: u16,
    pub pc_id: String,
    pub pc_name: String,
    rx: Mutex<Receiver<SyncServerEvent>>,
    state: Arc<SyncSharedState>,
    shutdown: Arc<AtomicBool>,
    mdns: Mutex<Option<(ServiceDaemon, Vec<IpAddr>)>>,
    thread: Option<JoinHandle<()>>,
}

impl SyncServerHandle {
    pub fn try_recv(&self) -> Option<SyncServerEvent> {
        self.rx.lock().ok()?.try_recv().ok()
    }
    pub fn start(
        pc_id: String,
        preferred_port: Option<u16>,
        initial_devices: Vec<PairedDeviceRecord>,
        save_dir: PathBuf,
    ) -> Result<Self, String> {
        let (cert_der, key_der, fp_hex) = load_or_create_sync_cert()?;
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let tls_cfg = Arc::new(
            ServerConfig::builder_with_provider(provider)
                .with_safe_default_protocol_versions()
                .map_err(|e| format!("TLS config error: {e}"))?
                .with_no_client_auth()
                .with_single_cert(vec![cert_der], key_der)
                .map_err(|e| format!("TLS cert error: {e}"))?,
        );

        let listener = match preferred_port {
            Some(p) if p > 0 => TcpListener::bind(("0.0.0.0", p)).or_else(|_| TcpListener::bind("0.0.0.0:0")),
            _ => TcpListener::bind("0.0.0.0:0"),
        }
        .map_err(|e| format!("Failed to bind sync TLS port: {e}"))?;
        listener
            .set_nonblocking(true)
            .map_err(|e| format!("Failed to set nonblocking sync listener: {e}"))?;
        let port = listener
            .local_addr()
            .map(|a| a.port())
            .map_err(|e| format!("Failed to read sync port: {e}"))?;

        let pc_name = get_pc_display_name();
        let (tx, rx) = mpsc::channel();
        let state = Arc::new(SyncSharedState {
            pc_id: pc_id.clone(),
            pc_name: pc_name.clone(),
            fp_hex,
            paired_devices: RwLock::new(initial_devices),
            save_dir: RwLock::new(save_dir),
            pairing: Mutex::new(None),
            ws_clients: Mutex::new(HashMap::new()),
            next_ws_id: AtomicU64::new(1),
            offers: Mutex::new(HashMap::new()),
            client_streams: Mutex::new(HashMap::new()),
            next_stream_id: AtomicU64::new(1),
            tx,
        });

        let shutdown = Arc::new(AtomicBool::new(false));
        let shutdown_clone = shutdown.clone();
        let state_clone = state.clone();
        let active_conns = Arc::new(std::sync::atomic::AtomicUsize::new(0));

        let thread = thread::spawn(move || {
            let mut last_expiry_check = Instant::now();
            while !shutdown_clone.load(Ordering::Relaxed) {
                if last_expiry_check.elapsed() >= Duration::from_secs(1) {
                    last_expiry_check = Instant::now();
                    let expired_now = if let Ok(mut guard) = state_clone.pairing.lock() {
                        if guard.as_ref().is_some_and(|p| Instant::now() >= p.expires_at) {
                            *guard = None;
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    };
                    if expired_now {
                        clear_pairing_state_file();
                    }
                }
                match listener.accept() {
                    Ok((tcp, _)) => {
                        if active_conns.load(Ordering::Relaxed) >= MAX_SYNC_CLIENTS {
                            let _ = tcp.shutdown(std::net::Shutdown::Both);
                            continue;
                        }
                        let _ = tcp.set_nonblocking(false);
                        let _ = tcp.set_read_timeout(Some(Duration::from_secs(10)));
                        let _ = tcp.set_write_timeout(Some(Duration::from_secs(30)));
                        let stream_id = state_clone.next_stream_id.fetch_add(1, Ordering::Relaxed);
                        if let Ok(cloned_tcp) = tcp.try_clone() {
                            if let Ok(mut map) = state_clone.client_streams.lock() {
                                map.insert(stream_id, cloned_tcp);
                            }
                        }
                        if shutdown_clone.load(Ordering::SeqCst) {
                            if let Ok(mut map) = state_clone.client_streams.lock() {
                                map.remove(&stream_id);
                            }
                            let _ = tcp.shutdown(std::net::Shutdown::Both);
                            continue;
                        }
                        active_conns.fetch_add(1, Ordering::Relaxed);
                        let cfg = tls_cfg.clone();
                        let st = state_clone.clone();
                        let conns = active_conns.clone();
                        let sd = shutdown_clone.clone();

                        thread::spawn(move || {
                            struct Guard {
                                conns: Arc<std::sync::atomic::AtomicUsize>,
                                stream_id: u64,
                                st: Arc<SyncSharedState>,
                            }
                            impl Drop for Guard {
                                fn drop(&mut self) {
                                    self.conns.fetch_sub(1, Ordering::Relaxed);
                                    if let Ok(mut map) = self.st.client_streams.lock() {
                                        map.remove(&self.stream_id);
                                    }
                                }
                            }
                            let _guard = Guard {
                                conns,
                                stream_id,
                                st: st.clone(),
                            };
                            if let Ok(conn) = ServerConnection::new(cfg) {
                                let mut tls = SyncTlsStream(Box::new(StreamOwned::new(conn, tcp)));
                                handle_sync_connection(&mut tls, &st, &sd);
                            }
                        });
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(30));
                    }
                    Err(e) => {
                        let _ = state_clone
                            .tx
                            .send(SyncServerEvent::Error(format!("Sync accept error: {e}")));
                        break;
                    }
                }
            }
        });

        let handle = Self {
            port,
            pc_id,
            pc_name,
            rx: Mutex::new(rx),
            state,
            shutdown,
            mdns: Mutex::new(None),
            thread: Some(thread),
        };
        handle.refresh_mdns();
        write_presence_file(&[]);
        clear_pairing_state_file();
        Ok(handle)
    }

    pub fn update_settings(&self, paired: Vec<PairedDeviceRecord>, save_dir: PathBuf) {
        let mut deduped: Vec<PairedDeviceRecord> = Vec::with_capacity(paired.len().min(MAX_PAIRED_DEVICES));
        for d in paired {
            if !deduped.iter().any(|existing| existing.device_id == d.device_id) {
                deduped.push(d);
                if deduped.len() >= MAX_PAIRED_DEVICES {
                    break;
                }
            }
        }
        let valid_ids: Vec<String> = deduped.iter().map(|d| d.device_id.clone()).collect();
        if let Ok(mut guard) = self.state.paired_devices.write() {
            *guard = deduped;
        }
        if let Ok(mut guard) = self.state.save_dir.write() {
            *guard = save_dir;
        }
        if let Ok(mut offers) = self.state.offers.lock() {
            let now = Instant::now();
            offers.retain(|_, o| {
                o.expires_at > now
                    && o.target_device_id
                        .as_ref()
                        .map_or(true, |tid| valid_ids.contains(tid))
            });
        }
        // Notify and drop WebSocket clients whose device was unpaired
        if let Ok(mut ws) = self.state.ws_clients.lock() {
            ws.retain(|id, (_, tx)| {
                if valid_ids.contains(id) {
                    true
                } else {
                    let _ = tx.send(SyncPushEvent::Unpaired);
                    false
                }
            });
        }
        self.publish_presence();
        self.refresh_mdns();
    }

    pub fn rename_device(&self, device_id: &str, new_name: &str) {
        let trimmed = new_name.trim();
        if trimmed.is_empty() {
            return;
        }
        if let Ok(mut guard) = self.state.paired_devices.write() {
            for d in guard.iter_mut() {
                if d.device_id == device_id {
                    d.device_name = trimmed.to_string();
                }
            }
        }
    }

    pub fn start_pairing(&self) -> Result<PairingUiState, String> {
        let count = self
            .state
            .paired_devices
            .read()
            .map(|v| v.len())
            .unwrap_or(0);
        if count >= MAX_PAIRED_DEVICES {
            clear_pairing_state_file();
            return Err(format!(
                "Maximum {MAX_PAIRED_DEVICES} paired devices reached. Unpair an existing device first."
            ));
        }

        let secret = generate_token();
        let addrs: Vec<String> = collect_lan_ips()
            .into_iter()
            .map(|ip| format!("{ip}:{}", self.port))
            .collect();
        let addrs = if addrs.is_empty() {
            vec![format!("127.0.0.1:{}", self.port)]
        } else {
            addrs
        };
        let payload = PairingQrPayload {
            v: 1,
            id: self.state.pc_id.clone(),
            name: self.state.pc_name.clone(),
            addrs,
            fp: self.state.fp_hex.clone(),
            secret: secret.clone(),
        };
        let qr_json = serde_json::to_string(&payload).unwrap_or_default();
        let (qr_svg_path, qr_size) = build_qr_svg_path(&qr_json).unwrap_or_default();

        if let Ok(mut guard) = self.state.pairing.lock() {
            *guard = Some(ActivePairing {
                secret,
                expires_at: Instant::now() + PAIRING_TTL,
            });
        }
        let now_unix = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let ttl_secs = PAIRING_TTL.as_secs();
        let ui = PairingUiState {
            active: true,
            qr_json,
            qr_svg_path,
            qr_size,
            pc_name: self.state.pc_name.clone(),
            expires_in_secs: ttl_secs,
            expires_at_unix: now_unix + ttl_secs,
        };
        write_pairing_state_file(&ui);
        self.refresh_mdns();
        Ok(ui)
    }

    pub fn stop_pairing(&self) {
        if let Ok(mut guard) = self.state.pairing.lock() {
            *guard = None;
        }
        clear_pairing_state_file();
        self.refresh_mdns();
    }

    pub fn is_device_online(&self, device_id: &str) -> bool {
        let is_paired = self
            .state
            .paired_devices
            .read()
            .map(|v| v.iter().any(|d| d.device_id == device_id))
            .unwrap_or(false);
        if !is_paired {
            return false;
        }
        self.state
            .ws_clients
            .lock()
            .map(|m| m.contains_key(device_id))
            .unwrap_or(false)
    }

    pub fn online_device_names(&self) -> Vec<(String, String)> {
        let online_ids: Vec<String> = self
            .state
            .ws_clients
            .lock()
            .map(|m| m.keys().cloned().collect())
            .unwrap_or_default();
        let paired = self
            .state
            .paired_devices
            .read()
            .map(|v| v.clone())
            .unwrap_or_default();
        paired
            .into_iter()
            .filter(|d| online_ids.contains(&d.device_id))
            .map(|d| (d.device_id, d.device_name))
            .collect()
    }

    /// Sends clipboard content strictly to a single paired & online `device_id`.
    pub fn push_clipboard_to_device(&self, device_id: &str, text: &str, is_link: bool) -> bool {
        if !self.is_device_online(device_id) {
            return false;
        }
        let event = SyncPushEvent::Clipboard {
            text: text.to_string(),
            is_link,
        };
        self.send_to_device(device_id, event)
    }

    /// Creates a device-locked file offer and pushes it strictly to `device_id`.
    pub fn push_files_to_device(
        &self,
        device_id: &str,
        files: &[PathBuf],
    ) -> Result<bool, String> {
        if files.is_empty() || !self.is_device_online(device_id) {
            return Ok(false);
        }

        let (target_path, display_name, file_size, temp_guard) = if files.len() == 1 {
            let p = &files[0];
            let meta = fs::metadata(p).map_err(|e| format!("Cannot read file: {e}"))?;
            let name = p
                .file_name()
                .map(|s| s.to_string_lossy().to_string())
                .unwrap_or_else(|| "shared_file".to_string());
            // Snapshot transient clipboard temp files into an offer-owned NamedTempFile
            // so cleanup_clipboard_temp_files() never deletes an in-flight download!
            let clip_temp_dir = std::env::temp_dir().join("FileUC");
            if p.starts_with(&clip_temp_dir) {
                let mut tmp = NamedTempFile::new().map_err(|e| format!("Temp file error: {e}"))?;
                let mut src = File::open(p).map_err(|e| format!("Cannot read file: {e}"))?;
                let copied = std::io::copy(&mut src, &mut tmp).map_err(|e| format!("Temp copy error: {e}"))?;
                let snap_path = tmp.path().to_path_buf();
                (snap_path, name, copied, Some(tmp))
            } else {
                (p.clone(), name, meta.len(), None)
            }
        } else {
            let mut tmp = NamedTempFile::new().map_err(|e| format!("Temp file error: {e}"))?;
            {
                let mut zip = ZipWriter::new(&mut tmp);
                let opts = SimpleFileOptions::default()
                    .compression_method(zip::CompressionMethod::Deflated);
                for f in files {
                    let mut src = File::open(f)
                        .map_err(|e| format!("Cannot read '{}': {e}", f.display()))?;
                    let name = f
                        .file_name()
                        .map(|s| s.to_string_lossy().to_string())
                        .unwrap_or_else(|| "file".to_string());
                    zip.start_file(&name, opts)
                        .map_err(|e| format!("Zip error for '{name}': {e}"))?;
                    std::io::copy(&mut src, &mut zip)
                        .map_err(|e| format!("Zip copy error for '{name}': {e}"))?;
                }
                zip.finish().map_err(|e| format!("Zip error: {e}"))?;
            }
            let size = tmp.as_file().metadata().map(|m| m.len()).unwrap_or(0);
            let p = tmp.path().to_path_buf();
            (p, "Shared_Files.zip".to_string(), size, Some(tmp))
        };

        let offer_id = generate_token()[..16].to_string();
        let token = generate_token();
        let download_path = format!("/api/v1/offer/{offer_id}/{token}");

        if let Ok(mut offers) = self.state.offers.lock() {
            offers.retain(|_, o| o.expires_at > Instant::now());
            offers.insert(
                offer_id.clone(),
                FileOfferEntry {
                    token: token.clone(),
                    target_device_id: Some(device_id.to_string()),
                    target_path,
                    display_name: display_name.clone(),
                    file_size,
                    _temp_guard: temp_guard,
                    expires_at: Instant::now() + OFFER_TTL,
                },
            );
        }

        let event = SyncPushEvent::FileOffer {
            offer_id: offer_id.clone(),
            file_name: display_name,
            file_size,
            download_path,
            token,
        };
        let delivered = self.send_to_device(device_id, event);
        if !delivered {
            if let Ok(mut offers) = self.state.offers.lock() {
                offers.remove(&offer_id);
            }
        }
        Ok(delivered)
    }

    fn send_to_device(&self, device_id: &str, event: SyncPushEvent) -> bool {
        let mut delivered = false;
        let mut stale_id = None;
        if let Ok(mut map) = self.state.ws_clients.lock() {
            if let Some((conn_id, tx)) = map.get(device_id) {
                if tx.send(event).is_ok() {
                    delivered = true;
                } else {
                    stale_id = Some(*conn_id);
                }
            }
            if let Some(id) = stale_id {
                if map.get(device_id).is_some_and(|(cur, _)| *cur == id) {
                    map.remove(device_id);
                }
            }
        }
        if stale_id.is_some() {
            self.publish_presence();
        }
        delivered
    }

    fn publish_presence(&self) {
        let ids: Vec<String> = self
            .state
            .ws_clients
            .lock()
            .map(|m| m.keys().cloned().collect())
            .unwrap_or_default();
        write_presence_file(&ids);
        let _ = self.state.tx.send(SyncServerEvent::PresenceChanged(ids));
    }

    fn refresh_mdns(&self) {
        let has_paired = self
            .state
            .paired_devices
            .read()
            .map(|v| !v.is_empty())
            .unwrap_or(false);
        let has_pairing = self
            .state
            .pairing
            .lock()
            .map(|p| p.is_some())
            .unwrap_or(false);
        let should_advertise = has_paired || has_pairing;

        let ips: Vec<IpAddr> = collect_lan_ips();
        if let Ok(mut guard) = self.mdns.lock() {
            if !should_advertise {
                if let Some((daemon, _)) = guard.take() {
                    let _ = daemon.shutdown();
                }
                return;
            }
            if let Some((_, ref prev_ips)) = *guard {
                if prev_ips == &ips {
                    return;
                }
                if let Some((old_daemon, _)) = guard.take() {
                    let _ = old_daemon.shutdown();
                }
            }
            if let Ok(daemon) = ServiceDaemon::new() {
                let host_label = format!("{}.local.", sanitize_mdns_host(&self.pc_name));
                let instance = format!("FileUC-{}", &self.pc_id[..self.pc_id.len().min(8)]);
                let id_prop = self.pc_id.clone();
                let props = [("id", id_prop.as_str()), ("v", "1")];
                if let Ok(info) = ServiceInfo::new(
                    "_fileuc._tcp.local.",
                    &instance,
                    &host_label,
                    ips.as_slice(),
                    self.port,
                    &props[..],
                ) {
                    let _ = daemon.register(info);
                }
                *guard = Some((daemon, ips));
            }
        }
    }

    pub fn stop(&mut self) {
        self.shutdown.store(true, Ordering::SeqCst);
        if let Ok(mut streams) = self.state.client_streams.lock() {
            for (_, stream) in streams.drain() {
                let _ = stream.shutdown(std::net::Shutdown::Both);
            }
        }
        if let Ok(mut offers) = self.state.offers.lock() {
            offers.clear();
        }
        if let Ok(mut guard) = self.mdns.lock() {
            if let Some((daemon, _)) = guard.take() {
                let _ = daemon.shutdown();
            }
        }
        clear_pairing_state_file();
        write_presence_file(&[]);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

impl Drop for SyncServerHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

fn handle_sync_connection(
    stream: &mut SyncTlsStream,
    state: &Arc<SyncSharedState>,
    shutdown: &AtomicBool,
) {
    let Some((request_line, headers, leftover)) = receive_server::read_http_head(stream) else {
        return;
    };

    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        return;
    }
    let method = parts[0];
    let raw_path = parts[1];
    let clean_path = raw_path.split('?').next().unwrap_or(raw_path).trim_end_matches('/');

    if method == "POST" && clean_path == "/api/v1/pair" {
        handle_pair_request(stream, &headers, leftover, state);
        stream.0.conn.send_close_notify();
        let _ = stream.flush();
        return;
    }

    let Some(device) = authenticate_bearer(&headers, state) else {
        let _ = receive_server::send_http_text(
            stream,
            "401 Unauthorized",
            "application/json",
            "{\"error\":\"Invalid or revoked device token\"}",
        );
        stream.0.conn.send_close_notify();
        let _ = stream.flush();
        return;
    };

    if method == "GET" && clean_path == "/api/v1/ping" {
        let json = serde_json::json!({
            "id": state.pc_id,
            "name": state.pc_name,
            "ready": true
        })
        .to_string();
        let _ = receive_server::send_http_text(stream, "200 OK", "application/json", &json);
    } else if method == "POST" && clean_path == "/api/v1/upload" {
        let save_dir = state
            .save_dir
            .read()
            .map(|p| p.clone())
            .unwrap_or_else(|_| fileuc_settings::store::default_receive_folder());
        let (recv_tx, recv_rx) = mpsc::channel();
        receive_server::handle_multipart_upload(stream, &headers, leftover, &save_dir, &recv_tx);
        while let Ok(ev) = recv_rx.try_recv() {
            if let ReceiveServerEvent::FilesReceived { count, first_path } = ev {
                let _ = state.tx.send(SyncServerEvent::FilesReceived {
                    device_name: device.device_name.clone(),
                    count,
                    first_path,
                });
            }
        }
    } else if method == "POST" && clean_path == "/api/v1/clipboard" {
        handle_sync_clipboard(stream, &headers, leftover, &device.device_name, state);
    } else if method == "POST" && clean_path == "/api/v1/unpair" {
        if let Ok(mut guard) = state.paired_devices.write() {
            guard.retain(|d| d.device_id != device.device_id);
        }
        if let Ok(mut offers) = state.offers.lock() {
            offers.retain(|_, o| {
                o.target_device_id
                    .as_ref()
                    .map_or(true, |tid| tid != &device.device_id)
            });
        }
        if let Ok(mut map) = state.ws_clients.lock() {
            map.remove(&device.device_id);
        }
        let ids: Vec<String> = state
            .ws_clients
            .lock()
            .map(|m| m.keys().cloned().collect())
            .unwrap_or_default();
        write_presence_file(&ids);
        let _ = state.tx.send(SyncServerEvent::PresenceChanged(ids));
        let _ = state.tx.send(SyncServerEvent::DeviceUnpaired(device.device_id));
        let _ = receive_server::send_http_text(stream, "200 OK", "application/json", "{\"ok\":true}");
    } else if method == "GET" && clean_path == "/api/v1/events" {
        handle_ws_events(stream, &request_line, &headers, leftover, device, state, shutdown);
    } else if (method == "GET" || method == "HEAD") && clean_path.starts_with("/api/v1/offer/") {
        handle_offer_download(stream, method, clean_path, &device, state);
    } else {
        let _ = receive_server::send_http_text(
            stream,
            "404 Not Found",
            "application/json",
            "{\"error\":\"Not Found\"}",
        );
    }
    stream.0.conn.send_close_notify();
    let _ = stream.flush();
}

fn handle_pair_request(
    stream: &mut SyncTlsStream,
    headers: &HashMap<String, String>,
    leftover: Vec<u8>,
    state: &Arc<SyncSharedState>,
) {
    let Some(len) = headers
        .get("content-length")
        .and_then(|v| v.parse::<usize>().ok())
        .filter(|&l| l > 0 && l <= 8192)
    else {
        let _ = receive_server::send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Invalid Content-Length\"}",
        );
        return;
    };

    let Some(body) = read_exact_body(stream, leftover, len) else {
        return;
    };
    let Ok(req) = serde_json::from_slice::<PairRequest>(&body) else {
        let _ = receive_server::send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Malformed PairRequest\"}",
        );
        return;
    };

    if req.device_id.trim().is_empty() || req.device_name.trim().is_empty() {
        let _ = receive_server::send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Missing device identity\"}",
        );
        return;
    }

    let authorized = if let Ok(mut guard) = state.pairing.lock() {
        match guard.as_ref() {
            Some(active)
                if active.expires_at > Instant::now()
                    && constant_time_eq(&active.secret, &req.secret) =>
            {
                *guard = None;
                true
            }
            Some(active) if active.expires_at <= Instant::now() => {
                *guard = None;
                false
            }
            _ => false,
        }
    } else {
        false
    };

    if !authorized {
        let _ = receive_server::send_http_text(
            stream,
            "403 Forbidden",
            "application/json",
            "{\"error\":\"Pairing QR expired or invalid\"}",
        );
        return;
    }

    let device_token = format!("{}{}", generate_token(), generate_token());
    let token_hash_hex = sha256_hex(device_token.as_bytes());
    let now_unix = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();

    let record = PairedDeviceRecord {
        device_id: req.device_id,
        device_name: req.device_name,
        token_hash_hex,
        paired_at_unix: now_unix,
    };

    if let Ok(mut guard) = state.paired_devices.write() {
        let already_paired = guard.iter().any(|d| d.device_id == record.device_id);
        if !already_paired && guard.len() >= MAX_PAIRED_DEVICES {
            clear_pairing_state_file();
            let _ = receive_server::send_http_text(
                stream,
                "409 Conflict",
                "application/json",
                "{\"error\":\"Maximum 2 mobile devices can be paired. Unpair an existing device on your PC first.\"}",
            );
            return;
        }
        guard.retain(|d| d.device_id != record.device_id);
        guard.insert(0, record.clone());
    }
    clear_pairing_state_file();
    let _ = state.tx.send(SyncServerEvent::DevicePaired(record));

    let resp = PairResponse {
        pc_id: state.pc_id.clone(),
        pc_name: state.pc_name.clone(),
        device_token,
    };
    let json = serde_json::to_string(&resp).unwrap_or_default();
    let _ = receive_server::send_http_text(stream, "200 OK", "application/json", &json);
}

fn handle_sync_clipboard(
    stream: &mut SyncTlsStream,
    headers: &HashMap<String, String>,
    leftover: Vec<u8>,
    device_name: &str,
    state: &Arc<SyncSharedState>,
) {
    let Some(len) = headers
        .get("content-length")
        .and_then(|v| v.parse::<usize>().ok())
        .filter(|&l| l > 0 && l <= MAX_TEXT_BYTES)
    else {
        let _ = receive_server::send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Invalid text length\"}",
        );
        return;
    };

    let Some(body) = read_exact_body(stream, leftover, len) else {
        return;
    };
    let Ok(payload) = serde_json::from_slice::<ClipboardPushPayload>(&body) else {
        let _ = receive_server::send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Invalid JSON clipboard payload\"}",
        );
        return;
    };

    if payload.text.trim().is_empty() {
        let _ = receive_server::send_http_text(
            stream,
            "400 Bad Request",
            "application/json",
            "{\"error\":\"Empty clipboard text\"}",
        );
        return;
    }

    if !clipboard::set_clipboard_text(&payload.text) {
        let _ = receive_server::send_http_text(
            stream,
            "500 Internal Server Error",
            "application/json",
            "{\"error\":\"Clipboard update failed\"}",
        );
        return;
    }

    let _ = state.tx.send(SyncServerEvent::ClipboardReceived {
        device_name: device_name.to_string(),
    });
    let _ = receive_server::send_http_text(stream, "200 OK", "application/json", "{\"ok\":true}");
}

fn handle_offer_download(
    stream: &mut SyncTlsStream,
    method: &str,
    clean_path: &str,
    device: &PairedDeviceRecord,
    state: &Arc<SyncSharedState>,
) {
    let Some(rest) = clean_path.strip_prefix("/api/v1/offer/") else {
        return;
    };
    let Some((offer_id, req_token)) = rest.split_once('/') else {
        return;
    };

    let entry = {
        let Ok(offers) = state.offers.lock() else {
            return;
        };
        let Some(found) = offers.get(offer_id) else {
            let _ = receive_server::send_http_text(
                stream,
                "404 Not Found",
                "application/json",
                "{\"error\":\"Offer expired or missing\"}",
            );
            return;
        };
        if found.expires_at <= Instant::now() || !constant_time_eq(&found.token, req_token) {
            let _ = receive_server::send_http_text(
                stream,
                "403 Forbidden",
                "application/json",
                "{\"error\":\"Invalid offer token\"}",
            );
            return;
        }
        if found
            .target_device_id
            .as_ref()
            .map_or(false, |tid| tid != &device.device_id)
        {
            let _ = receive_server::send_http_text(
                stream,
                "403 Forbidden",
                "application/json",
                "{\"error\":\"Offer belongs to another device\"}",
            );
            return;
        }
        (
            found.target_path.clone(),
            found.display_name.clone(),
            found.file_size,
        )
    };

    let Ok(mut file) = File::open(&entry.0) else {
        let _ = receive_server::send_http_text(
            stream,
            "404 Not Found",
            "application/json",
            "{\"error\":\"File missing on PC\"}",
        );
        return;
    };

    let header = format!(
        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nX-Content-Type-Options: nosniff\r\nContent-Disposition: attachment; filename=\"{}\"\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        entry.1.replace(['"', '\r', '\n'], "_"),
        entry.2
    );
    if stream.write_all(header.as_bytes()).is_ok() && method == "GET" {
        if let Ok(copied) = std::io::copy(&mut file, stream) {
            if stream.flush().is_ok() && copied == entry.2 {
                if let Ok(mut offers) = state.offers.lock() {
                    offers.remove(offer_id);
                }
            }
        }
    }
}

fn handle_ws_events(
    stream: &mut SyncTlsStream,
    request_line: &str,
    headers: &HashMap<String, String>,
    leftover: Vec<u8>,
    device: PairedDeviceRecord,
    state: &Arc<SyncSharedState>,
    shutdown: &AtomicBool,
) {
    let mut reconstructed = String::new();
    reconstructed.push_str(request_line);
    reconstructed.push_str("\r\n");
    for (k, v) in headers {
        reconstructed.push_str(&format!("{k}: {v}\r\n"));
    }
    reconstructed.push_str("\r\n");
    let mut prefix_bytes = reconstructed.into_bytes();
    prefix_bytes.extend_from_slice(&leftover);

    stream
        .0
        .sock
        .set_read_timeout(Some(Duration::from_millis(300)))
        .ok();
    let wrapped = PrefixedStream {
        prefix: Cursor::new(prefix_bytes),
        inner: stream,
    };

    let Ok(mut ws) = tungstenite::accept(wrapped) else {
        return;
    };

    let conn_id = state.next_ws_id.fetch_add(1, Ordering::Relaxed);
    let (tx, rx) = mpsc::channel::<SyncPushEvent>();
    if let Ok(mut map) = state.ws_clients.lock() {
        map.insert(device.device_id.clone(), (conn_id, tx));
    }
    let ids = state
        .ws_clients
        .lock()
        .map(|m| m.keys().cloned().collect::<Vec<_>>())
        .unwrap_or_default();
    write_presence_file(&ids);
    let _ = state.tx.send(SyncServerEvent::PresenceChanged(ids));

    let mut last_ping = Instant::now();
    let mut sent_unpaired = false;
    'ws_loop: while !shutdown.load(Ordering::Relaxed) {
        let superseded = state
            .ws_clients
            .lock()
            .map(|m| m.get(&device.device_id).is_some_and(|(id, _)| *id != conn_id))
            .unwrap_or(false);
        if superseded {
            break 'ws_loop;
        }
        while let Ok(ev) = rx.try_recv() {
            if matches!(ev, SyncPushEvent::Unpaired) {
                sent_unpaired = true;
            }
            if let Ok(json) = serde_json::to_string(&ev) {
                if ws.send(Message::Text(json)).is_err() {
                    break 'ws_loop;
                }
            }
        }

        let still_paired = state
            .paired_devices
            .read()
            .map(|v| v.iter().any(|d| d.device_id == device.device_id))
            .unwrap_or(false);
        if !still_paired {
            if !sent_unpaired {
                if let Ok(json) = serde_json::to_string(&SyncPushEvent::Unpaired) {
                    let _ = ws.send(Message::Text(json));
                }
            }
            break;
        }

        if last_ping.elapsed() >= Duration::from_secs(20) {
            last_ping = Instant::now();
            if let Ok(json) = serde_json::to_string(&SyncPushEvent::Ping) {
                if ws.send(Message::Text(json)).is_err() {
                    break;
                }
            }
        }

        match ws.read() {
            Ok(Message::Close(_)) => break,
            Ok(Message::Ping(p)) => {
                if ws.send(Message::Pong(p)).is_err() {
                    break;
                }
            }
            Ok(_) => {}
            Err(tungstenite::Error::Io(ref e))
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut => {}
            Err(_) => break,
        }
    }

    let mut removed_current = false;
    if let Ok(mut map) = state.ws_clients.lock() {
        if map.get(&device.device_id).is_some_and(|(id, _)| *id == conn_id) {
            map.remove(&device.device_id);
            removed_current = true;
        }
    }
    if removed_current {
        let ids = state
            .ws_clients
            .lock()
            .map(|m| m.keys().cloned().collect::<Vec<_>>())
            .unwrap_or_default();
        write_presence_file(&ids);
        let _ = state.tx.send(SyncServerEvent::PresenceChanged(ids));
    }
    let _ = ws.close(None);
}

fn authenticate_bearer(
    headers: &HashMap<String, String>,
    state: &SyncSharedState,
) -> Option<PairedDeviceRecord> {
    let auth = headers.get("authorization")?;
    let token = auth.strip_prefix("Bearer ").or_else(|| auth.strip_prefix("bearer "))?.trim();
    if token.is_empty() {
        return None;
    }
    let presented_hash = sha256_hex(token.as_bytes());
    let devices = state.paired_devices.read().ok()?;
    devices
        .iter()
        .find(|d| constant_time_eq(&d.token_hash_hex, &presented_hash))
        .cloned()
}

fn read_exact_body(stream: &mut SyncTlsStream, leftover: Vec<u8>, len: usize) -> Option<Vec<u8>> {
    let deadline = Instant::now() + Duration::from_secs(15);
    let mut body = Vec::with_capacity(len);
    let take = len.min(leftover.len());
    body.extend_from_slice(&leftover[..take]);
    let mut tmp = [0u8; 4096];
    while body.len() < len {
        if Instant::now() > deadline {
            return None;
        }
        let want = (len - body.len()).min(tmp.len());
        match stream.read(&mut tmp[..want]) {
            Ok(0) | Err(_) => return None,
            Ok(n) => body.extend_from_slice(&tmp[..n]),
        }
    }
    Some(body)
}

fn sha256_hex(bytes: &[u8]) -> String {
    Sha256::digest(bytes)
        .iter()
        .map(|b| format!("{:02x}", b))
        .collect()
}

fn local_state_dir() -> PathBuf {
    fileuc_types::local_state_dir()
}

fn load_or_create_sync_cert() -> Result<(CertificateDer<'static>, PrivateKeyDer<'static>, String), String> {
    let dir = local_state_dir();
    let _ = fs::create_dir_all(&dir);
    let cert_path = dir.join("sync_cert.der");
    let key_path = dir.join("sync_key.der");

    if cert_path.exists() && key_path.exists() {
        if let (Ok(cert_bytes), Ok(key_bytes)) = (fs::read(&cert_path), fs::read(&key_path)) {
            if !cert_bytes.is_empty() && !key_bytes.is_empty() {
                let fp = sha256_hex(&cert_bytes);
                let cert = CertificateDer::from(cert_bytes);
                let key = PrivateKeyDer::Pkcs8(key_bytes.into());
                let valid = rustls::ServerConfig::builder()
                    .with_no_client_auth()
                    .with_single_cert(vec![cert.clone()], key.clone_key())
                    .is_ok();
                if valid {
                    return Ok((cert, key, fp));
                }
            }
        }
    }

    let mut sans = vec!["localhost".to_string(), get_pc_display_name()];
    for ip in collect_lan_ips() {
        sans.push(ip.to_string());
    }
    let cert = rcgen::generate_simple_self_signed(sans)
        .map_err(|e| format!("Failed generating sync certificate: {e}"))?;
    let cert_bytes = cert.cert.der().to_vec();
    let key_bytes = cert.key_pair.serialize_der();
    let fp = sha256_hex(&cert_bytes);

    let _ = fs::write(&cert_path, &cert_bytes);
    let _ = fs::write(&key_path, &key_bytes);

    Ok((
        CertificateDer::from(cert_bytes),
        PrivateKeyDer::Pkcs8(key_bytes.into()),
        fp,
    ))
}

fn get_pc_display_name() -> String {
    std::env::var("COMPUTERNAME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "FileUC-PC".to_string())
}

fn sanitize_mdns_host(name: &str) -> String {
    let cleaned: String = name
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || c == '-' { c } else { '-' })
        .collect();
    if cleaned.is_empty() {
        "fileuc-pc".to_string()
    } else {
        cleaned
    }
}

fn collect_lan_ips() -> Vec<IpAddr> {
    let mut ips = Vec::new();
    if let Some(primary) = get_local_lan_ip() {
        if !primary.is_loopback() && !primary.is_unspecified() {
            ips.push(primary);
        }
    }
    ips
}

fn build_qr_svg_path(data: &str) -> Option<(String, usize)> {
    let qr = QrCode::encode_text(data).ok()?;
    let size = qr.size;
    Some((qr.to_svg_path(), size))
}

fn write_pairing_state_file(ui: &PairingUiState) {
    let path = local_state_dir().join("pairing_state.json");
    if let Ok(json) = serde_json::to_vec(ui) {
        let _ = fileuc_types::atomic_write_file(&path, &json);
    }
}

fn clear_pairing_state_file() {
    let path = local_state_dir().join("pairing_state.json");
    let empty = PairingUiState::default();
    if let Ok(json) = serde_json::to_vec(&empty) {
        let _ = fileuc_types::atomic_write_file(&path, &json);
    }
}

fn write_presence_file(ids: &[String]) {
    let path = local_state_dir().join("mobile_presence.json");
    if let Ok(json) = serde_json::to_vec(ids) {
        let _ = fileuc_types::atomic_write_file(&path, &json);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_pairing_and_authenticated_ping_over_tls() {
        let tmp = tempfile::tempdir().unwrap();
        let handle = SyncServerHandle::start(
            "pc-test-id".into(),
            None,
            Vec::new(),
            tmp.path().to_path_buf(),
        )
        .unwrap();

        let ui = handle.start_pairing().unwrap();
        assert!(ui.active);
        assert!(!ui.qr_svg_path.is_empty());

        let creds = fileuc_mobile_core::pair_with_pc(
            ui.qr_json.clone(),
            "mob-test-1".into(),
            "TestPhone".into(),
        )
        .unwrap();
        assert_eq!(creds.pc_id, "pc-test-id");

        let ev = handle.rx.lock().unwrap().recv_timeout(Duration::from_secs(2)).unwrap();
        assert!(matches!(ev, SyncServerEvent::DevicePaired(d) if d.device_id == "mob-test-1"));

        let ping_name = fileuc_mobile_core::ping_paired_pc(
            creds.endpoint.clone(),
            creds.cert_fp.clone(),
            creds.device_token.clone(),
        )
        .unwrap();
        assert!(!ping_name.is_empty());

        // Single-use pairing secret cannot be reused
        assert!(fileuc_mobile_core::pair_with_pc(
            ui.qr_json,
            "mob-evil".into(),
            "EvilPhone".into(),
        )
        .is_err());

        // Unpairing immediately revokes access
        handle.update_settings(Vec::new(), tmp.path().to_path_buf());
        assert!(fileuc_mobile_core::ping_paired_pc(
            creds.endpoint,
            creds.cert_fp,
            creds.device_token,
        )
        .is_err());
    }

    #[test]
    fn test_multipart_upload_and_websocket_unpair() {
        use std::io::{Seek, SeekFrom, Write};
        use std::sync::{Arc as StdArc, Mutex as StdMutex};

        struct NoopProgress;
        impl fileuc_mobile_core::TransferProgressCallback for NoopProgress {
            fn on_progress(&self, _bytes_sent: u64, _total_bytes: u64, _percent: u8) {}
            fn is_cancelled(&self) -> bool {
                false
            }
        }

        let tmp = tempfile::tempdir().unwrap();
        let handle = SyncServerHandle::start(
            "pc-upload-test".into(),
            None,
            Vec::new(),
            tmp.path().to_path_buf(),
        )
        .unwrap();

        let ui = handle.start_pairing().unwrap();
        let creds = fileuc_mobile_core::pair_with_pc(
            ui.qr_json,
            "mob-upload-1".into(),
            "UploadPhone".into(),
        )
        .unwrap();
        let _ = handle.rx.lock().unwrap().recv_timeout(Duration::from_secs(2)).unwrap();

        // Write test file and leave seek position deliberately at EOF to test rewind!
        let mut src_file = tempfile::tempfile().unwrap();
        src_file.write_all(b"hello-fileuc-multipart-payload").unwrap();
        src_file.seek(SeekFrom::End(0)).unwrap();

        let uploaded_count = fileuc_mobile_core::send_opened_files(
            fileuc_mobile_core::TransferTarget::PairedPc {
                endpoint: creds.endpoint.clone(),
                cert_fp: creds.cert_fp.clone(),
                device_token: creds.device_token.clone(),
            },
            vec![(
                src_file,
                fileuc_mobile_core::FdFileDescriptor {
                    fd: -1,
                    file_name: "note.txt".into(),
                    mime_type: "text/plain".into(),
                    // Even with mismatched reported size=0, rewind computes exact size.
                    size_bytes: 0,
                },
            )],
            &NoopProgress,
        )
        .unwrap();
        assert_eq!(uploaded_count, 1);

        let recv_ev = handle.rx.lock().unwrap().recv_timeout(Duration::from_secs(2)).unwrap();
        match recv_ev {
            SyncServerEvent::FilesReceived { first_path, count, .. } => {
                assert_eq!(count, 1);
                assert_eq!(fs::read_to_string(first_path).unwrap(), "hello-fileuc-multipart-payload");
            }
            other => panic!("Expected FilesReceived, got {other:?}"),
        }

        // Verify WS connection + PresenceChanged + remote unpair
        let events: StdArc<StdMutex<Vec<fileuc_mobile_core::IncomingPushEvent>>> =
            StdArc::new(StdMutex::new(Vec::new()));
        let stop_ws = StdArc::new(AtomicBool::new(false));

        struct Listener {
            events: StdArc<StdMutex<Vec<fileuc_mobile_core::IncomingPushEvent>>>,
            stop: StdArc<AtomicBool>,
        }
        impl fileuc_mobile_core::SyncEventListener for Listener {
            fn on_event(&self, event: fileuc_mobile_core::IncomingPushEvent) {
                self.events.lock().unwrap().push(event);
            }
            fn should_stop(&self) -> bool {
                self.stop.load(Ordering::Relaxed)
            }
        }

        let ep = creds.endpoint.clone();
        let fp = creds.cert_fp.clone();
        let tok = creds.device_token.clone();
        let ev_clone = events.clone();
        let stop_clone = stop_ws.clone();
        let ws_thread = thread::spawn(move || {
            let _ = fileuc_mobile_core::connect_pc_event_stream(
                ep,
                fp,
                tok,
                Box::new(Listener {
                    events: ev_clone,
                    stop: stop_clone,
                }),
            );
        });

        let deadline = Instant::now() + Duration::from_secs(3);
        while Instant::now() < deadline {
            if !handle.online_device_names().is_empty() {
                break;
            }
            thread::sleep(Duration::from_millis(40));
        }
        assert_eq!(handle.online_device_names().len(), 1);

        // Remote unpair from mobile notifies server cleanly
        fileuc_mobile_core::unpair_from_pc(creds.endpoint, creds.cert_fp, creds.device_token).unwrap();
        let mut saw_unpair = false;
        let deadline = Instant::now() + Duration::from_secs(2);
        while Instant::now() < deadline {
            if let Some(SyncServerEvent::DeviceUnpaired(id)) = handle.try_recv() {
                assert_eq!(id, "mob-upload-1");
                saw_unpair = true;
                break;
            }
            thread::sleep(Duration::from_millis(30));
        }
        assert!(saw_unpair);
        stop_ws.store(true, Ordering::Relaxed);
        let _ = ws_thread.join();
    }

    #[test]
    fn test_pairing_cap_two_and_strict_per_device_push() {
        use std::io::Write;
        use std::sync::{Arc as StdArc, Mutex as StdMutex};

        let tmp = tempfile::tempdir().unwrap();
        let handle = SyncServerHandle::start(
            "pc-cap-test".into(),
            None,
            Vec::new(),
            tmp.path().to_path_buf(),
        )
        .unwrap();

        // Pair device 1
        let ui1 = handle.start_pairing().unwrap();
        let _c1 = fileuc_mobile_core::pair_with_pc(ui1.qr_json, "mob-1".into(), "Phone One".into()).unwrap();
        let _ = handle.rx.lock().unwrap().recv_timeout(Duration::from_secs(2)).unwrap();

        // Re-pairing device 1 updates cleanly without counting as a 2nd slot
        let ui1_re = handle.start_pairing().unwrap();
        let c1 = fileuc_mobile_core::pair_with_pc(ui1_re.qr_json, "mob-1".into(), "Phone One".into()).unwrap();
        let _ = handle.rx.lock().unwrap().recv_timeout(Duration::from_secs(2)).unwrap();

        // Pair device 2
        let ui2 = handle.start_pairing().unwrap();
        let c2 = fileuc_mobile_core::pair_with_pc(ui2.qr_json, "mob-2".into(), "Phone Two".into()).unwrap();
        let _ = handle.rx.lock().unwrap().recv_timeout(Duration::from_secs(2)).unwrap();

        // 3rd pairing must be blocked by MAX_PAIRED_DEVICES == 2
        assert!(handle.start_pairing().is_err());

        // Connect WS clients for both Phone 1 and Phone 2
        let ev1: StdArc<StdMutex<Vec<fileuc_mobile_core::IncomingPushEvent>>> = StdArc::new(StdMutex::new(Vec::new()));
        let ev2: StdArc<StdMutex<Vec<fileuc_mobile_core::IncomingPushEvent>>> = StdArc::new(StdMutex::new(Vec::new()));
        let stop = StdArc::new(AtomicBool::new(false));

        struct RecListener {
            events: StdArc<StdMutex<Vec<fileuc_mobile_core::IncomingPushEvent>>>,
            stop: StdArc<AtomicBool>,
        }
        impl fileuc_mobile_core::SyncEventListener for RecListener {
            fn on_event(&self, event: fileuc_mobile_core::IncomingPushEvent) {
                self.events.lock().unwrap().push(event);
            }
            fn should_stop(&self) -> bool {
                self.stop.load(Ordering::Relaxed)
            }
        }

        let (e1, s1) = (ev1.clone(), stop.clone());
        let c1_clone = (c1.endpoint.clone(), c1.cert_fp.clone(), c1.device_token.clone());
        let t1 = thread::spawn(move || {
            let _ = fileuc_mobile_core::connect_pc_event_stream(
                c1_clone.0,
                c1_clone.1,
                c1_clone.2,
                Box::new(RecListener { events: e1, stop: s1 }),
            );
        });
        let (e2, s2) = (ev2.clone(), stop.clone());
        let c2_clone = (c2.endpoint.clone(), c2.cert_fp.clone(), c2.device_token.clone());
        let t2 = thread::spawn(move || {
            let _ = fileuc_mobile_core::connect_pc_event_stream(
                c2_clone.0,
                c2_clone.1,
                c2_clone.2,
                Box::new(RecListener { events: e2, stop: s2 }),
            );
        });

        let deadline = Instant::now() + Duration::from_secs(3);
        while Instant::now() < deadline {
            if handle.is_device_online("mob-1") && handle.is_device_online("mob-2") {
                break;
            }
            thread::sleep(Duration::from_millis(40));
        }
        assert!(handle.is_device_online("mob-1"));
        assert!(handle.is_device_online("mob-2"));

        // Push clipboard & file offer strictly to Phone 1
        assert!(handle.push_clipboard_to_device("mob-1", "secret for phone 1", false));

        let mut payload = tempfile::NamedTempFile::new().unwrap();
        payload.write_all(b"for-phone-1-only").unwrap();
        assert!(handle.push_files_to_device("mob-1", &[payload.path().to_path_buf()]).unwrap());

        let deadline = Instant::now() + Duration::from_secs(2);
        let mut download_path = None;
        while Instant::now() < deadline {
            let list = ev1.lock().unwrap();
            for item in list.iter() {
                if let fileuc_mobile_core::IncomingPushEvent::FileOffer { download_path: dp, .. } = item {
                    download_path = Some(dp.clone());
                }
            }
            if download_path.is_some()
                && list.iter().any(|e| matches!(e, fileuc_mobile_core::IncomingPushEvent::Clipboard { .. }))
            {
                break;
            }
            drop(list);
            thread::sleep(Duration::from_millis(40));
        }

        let dl_path = download_path.expect("Phone 1 should receive FileOffer");
        // Phone 2 must NEVER receive Phone 1's Clipboard or FileOffer events
        let list2 = ev2.lock().unwrap();
        assert!(!list2.iter().any(|e| matches!(
            e,
            fileuc_mobile_core::IncomingPushEvent::Clipboard { .. }
                | fileuc_mobile_core::IncomingPushEvent::FileOffer { .. }
        )));
        drop(list2);

        struct NoopProgress;
        impl fileuc_mobile_core::TransferProgressCallback for NoopProgress {
            fn on_progress(&self, _bytes_sent: u64, _total_bytes: u64, _percent: u8) {}
            fn is_cancelled(&self) -> bool {
                false
            }
        }

        // Phone 2 must be denied (error) even if it attempts to download Phone 1's exact offer URL
        let mut stolen = Vec::new();
        assert!(fileuc_mobile_core::download_offer_to_writer(
            &c2.endpoint,
            &c2.cert_fp,
            &c2.device_token,
            &dl_path,
            &mut stolen,
            &NoopProgress,
        ).is_err());

        // Phone 1 downloads successfully
        let mut ok_bytes = Vec::new();
        fileuc_mobile_core::download_offer_to_writer(
            &c1.endpoint,
            &c1.cert_fp,
            &c1.device_token,
            &dl_path,
            &mut ok_bytes,
            &NoopProgress,
        ).unwrap();
        assert_eq!(String::from_utf8(ok_bytes).unwrap(), "for-phone-1-only");

        stop.store(true, Ordering::Relaxed);
        let _ = t1.join();
        let _ = t2.join();
    }
}
