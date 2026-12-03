use fileuc_types::{
    ClipboardPushPayload, PairRequest, PairResponse, PairingQrPayload, SyncPushEvent,
};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, ClientConnection, DigitallySignedStruct, RootCertStore, SignatureScheme};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::File;
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tungstenite::Message;
use url::Url;

pub mod convert;
pub use convert::*;

uniffi::setup_scaffolding!();

const STREAM_BUF_SIZE: usize = 64 * 1024;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(6);
const IO_TIMEOUT: Duration = Duration::from_secs(30);

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum MobileCoreError {
    #[error("Invalid QR payload: {msg}")]
    InvalidQr { msg: String },
    #[error("Network connection failed: {msg}")]
    Network { msg: String },
    #[error("TLS security verification failed: {msg}")]
    Security { msg: String },
    #[error("Authentication rejected: {msg}")]
    Auth { msg: String },
    #[error("Transfer cancelled")]
    Cancelled,
    #[error("File I/O error: {msg}")]
    Io { msg: String },
    #[error("Conversion error: {msg}")]
    Conversion { msg: String },
    #[error("Server rejected request ({code}): {msg}")]
    Http { code: u16, msg: String },
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PairedPcCredentials {
    pub pc_id: String,
    pub pc_name: String,
    pub endpoint: String,
    pub cert_fp: String,
    pub device_token: String,
}

#[derive(Debug, Clone, uniffi::Enum)]
pub enum ScannedQrAction {
    PairPc {
        pc_id: String,
        pc_name: String,
        addrs: Vec<String>,
        cert_fp: String,
        secret: String,
    },
    ReceiveDropzone {
        qr_url: String,
        base_url: String,
        upload_url: String,
        text_url: String,
        is_internet: bool,
    },
    SharePortal {
        qr_url: String,
        info_url: String,
        base_url: String,
        notify_url: String,
        is_internet: bool,
    },
}

#[derive(Debug, Clone, uniffi::Enum)]
pub enum TransferTarget {
    PairedPc {
        endpoint: String,
        cert_fp: String,
        device_token: String,
    },
    QrDropzone {
        upload_url: String,
        text_url: String,
    },
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FdFileDescriptor {
    pub fd: i32,
    pub file_name: String,
    pub mime_type: String,
    pub size_bytes: u64,
}

#[derive(Debug, Clone, uniffi::Enum)]
pub enum IncomingPushEvent {
    Connected,
    Clipboard {
        text: String,
        is_link: bool,
    },
    FileOffer {
        offer_id: String,
        file_name: String,
        file_size: u64,
        download_path: String,
        token: String,
    },
    Unpaired,
}

#[uniffi::export(callback_interface)]
pub trait TransferProgressCallback: Send + Sync {
    fn on_progress(&self, bytes_sent: u64, total_bytes: u64, percent: u8);
    fn is_cancelled(&self) -> bool;
}

#[uniffi::export(callback_interface)]
pub trait SyncEventListener: Send + Sync {
    fn on_event(&self, event: IncomingPushEvent);
    fn should_stop(&self) -> bool;
}

#[derive(Debug)]
struct PinnedCertVerifier {
    expected_fp_hex: String,
    supported: rustls::crypto::WebPkiSupportedAlgorithms,
}

impl PinnedCertVerifier {
    fn new(expected_fp_hex: String) -> Self {
        Self {
            expected_fp_hex: expected_fp_hex.trim().to_ascii_lowercase(),
            supported: rustls::crypto::ring::default_provider().signature_verification_algorithms,
        }
    }
}

impl ServerCertVerifier for PinnedCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        let digest = Sha256::digest(end_entity.as_ref());
        let actual_hex: String = digest.iter().map(|b| format!("{:02x}", b)).collect();
        if constant_time_eq_bytes(actual_hex.as_bytes(), self.expected_fp_hex.as_bytes()) {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::General(format!(
                "Certificate fingerprint mismatch: expected {}, got {}",
                self.expected_fp_hex, actual_hex
            )))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &self.supported)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &self.supported)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.supported.supported_schemes()
    }
}

fn constant_time_eq_bytes(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

enum TransportStream {
    Plain(TcpStream),
    Tls(Box<rustls::StreamOwned<ClientConnection, TcpStream>>),
}

impl Read for TransportStream {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            TransportStream::Plain(s) => s.read(buf),
            TransportStream::Tls(s) => s.read(buf),
        }
    }
}

impl Write for TransportStream {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self {
            TransportStream::Plain(s) => s.write(buf),
            TransportStream::Tls(s) => s.write(buf),
        }
    }

    fn flush(&mut self) -> std::io::Result<()> {
        match self {
            TransportStream::Plain(s) => s.flush(),
            TransportStream::Tls(s) => s.flush(),
        }
    }
}

fn connect_tcp(host: &str, port: u16) -> Result<TcpStream, MobileCoreError> {
    let addr_str = format!("{host}:{port}");
    let mut addrs: Vec<SocketAddr> = match addr_str.to_socket_addrs() {
        Ok(iter) => iter.collect(),
        Err(first_err) => {
            // Brief retry for newly minted tunnel hostnames (e.g. trycloudflare.com)
            std::thread::sleep(Duration::from_millis(350));
            addr_str
                .to_socket_addrs()
                .map_err(|_| MobileCoreError::Network {
                    msg: format!("DNS resolution failed for {addr_str}: {first_err}"),
                })?
                .collect()
        }
    };

    if addrs.is_empty() {
        return Err(MobileCoreError::Network {
            msg: format!("No addresses resolved for {addr_str}"),
        });
    }

    // Prefer IPv4 first so networks with partial/broken IPv6 don't stall on AAAA records
    addrs.sort_by_key(|a| if a.is_ipv4() { 0 } else { 1 });

    let per_addr_timeout = Duration::from_secs(3).min(CONNECT_TIMEOUT);
    let mut last_err = String::from("connection failed");
    for addr in addrs {
        match TcpStream::connect_timeout(&addr, per_addr_timeout) {
            Ok(sock) => {
                let _ = sock.set_read_timeout(Some(IO_TIMEOUT));
                let _ = sock.set_write_timeout(Some(IO_TIMEOUT));
                let _ = sock.set_nodelay(true);
                return Ok(sock);
            }
            Err(e) => {
                last_err = e.to_string();
            }
        }
    }

    Err(MobileCoreError::Network { msg: last_err })
}

fn build_tls_config(pinned_fp: Option<&str>) -> Result<Arc<ClientConfig>, MobileCoreError> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let builder = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| MobileCoreError::Security { msg: e.to_string() })?;

    if let Some(fp) = pinned_fp {
        let verifier = Arc::new(PinnedCertVerifier::new(fp.to_string()));
        Ok(Arc::new(
            builder
                .dangerous()
                .with_custom_certificate_verifier(verifier)
                .with_no_client_auth(),
        ))
    } else {
        let mut roots = RootCertStore::empty();
        roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        let mut cfg = builder.with_root_certificates(roots).with_no_client_auth();
        cfg.alpn_protocols = vec![b"http/1.1".to_vec()];
        Ok(Arc::new(cfg))
    }
}

fn connect_url(url: &Url, pinned_fp: Option<&str>) -> Result<(TransportStream, String, String), MobileCoreError> {
    let host = url
        .host_str()
        .ok_or_else(|| MobileCoreError::InvalidQr {
            msg: "Missing host in URL".into(),
        })?
        .to_string();
    let port = url.port_or_known_default().ok_or_else(|| MobileCoreError::InvalidQr {
        msg: "Unknown port for URL scheme".into(),
    })?;
    let host_header = match url.port() {
        Some(p) => format!("{host}:{p}"),
        None => host.clone(),
    };
    let path_and_query = match url.query() {
        Some(q) => format!("{}?{q}", url.path()),
        None => url.path().to_string(),
    };

    let tcp = connect_tcp(&host, port)?;
    let stream = match url.scheme() {
        "http" => TransportStream::Plain(tcp),
        "https" | "wss" => {
            let cfg = build_tls_config(pinned_fp)?;
            let server_name = ServerName::try_from(host.clone()).map_err(|_| MobileCoreError::Security {
                msg: format!("Invalid TLS host name: {host}"),
            })?;
            let conn = ClientConnection::new(cfg, server_name).map_err(|e| MobileCoreError::Security {
                msg: e.to_string(),
            })?;
            TransportStream::Tls(Box::new(rustls::StreamOwned::new(conn, tcp)))
        }
        other => {
            return Err(MobileCoreError::InvalidQr {
                msg: format!("Unsupported URL scheme: {other}"),
            })
        }
    };

    Ok((stream, host_header, path_and_query))
}

fn validate_pairing_payload(payload: &PairingQrPayload) -> Result<(), MobileCoreError> {
    let valid_fp =
        payload.fp.len() == 64 && payload.fp.bytes().all(|b| b.is_ascii_hexdigit());
    if payload.v != 1
        || payload.id.trim().is_empty()
        || payload.secret.trim().is_empty()
        || !valid_fp
        || payload.addrs.is_empty()
    {
        return Err(MobileCoreError::InvalidQr {
            msg: "This FileUC pairing QR is incomplete or outdated.".into(),
        });
    }
    Ok(())
}

#[uniffi::export]
pub fn parse_scanned_qr(raw_qr: String) -> Result<ScannedQrAction, MobileCoreError> {
    let trimmed = raw_qr.trim();
    if trimmed.is_empty() {
        return Err(MobileCoreError::InvalidQr {
            msg: "No QR data detected. Point camera at a FileUC QR code.".into(),
        });
    }
    if trimmed.starts_with('{') {
        let payload: PairingQrPayload =
            serde_json::from_str(trimmed).map_err(|_| MobileCoreError::InvalidQr {
                msg: "This isn't a valid FileUC pairing QR code.".into(),
            })?;
        validate_pairing_payload(&payload)?;
        return Ok(ScannedQrAction::PairPc {
            pc_id: payload.id,
            pc_name: payload.name,
            addrs: payload.addrs,
            cert_fp: payload.fp,
            secret: payload.secret,
        });
    }

    let url = Url::parse(trimmed).map_err(|_| MobileCoreError::InvalidQr {
        msg: "This QR code isn't a FileUC Pairing or Receive QR.".into(),
    })?;
    let scheme = url.scheme();
    if scheme != "http" && scheme != "https" {
        return Err(MobileCoreError::InvalidQr {
            msg: "This QR code isn't a FileUC Pairing or Receive QR.".into(),
        });
    }

    let path = url.path().trim_end_matches('/');
    let host = url.host_str().ok_or_else(|| MobileCoreError::InvalidQr {
        msg: "QR link is missing a host address.".into(),
    })?;
    let base = match url.port() {
        Some(p) => format!("{scheme}://{host}:{p}"),
        None => format!("{scheme}://{host}"),
    };

    if let Some(token) = path
        .strip_prefix("/r/")
        .filter(|t| !t.is_empty() && !t.contains('/'))
    {
        return Ok(ScannedQrAction::ReceiveDropzone {
            qr_url: format!("{base}/r/{token}"),
            base_url: base.clone(),
            upload_url: format!("{base}/upload/{token}"),
            text_url: format!("{base}/text/{token}"),
            is_internet: scheme == "https",
        });
    }

    if let Some(token) = path
        .strip_prefix("/s/")
        .filter(|t| !t.is_empty() && !t.contains('/'))
    {
        return Ok(ScannedQrAction::SharePortal {
            qr_url: format!("{base}/s/{token}"),
            info_url: format!("{base}/api/info/{token}"),
            base_url: base.clone(),
            notify_url: format!("{base}/api/notify/{token}"),
            is_internet: scheme == "https",
        });
    }

    Err(MobileCoreError::InvalidQr {
        msg: "This link isn't a FileUC Share or Receive QR.".into(),
    })
}

#[uniffi::export]
pub fn notify_receive_dropzone_connected(qr_url: String) -> Result<(), MobileCoreError> {
    let url = Url::parse(qr_url.trim()).map_err(|_| MobileCoreError::InvalidQr {
        msg: "Invalid Receive QR link".into(),
    })?;
    let (code, _, _) = http_simple_request(&url, None, "HEAD", None, "text/plain", &[])?;
    if code == 200 || code == 204 {
        Ok(())
    } else if code == 403 || code == 404 {
        Err(MobileCoreError::Auth {
            msg: "This Receive QR session has expired.".into(),
        })
    } else {
        Err(MobileCoreError::Http {
            code,
            msg: format!("Receive QR returned HTTP {code}"),
        })
    }
}

#[uniffi::export]
pub fn unpair_from_pc(
    endpoint: String,
    cert_fp: String,
    device_token: String,
) -> Result<(), MobileCoreError> {
    let url = Url::parse(&format!("https://{endpoint}/api/v1/unpair")).map_err(|e| {
        MobileCoreError::InvalidQr {
            msg: e.to_string(),
        }
    })?;
    let (code, _, body) = http_simple_request(
        &url,
        Some(&cert_fp),
        "POST",
        Some(&device_token),
        "application/json",
        b"{}",
    )?;
    match code {
        200..=299 | 401 | 403 => Ok(()),
        _ => Err(MobileCoreError::Http {
            code,
            msg: String::from_utf8_lossy(&body).to_string(),
        }),
    }
}

#[uniffi::export]
pub fn pair_with_pc(
    qr_json: String,
    mobile_device_id: String,
    mobile_device_name: String,
) -> Result<PairedPcCredentials, MobileCoreError> {
    let payload: PairingQrPayload =
        serde_json::from_str(qr_json.trim()).map_err(|e| MobileCoreError::InvalidQr {
            msg: format!("Malformed pairing JSON: {e}"),
        })?;
    validate_pairing_payload(&payload)?;

    let req_body = serde_json::to_vec(&PairRequest {
        secret: payload.secret,
        device_id: mobile_device_id,
        device_name: mobile_device_name,
    })
    .map_err(|e| MobileCoreError::Io { msg: e.to_string() })?;

    let mut last_err = MobileCoreError::Network {
        msg: "Could not reach any desktop LAN address".into(),
    };

    for addr in &payload.addrs {
        let url_str = format!("https://{addr}/api/v1/pair");
        let Ok(url) = Url::parse(&url_str) else {
            continue;
        };
        match http_simple_request(&url, Some(&payload.fp), "POST", None, "application/json", &req_body) {
            Ok((200, _, resp_bytes)) => {
                let parsed: PairResponse =
                    serde_json::from_slice(&resp_bytes).map_err(|e| MobileCoreError::Io {
                        msg: format!("Invalid pair response: {e}"),
                    })?;
                if parsed.pc_id.trim().is_empty() || parsed.device_token.trim().is_empty() {
                    return Err(MobileCoreError::Io {
                        msg: "Incomplete pair response from PC".into(),
                    });
                }
                return Ok(PairedPcCredentials {
                    pc_id: parsed.pc_id,
                    pc_name: parsed.pc_name,
                    endpoint: addr.clone(),
                    cert_fp: payload.fp,
                    device_token: parsed.device_token,
                });
            }
            Ok((code, _, body)) => {
                let msg = String::from_utf8_lossy(&body).to_string();
                if code == 401 || code == 403 {
                    return Err(MobileCoreError::Auth { msg });
                }
                last_err = MobileCoreError::Http { code, msg };
            }
            Err(e) => {
                last_err = e;
            }
        }
    }

    Err(last_err)
}

#[uniffi::export]
pub fn ping_paired_pc(
    endpoint: String,
    cert_fp: String,
    device_token: String,
) -> Result<String, MobileCoreError> {
    let url = Url::parse(&format!("https://{endpoint}/api/v1/ping")).map_err(|e| {
        MobileCoreError::InvalidQr {
            msg: e.to_string(),
        }
    })?;
    let (code, _, body) = http_simple_request(
        &url,
        Some(&cert_fp),
        "GET",
        Some(&device_token),
        "application/json",
        &[],
    )?;
    if code == 401 || code == 403 {
        return Err(MobileCoreError::Auth {
            msg: "Device token revoked or expired".into(),
        });
    }
    if code != 200 {
        return Err(MobileCoreError::Http {
            code,
            msg: String::from_utf8_lossy(&body).to_string(),
        });
    }
    let val: serde_json::Value = serde_json::from_slice(&body).unwrap_or_default();
    Ok(val
        .get("name")
        .and_then(|v| v.as_str())
        .unwrap_or("FileUC PC")
        .to_string())
}

#[uniffi::export]
pub fn send_text_message(target: TransferTarget, text: String) -> Result<(), MobileCoreError> {
    if text.trim().is_empty() {
        return Err(MobileCoreError::Io {
            msg: "Cannot send empty text".into(),
        });
    }

    let (url_str, fp, bearer, content_type, body_bytes) = match target {
        TransferTarget::PairedPc {
            endpoint,
            cert_fp,
            device_token,
        } => {
            let body = serde_json::to_vec(&ClipboardPushPayload { text })
                .map_err(|e| MobileCoreError::Io { msg: e.to_string() })?;
            (
                format!("https://{endpoint}/api/v1/clipboard"),
                Some(cert_fp),
                Some(device_token),
                "application/json",
                body,
            )
        }
        TransferTarget::QrDropzone { text_url, .. } => (
            text_url,
            None,
            None,
            "text/plain; charset=utf-8",
            text.into_bytes(),
        ),
    };

    let url = Url::parse(&url_str).map_err(|e| MobileCoreError::InvalidQr {
        msg: e.to_string(),
    })?;
    let (code, _, resp) = http_simple_request(
        &url,
        fp.as_deref(),
        "POST",
        bearer.as_deref(),
        content_type,
        &body_bytes,
    )?;

    match code {
        200..=299 => Ok(()),
        401 | 403 => Err(MobileCoreError::Auth {
            msg: "Unauthorized or expired transfer token".into(),
        }),
        _ => Err(MobileCoreError::Http {
            code,
            msg: String::from_utf8_lossy(&resp).to_string(),
        }),
    }
}

#[cfg(unix)]
fn take_files_from_fds(fds: Vec<FdFileDescriptor>) -> Vec<(File, FdFileDescriptor)> {
    use std::os::unix::io::FromRawFd;
    // Wrap every raw FD immediately so Drop closes all descriptors on any early error.
    fds.into_iter()
        .map(|meta| {
            let file = unsafe { File::from_raw_fd(meta.fd) };
            (file, meta)
        })
        .collect()
}

#[cfg(not(unix))]
fn take_files_from_fds(_fds: Vec<FdFileDescriptor>) -> Vec<(File, FdFileDescriptor)> {
    Vec::new()
}

#[uniffi::export]
pub fn send_files_from_fds(
    target: TransferTarget,
    files: Vec<FdFileDescriptor>,
    callback: Box<dyn TransferProgressCallback>,
) -> Result<u32, MobileCoreError> {
    let opened = take_files_from_fds(files);
    if opened.is_empty() {
        return Err(MobileCoreError::Io {
            msg: "No valid file descriptors provided".into(),
        });
    }
    send_opened_files(target, opened, callback.as_ref())
}

pub struct PathUploadItem {
    pub file: File,
    pub file_name: String,
    pub mime_type: String,
    pub size_bytes: u64,
}

pub fn send_opened_files(
    target: TransferTarget,
    mut files: Vec<(File, FdFileDescriptor)>,
    callback: &dyn TransferProgressCallback,
) -> Result<u32, MobileCoreError> {
    let mut resolved = Vec::with_capacity(files.len());
    for (mut file, mut meta) in files.drain(..) {
        // Resolve the true readable byte length so Content-Length matches exactly
        // even when OpenableColumns.SIZE is missing or Android opened an offset/pipe FD.
        let mut exact_len: Option<u64> = None;
        if file.seek(SeekFrom::Start(0)).is_ok() {
            if let Ok(end) = file.seek(SeekFrom::End(0)) {
                let _ = file.seek(SeekFrom::Start(0));
                exact_len = Some(end);
            }
        }
        let final_file = match exact_len {
            Some(len) => {
                meta.size_bytes = len;
                file
            }
            None => {
                // Non-seekable pipe/virtual provider FD: spool to temp file once to know exact size.
                let mut tmp = tempfile::tempfile().map_err(|e| MobileCoreError::Io {
                    msg: format!("Temp spool failed: {e}"),
                })?;
                let copied = std::io::copy(&mut file, &mut tmp).map_err(|e| MobileCoreError::Io {
                    msg: format!("Read shared file failed: {e}"),
                })?;
                tmp.seek(SeekFrom::Start(0)).map_err(|e| MobileCoreError::Io {
                    msg: format!("Temp rewind failed: {e}"),
                })?;
                meta.size_bytes = copied;
                tmp
            }
        };

        if meta.file_name.trim().is_empty() {
            meta.file_name = "shared_file".to_string();
        }
        if meta.mime_type.trim().is_empty() {
            meta.mime_type = "application/octet-stream".to_string();
        }
        resolved.push(PathUploadItem {
            file: final_file,
            file_name: meta.file_name,
            mime_type: meta.mime_type,
            size_bytes: meta.size_bytes,
        });
    }

    stream_multipart_upload(target, &mut resolved, callback)
}

fn stream_multipart_upload(
    target: TransferTarget,
    items: &mut [PathUploadItem],
    callback: &dyn TransferProgressCallback,
) -> Result<u32, MobileCoreError> {
    let (url_str, fp, bearer) = match target {
        TransferTarget::PairedPc {
            endpoint,
            cert_fp,
            device_token,
        } => (format!("https://{endpoint}/api/v1/upload"), Some(cert_fp), Some(device_token)),
        TransferTarget::QrDropzone { upload_url, .. } => (upload_url, None, None),
    };

    let url = Url::parse(&url_str).map_err(|e| MobileCoreError::InvalidQr {
        msg: e.to_string(),
    })?;

    let boundary = format!(
        "----FileUCBoundary{:x}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos()
    );

    let mut part_headers = Vec::with_capacity(items.len());
    let mut total_payload_bytes: u64 = 0;
    let mut content_length: u64 = 0;

    for (idx, item) in items.iter().enumerate() {
        let sanitized = item.file_name.replace(['"', '\r', '\n'], "_");
        let prefix = if idx == 0 { "" } else { "\r\n" };
        let hdr = format!(
            "{prefix}--{boundary}\r\nContent-Disposition: form-data; name=\"files\"; filename=\"{sanitized}\"\r\nContent-Type: {}\r\n\r\n",
            item.mime_type
        );
        content_length = content_length
            .saturating_add(hdr.len() as u64)
            .saturating_add(item.size_bytes);
        total_payload_bytes = total_payload_bytes.saturating_add(item.size_bytes);
        part_headers.push(hdr);
    }

    let trailer = format!("\r\n--{boundary}--\r\n");
    content_length = content_length.saturating_add(trailer.len() as u64);

    let (mut stream, host_header, path_query) = connect_url(&url, fp.as_deref())?;

    let mut http_head = format!(
        "POST {path_query} HTTP/1.1\r\nHost: {host_header}\r\nUser-Agent: FileUC-Mobile/1.0\r\nContent-Type: multipart/form-data; boundary={boundary}\r\nContent-Length: {content_length}\r\nConnection: close\r\n"
    );
    if let Some(tok) = bearer {
        http_head.push_str(&format!("Authorization: Bearer {tok}\r\n"));
    }
    http_head.push_str("\r\n");

    stream
        .write_all(http_head.as_bytes())
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;

    let mut sent_payload: u64 = 0;
    let mut last_pct: u8 = 0;
    let mut last_emit = Instant::now();
    let mut buf = vec![0u8; STREAM_BUF_SIZE];

    for (idx, item) in items.iter_mut().enumerate() {
        if callback.is_cancelled() {
            return Err(MobileCoreError::Cancelled);
        }
        stream
            .write_all(part_headers[idx].as_bytes())
            .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;

        let mut remaining_for_part = item.size_bytes;
        loop {
            if callback.is_cancelled() {
                return Err(MobileCoreError::Cancelled);
            }
            let max_chunk = if remaining_for_part > 0 {
                (remaining_for_part as usize).min(buf.len())
            } else {
                0
            };
            if max_chunk == 0 {
                break;
            }
            let n = item
                .file
                .read(&mut buf[..max_chunk])
                .map_err(|e| MobileCoreError::Io { msg: e.to_string() })?;
            if n == 0 {
                return Err(MobileCoreError::Io {
                    msg: format!("File '{}' ended before all bytes were read", item.file_name),
                });
            }
            stream
                .write_all(&buf[..n])
                .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;

            remaining_for_part = remaining_for_part.saturating_sub(n as u64);
            sent_payload = sent_payload.saturating_add(n as u64);

            let pct = if total_payload_bytes > 0 {
                ((sent_payload.saturating_mul(100)) / total_payload_bytes).min(99) as u8
            } else {
                99
            };
            if pct >= last_pct.saturating_add(2) || last_emit.elapsed() >= Duration::from_millis(120) {
                last_pct = pct;
                last_emit = Instant::now();
                callback.on_progress(sent_payload, total_payload_bytes, pct);
            }
        }
    }

    stream
        .write_all(trailer.as_bytes())
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
    stream
        .flush()
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;

    let (code, _, resp_body) = read_http_response(&mut stream, false)?;
    match code {
        200..=299 => {
            callback.on_progress(total_payload_bytes, total_payload_bytes, 100);
            let val: serde_json::Value = serde_json::from_slice(&resp_body).unwrap_or_default();
            let count = val
                .get("count")
                .and_then(|v| v.as_u64())
                .unwrap_or(items.len() as u64) as u32;
            Ok(count)
        }
        401 | 403 => Err(MobileCoreError::Auth {
            msg: "Unauthorized or expired token".into(),
        }),
        _ => Err(MobileCoreError::Http {
            code,
            msg: String::from_utf8_lossy(&resp_body).to_string(),
        }),
    }
}

#[cfg(unix)]
fn take_out_file_from_fd(fd: i32) -> File {
    use std::os::unix::io::FromRawFd;
    unsafe { File::from_raw_fd(fd) }
}

#[cfg(not(unix))]
fn take_out_file_from_fd(_fd: i32) -> File {
    File::open("NUL").expect("NUL device")
}

#[uniffi::export]
pub fn download_offer_to_fd(
    endpoint: String,
    cert_fp: String,
    device_token: String,
    download_path: String,
    out_fd: i32,
    callback: Box<dyn TransferProgressCallback>,
) -> Result<u64, MobileCoreError> {
    let mut out_file = take_out_file_from_fd(out_fd);
    download_offer_to_writer(
        &endpoint,
        &cert_fp,
        &device_token,
        &download_path,
        &mut out_file,
        callback.as_ref(),
    )
}

pub fn download_offer_to_writer(
    endpoint: &str,
    cert_fp: &str,
    device_token: &str,
    download_path: &str,
    writer: &mut dyn Write,
    callback: &dyn TransferProgressCallback,
) -> Result<u64, MobileCoreError> {
    let clean = download_path.trim_start_matches('/');
    let url = Url::parse(&format!("https://{endpoint}/{clean}")).map_err(|e| {
        MobileCoreError::InvalidQr {
            msg: e.to_string(),
        }
    })?;

    let (mut stream, host_header, path_query) = connect_url(&url, Some(cert_fp))?;
    let req = format!(
        "GET {path_query} HTTP/1.1\r\nHost: {host_header}\r\nAuthorization: Bearer {device_token}\r\nConnection: close\r\n\r\n"
    );
    stream
        .write_all(req.as_bytes())
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
    stream
        .flush()
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;

    let mut reader = BufReader::new(stream);
    let mut status_line = String::new();
    reader
        .read_line(&mut status_line)
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
    let code = parse_status_code(&status_line)?;
    let headers = read_response_headers_generic(&mut reader)?;
    if code == 401 || code == 403 {
        return Err(MobileCoreError::Auth {
            msg: "Unauthorized download request".into(),
        });
    }
    if !(200..300).contains(&code) {
        return Err(MobileCoreError::Http {
            code,
            msg: format!("Download returned HTTP {code}"),
        });
    }

    let total_bytes = headers
        .get("content-length")
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(0);

    let mut buf = vec![0u8; STREAM_BUF_SIZE];
    let mut written: u64 = 0;
    let mut last_pct: u8 = 0;
    let mut last_emit = Instant::now();

    loop {
        if callback.is_cancelled() {
            return Err(MobileCoreError::Cancelled);
        }
        let n = reader
            .read(&mut buf)
            .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
        if n == 0 {
            break;
        }
        writer
            .write_all(&buf[..n])
            .map_err(|e| MobileCoreError::Io { msg: e.to_string() })?;
        written = written.saturating_add(n as u64);

        if total_bytes > 0 {
            let pct = ((written.saturating_mul(100)) / total_bytes).min(99) as u8;
            if pct >= last_pct.saturating_add(2) || last_emit.elapsed() >= Duration::from_millis(120) {
                last_pct = pct;
                last_emit = Instant::now();
                callback.on_progress(written, total_bytes, pct);
            }
        }
    }
    writer
        .flush()
        .map_err(|e| MobileCoreError::Io { msg: e.to_string() })?;
    if total_bytes > 0 && written != total_bytes {
        return Err(MobileCoreError::Network {
            msg: format!("Download truncated ({written} of {total_bytes} bytes received)"),
        });
    }
    callback.on_progress(written, total_bytes.max(written), 100);
    Ok(written)
}

#[uniffi::export]
pub fn connect_pc_event_stream(
    endpoint: String,
    cert_fp: String,
    device_token: String,
    listener: Box<dyn SyncEventListener>,
) -> Result<(), MobileCoreError> {
    let url = Url::parse(&format!("wss://{endpoint}/api/v1/events")).map_err(|e| {
        MobileCoreError::InvalidQr {
            msg: e.to_string(),
        }
    })?;
    let (stream, host_header, path_query) = connect_url(&url, Some(&cert_fp))?;
    if let TransportStream::Tls(ref tls_stream) = stream {
        let _ = tls_stream.sock.set_read_timeout(Some(Duration::from_secs(2)));
    }

    let ws_req = tungstenite::http::Request::builder()
        .uri(format!("wss://{host_header}{path_query}"))
        .header("Host", &host_header)
        .header("Authorization", format!("Bearer {device_token}"))
        .header("Sec-WebSocket-Key", tungstenite::handshake::client::generate_key())
        .header("Sec-WebSocket-Version", "13")
        .header("Connection", "Upgrade")
        .header("Upgrade", "websocket")
        .body(())
        .map_err(|e| MobileCoreError::Io { msg: e.to_string() })?;

    let (mut ws, _) = tungstenite::client(ws_req, stream).map_err(|e| match e {
        tungstenite::HandshakeError::Failure(tungstenite::Error::Http(resp))
            if resp.status().as_u16() == 401 || resp.status().as_u16() == 403 =>
        {
            MobileCoreError::Auth {
                msg: "Device token rejected".into(),
            }
        }
        other => MobileCoreError::Network {
            msg: other.to_string(),
        },
    })?;

    listener.on_event(IncomingPushEvent::Connected);
    let mut last_keepalive = Instant::now();

    while !listener.should_stop() {
        if last_keepalive.elapsed() >= Duration::from_secs(15) {
            last_keepalive = Instant::now();
            if ws.send(Message::Ping(Vec::new())).is_err() {
                break;
            }
        }
        match ws.read() {
            Ok(Message::Text(txt)) => {
                if let Ok(push) = serde_json::from_str::<SyncPushEvent>(&txt) {
                    match push {
                        SyncPushEvent::Ping => {}
                        SyncPushEvent::Unpaired => {
                            listener.on_event(IncomingPushEvent::Unpaired);
                            break;
                        }
                        SyncPushEvent::Clipboard { text, is_link } => {
                            listener.on_event(IncomingPushEvent::Clipboard { text, is_link });
                        }
                        SyncPushEvent::FileOffer {
                            offer_id,
                            file_name,
                            file_size,
                            download_path,
                            token,
                        } => {
                            listener.on_event(IncomingPushEvent::FileOffer {
                                offer_id,
                                file_name,
                                file_size,
                                download_path,
                                token,
                            });
                        }
                    }
                }
            }
            Ok(Message::Ping(p)) => {
                let _ = ws.send(Message::Pong(p));
            }
            Ok(Message::Close(_)) => break,
            Ok(_) => {}
            Err(tungstenite::Error::Io(ref e))
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                continue;
            }
            Err(e) => {
                return Err(MobileCoreError::Network { msg: e.to_string() });
            }
        }
    }

    let _ = ws.close(None);
    Ok(())
}

fn http_simple_request(
    url: &Url,
    pinned_fp: Option<&str>,
    method: &str,
    bearer_token: Option<&str>,
    content_type: &str,
    body: &[u8],
) -> Result<(u16, HashMap<String, String>, Vec<u8>), MobileCoreError> {
    let (mut stream, host_header, path_query) = connect_url(url, pinned_fp)?;
    let mut head = format!(
        "{method} {path_query} HTTP/1.1\r\nHost: {host_header}\r\nUser-Agent: FileUC-Mobile/1.0\r\nConnection: close\r\n"
    );
    if let Some(tok) = bearer_token {
        head.push_str(&format!("Authorization: Bearer {tok}\r\n"));
    }
    if !body.is_empty() || method == "POST" {
        head.push_str(&format!(
            "Content-Type: {content_type}\r\nContent-Length: {}\r\n",
            body.len()
        ));
    }
    head.push_str("\r\n");

    stream
        .write_all(head.as_bytes())
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
    if !body.is_empty() {
        stream
            .write_all(body)
            .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
    }
    stream
        .flush()
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;

    read_http_response(&mut stream, method.eq_ignore_ascii_case("HEAD"))
}

fn read_http_response<S: Read>(
    stream: &mut S,
    is_head: bool,
) -> Result<(u16, HashMap<String, String>, Vec<u8>), MobileCoreError> {
    let mut reader = BufReader::new(stream);
    let mut status_line = String::new();
    reader
        .read_line(&mut status_line)
        .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
    let code = parse_status_code(&status_line)?;
    let headers = read_response_headers_generic(&mut reader)?;

    if is_head || code == 204 || code == 304 {
        return Ok((code, headers, Vec::new()));
    }

    let is_chunked = headers
        .get("transfer-encoding")
        .is_some_and(|v| v.to_ascii_lowercase().contains("chunked"));

    let mut body = Vec::new();
    if is_chunked {
        decode_chunked_body(&mut reader, &mut body)?;
    } else if let Some(len) = headers.get("content-length").and_then(|v| v.parse::<usize>().ok()) {
        body.resize(len.min(4 * 1024 * 1024), 0);
        reader
            .read_exact(&mut body)
            .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
    } else {
        let mut limited = reader.take(4 * 1024 * 1024);
        let _ = limited.read_to_end(&mut body);
    }

    Ok((code, headers, body))
}

fn decode_chunked_body<R: Read>(
    reader: &mut BufReader<R>,
    out: &mut Vec<u8>,
) -> Result<(), MobileCoreError> {
    const MAX_BODY: usize = 4 * 1024 * 1024;
    let mut line = String::new();
    loop {
        line.clear();
        let n = reader
            .read_line(&mut line)
            .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
        if n == 0 {
            break;
        }
        let size_hex = line.split(';').next().unwrap_or("").trim();
        let chunk_len = usize::from_str_radix(size_hex, 16).map_err(|_| MobileCoreError::Network {
            msg: "Malformed chunked HTTP response".into(),
        })?;
        if chunk_len == 0 {
            break;
        }
        let capped = chunk_len.min(MAX_BODY.saturating_sub(out.len()));
        if capped == 0 {
            break;
        }
        let start = out.len();
        out.resize(start + capped, 0);
        reader
            .read_exact(&mut out[start..])
            .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
        let mut crlf = [0u8; 2];
        let _ = reader.read_exact(&mut crlf);
        if out.len() >= MAX_BODY {
            break;
        }
    }
    Ok(())
}

fn parse_status_code(line: &str) -> Result<u16, MobileCoreError> {
    let code_str = line
        .split_whitespace()
        .nth(1)
        .ok_or_else(|| MobileCoreError::Network {
            msg: "Malformed HTTP response".into(),
        })?;
    code_str
        .parse::<u16>()
        .map_err(|_| MobileCoreError::Network {
            msg: format!("Invalid HTTP status code: {code_str}"),
        })
}

fn read_response_headers_generic<R: Read>(reader: &mut BufReader<R>) -> Result<HashMap<String, String>, MobileCoreError> {
    let mut headers = HashMap::new();
    let mut line = String::new();
    for idx in 0..256 {
        line.clear();
        let n = reader
            .read_line(&mut line)
            .map_err(|e| MobileCoreError::Network { msg: e.to_string() })?;
        if n == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        if idx < 64 {
            if let Some((k, v)) = line.split_once(':') {
                headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
            }
        }
    }
    Ok(headers)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicBool, Ordering};

    #[test]
    fn test_parse_scanned_qr_pair_and_receive_urls() {
        let pair_json = serde_json::to_string(&PairingQrPayload {
            v: 1,
            id: "pc-123".into(),
            name: "Sharad-PC".into(),
            addrs: vec!["192.168.1.10:49210".into()],
            fp: "a".repeat(64),
            secret: "deadbeef".repeat(4),
        })
        .unwrap();

        match parse_scanned_qr(pair_json).unwrap() {
            ScannedQrAction::PairPc { pc_id, addrs, .. } => {
                assert_eq!(pc_id, "pc-123");
                assert_eq!(addrs, vec!["192.168.1.10:49210"]);
            }
            _ => panic!("Expected PairPc"),
        }

        match parse_scanned_qr("http://192.168.1.50:50001/r/abcdef0123456789abcdef0123456789".into()).unwrap() {
            ScannedQrAction::ReceiveDropzone {
                qr_url,
                upload_url,
                text_url,
                is_internet,
                ..
            } => {
                assert_eq!(qr_url, "http://192.168.1.50:50001/r/abcdef0123456789abcdef0123456789");
                assert_eq!(upload_url, "http://192.168.1.50:50001/upload/abcdef0123456789abcdef0123456789");
                assert_eq!(text_url, "http://192.168.1.50:50001/text/abcdef0123456789abcdef0123456789");
                assert!(!is_internet);
            }
            _ => panic!("Expected ReceiveDropzone"),
        }

        let err_plain = parse_scanned_qr("hello world".into()).unwrap_err().to_string();
        assert!(!err_plain.contains("relative URL"), "Unexpected raw error: {err_plain}");
        assert!(parse_scanned_qr("https://example.com/not-receive".into()).is_err());

        match parse_scanned_qr("https://demo.trycloudflare.com/s/tok12345".into()).unwrap() {
            ScannedQrAction::SharePortal {
                qr_url,
                info_url,
                notify_url,
                is_internet,
                ..
            } => {
                assert_eq!(qr_url, "https://demo.trycloudflare.com/s/tok12345");
                assert_eq!(info_url, "https://demo.trycloudflare.com/api/info/tok12345");
                assert_eq!(notify_url, "https://demo.trycloudflare.com/api/notify/tok12345");
                assert!(is_internet);
            }
            _ => panic!("Expected SharePortal"),
        }
    }

    #[test]
    fn test_pinned_tls_pairing_and_mitm_rejection() {
        let cert = rcgen::generate_simple_self_signed(vec!["localhost".into()]).unwrap();
        let cert_der = cert.cert.der().clone();
        let fp_hex: String = Sha256::digest(cert_der.as_ref())
            .iter()
            .map(|b| format!("{:02x}", b))
            .collect();
        let wrong_fp = "0".repeat(64);

        let key_der = rustls::pki_types::PrivateKeyDer::Pkcs8(cert.key_pair.serialize_der().into());
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let srv_cfg = Arc::new(
            rustls::ServerConfig::builder_with_provider(provider)
                .with_safe_default_protocol_versions()
                .unwrap()
                .with_no_client_auth()
                .with_single_cert(vec![cert_der], key_der)
                .unwrap(),
        );

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_srv = stop.clone();

        let handle = std::thread::spawn(move || {
            for stream in listener.incoming() {
                if stop_srv.load(Ordering::Relaxed) {
                    break;
                }
                if let Ok(tcp) = stream {
                    let cfg = srv_cfg.clone();
                    std::thread::spawn(move || {
                        let Ok(conn) = rustls::ServerConnection::new(cfg) else {
                            return;
                        };
                        let mut tls = rustls::StreamOwned::new(conn, tcp);
                        let mut req_buf = [0u8; 2048];
                        if tls.read(&mut req_buf).unwrap_or(0) > 0 {
                            let body = r#"{"pc_id":"pc-1","pc_name":"TestPC","device_token":"tok123"}"#;
                            let resp = format!(
                                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                                body.len(),
                                body
                            );
                            let _ = tls.write_all(resp.as_bytes());
                            let _ = tls.flush();
                        }
                    });
                }
            }
        });

        let valid_qr = serde_json::to_string(&PairingQrPayload {
            v: 1,
            id: "pc-1".into(),
            name: "TestPC".into(),
            addrs: vec![format!("127.0.0.1:{port}")],
            fp: fp_hex.clone(),
            secret: "sec".into(),
        })
        .unwrap();

        let creds = pair_with_pc(valid_qr, "mob-1".into(), "Pixel".into()).unwrap();
        assert_eq!(creds.pc_id, "pc-1");
        assert_eq!(creds.device_token, "tok123");

        let bad_qr = serde_json::to_string(&PairingQrPayload {
            v: 1,
            id: "pc-1".into(),
            name: "TestPC".into(),
            addrs: vec![format!("127.0.0.1:{port}")],
            fp: wrong_fp,
            secret: "sec".into(),
        })
        .unwrap();
        assert!(pair_with_pc(bad_qr, "mob-1".into(), "Pixel".into()).is_err());

        stop.store(true, Ordering::Relaxed);
        let _ = TcpStream::connect(format!("127.0.0.1:{port}"));
        let _ = handle.join();
    }

    #[test]
    fn test_head_and_chunked_http_response_parsing() {
        use std::io::Cursor;

        let mut head_cursor = Cursor::new(
            b"HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 4096\r\nConnection: close\r\n\r\n"
                .as_slice(),
        );
        let (code, _, body) = read_http_response(&mut head_cursor, true).unwrap();
        assert_eq!(code, 200);
        assert!(body.is_empty());

        let mut chunked_cursor = Cursor::new(
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n13\r\n{\"ok\":true,\"count\":\r\n2\r\n1}\r\n0\r\n\r\n"
                .as_slice(),
        );
        let (code2, _, body2) = read_http_response(&mut chunked_cursor, false).unwrap();
        assert_eq!(code2, 200);
        assert_eq!(body2, br#"{"ok":true,"count":1}"#);
    }

    #[test]
    fn test_pairing_validation_and_many_headers_drain() {
        let non_hex_fp = serde_json::to_string(&PairingQrPayload {
            v: 1,
            id: "pc-1".into(),
            name: "PC".into(),
            addrs: vec!["127.0.0.1:4444".into()],
            fp: "z".repeat(64),
            secret: "sec".into(),
        })
        .unwrap();
        assert!(parse_scanned_qr(non_hex_fp.clone()).is_err());
        assert!(pair_with_pc(non_hex_fp, "m".into(), "Phone".into()).is_err());

        let v2_qr = serde_json::to_string(&PairingQrPayload {
            v: 2,
            id: "pc-1".into(),
            name: "PC".into(),
            addrs: vec!["127.0.0.1:4444".into()],
            fp: "a".repeat(64),
            secret: "sec".into(),
        })
        .unwrap();
        assert!(pair_with_pc(v2_qr, "m".into(), "Phone".into()).is_err());

        let mut raw = String::from("HTTP/1.1 200 OK\r\n");
        for i in 0..70 {
            raw.push_str(&format!("X-Extra-{i}: val{i}\r\n"));
        }
        raw.push_str("\r\nBODY");
        let mut cursor = std::io::Cursor::new(raw.as_bytes());
        let (code, hdrs, body) = read_http_response(&mut cursor, false).unwrap();
        assert_eq!(code, 200);
        assert_eq!(hdrs.len(), 64);
        assert_eq!(body, b"BODY");
    }
}
