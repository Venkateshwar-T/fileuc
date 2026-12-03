use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[allow(dead_code)]
const CREATE_NO_WINDOW: u32 = 0x08000000;

static FFMPEG_INSTALL_LOCK: AtomicBool = AtomicBool::new(false);
static DOCX_INSTALL_LOCK: AtomicBool = AtomicBool::new(false);

const UV_ZIP_URL: &str =
    "https://github.com/astral-sh/uv/releases/latest/download/uv-x86_64-pc-windows-msvc.zip";
const UV_SHA256_URL: &str =
    "https://github.com/astral-sh/uv/releases/latest/download/uv-x86_64-pc-windows-msvc.zip.sha256";
const FFMPEG_URLS: &[&str] = &[
    "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip",
    "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip",
];

struct InstallGuard<'a>(&'a AtomicBool);
impl Drop for InstallGuard<'_> {
    fn drop(&mut self) {
        self.0.store(false, Ordering::Release);
    }
}

fn acquire_install_guard(flag: &'static AtomicBool, label: &str) -> Result<InstallGuard<'static>, String> {
    if flag
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return Err(format!("{label} installation is already in progress."));
    }
    Ok(InstallGuard(flag))
}

fn fileuc_local_root() -> PathBuf {
    if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
        if !local_app_data.trim().is_empty() {
            return PathBuf::from(local_app_data).join("FileUC");
        }
    }
    PathBuf::from(".")
}

pub fn plugins_dir() -> PathBuf {
    fileuc_local_root().join("plugins")
}

fn bin_dir() -> PathBuf {
    fileuc_local_root().join("bin")
}

fn bundled_ffmpeg_candidate() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let parent = exe.parent()?;
    let direct = parent.join("engines").join("ffmpeg").join("ffmpeg.exe");
    direct.is_file().then_some(direct)
}

pub fn is_docx_installed() -> bool {
    let base = plugins_dir().join("pdf2docx");
    let docx_py = base.join("Scripts").join("python.exe");
    let site_pkg = base.join("Lib").join("site-packages").join("pdf2docx");
    docx_py.is_file() && site_pkg.is_dir()
}

pub fn is_ffmpeg_installed() -> bool {
    let managed = plugins_dir().join("ffmpeg").join("ffmpeg.exe");
    managed.is_file() || bundled_ffmpeg_candidate().is_some()
}

pub fn uninstall_docx() -> std::io::Result<()> {
    let docx_dir = plugins_dir().join("pdf2docx");
    if docx_dir.exists() {
        std::fs::remove_dir_all(&docx_dir)?;
    }
    let py_dir = plugins_dir().join("python");
    if py_dir.exists() {
        let _ = std::fs::remove_dir_all(&py_dir);
    }
    let cache_dir = plugins_dir().join("uv-cache");
    if cache_dir.exists() {
        let _ = std::fs::remove_dir_all(&cache_dir);
    }
    Ok(())
}

pub fn uninstall_ffmpeg() -> std::io::Result<()> {
    let ffmpeg_dir = plugins_dir().join("ffmpeg");
    if ffmpeg_dir.exists() {
        std::fs::remove_dir_all(&ffmpeg_dir)?;
    }
    Ok(())
}

fn parse_sha256_sum(raw: &str) -> Option<String> {
    let token = raw.split_whitespace().next()?.trim().to_ascii_lowercase();
    if token.len() == 64 && token.bytes().all(|b| b.is_ascii_hexdigit()) {
        Some(token)
    } else {
        None
    }
}

fn compute_sha256_hex(path: &Path) -> Result<String, String> {
    let mut cmd = Command::new("powershell");
    cmd.args([
        "-NoProfile",
        "-NonInteractive",
        "-Command",
        "(Get-FileHash -Path $env:FILEUC_HASH_FILE -Algorithm SHA256).Hash",
    ]);
    cmd.env("FILEUC_HASH_FILE", path);
    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let out = cmd
        .output()
        .map_err(|e| format!("Failed to compute SHA-256: {e}"))?;
    if !out.status.success() {
        return Err("Failed to compute file SHA-256 checksum".to_string());
    }
    let text = String::from_utf8_lossy(&out.stdout);
    parse_sha256_sum(&text).ok_or_else(|| "Unexpected SHA-256 output format".to_string())
}

fn download_with_progress<F>(
    url: &str,
    dest_path: &Path,
    min_bytes: u64,
    start_pct: f32,
    end_pct: f32,
    approx_total_bytes: u64,
    label_prefix: &str,
    progress_cb: &F,
) -> Result<(), String>
where
    F: Fn(f32, &str),
{
    let part_path = dest_path.with_extension("part");
    let _ = std::fs::remove_file(&part_path);
    let _ = std::fs::remove_file(dest_path);

    let mut curl_cmd = Command::new("curl.exe");
    curl_cmd.args([
        "-sSLf",
        "--connect-timeout",
        "15",
        "--max-time",
        "600",
        "--speed-limit",
        "8192",
        "--speed-time",
        "30",
        "-o",
        &part_path.to_string_lossy(),
        url,
    ]);
    #[cfg(windows)]
    {
        curl_cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let curl_result = match curl_cmd.spawn() {
        Ok(mut child) => {
            let mut last_pct = -1i32;
            loop {
                match child.try_wait() {
                    Ok(Some(status)) => {
                        break if status.success() {
                            Ok(())
                        } else {
                            Err(format!(
                                "Download stalled or failed (curl exit {:?})",
                                status.code()
                            ))
                        };
                    }
                    Ok(None) => {
                        let downloaded = std::fs::metadata(&part_path)
                            .map(|m| m.len())
                            .unwrap_or(0);
                        let frac = if approx_total_bytes > 0 {
                            (downloaded as f32 / approx_total_bytes as f32).clamp(0.0, 0.96)
                        } else {
                            0.35
                        };
                        let cur_pct = start_pct + (end_pct - start_pct) * frac;
                        let pct_int = (cur_pct * 100.0).round() as i32;
                        if pct_int != last_pct {
                            last_pct = pct_int;
                            let mb = downloaded as f64 / (1024.0 * 1024.0);
                            if mb >= 0.5 {
                                progress_cb(cur_pct, &format!("{label_prefix} ({mb:.1} MB)..."));
                            } else {
                                progress_cb(cur_pct, label_prefix);
                            }
                        }
                        std::thread::sleep(Duration::from_millis(250));
                    }
                    Err(e) => break Err(format!("Failed while waiting for download: {e}")),
                }
            }
        }
        Err(_) => {
            // Fallback to PowerShell if curl.exe is unavailable on older systems
            progress_cb(start_pct, label_prefix);
            let mut ps_cmd = Command::new("powershell");
            ps_cmd.args([
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; Invoke-WebRequest -UseBasicParsing -TimeoutSec 120 -Uri $env:FILEUC_DL_URL -OutFile $env:FILEUC_DL_OUT",
            ]);
            ps_cmd.env("FILEUC_DL_URL", url);
            ps_cmd.env("FILEUC_DL_OUT", &part_path);
            #[cfg(windows)]
            {
                ps_cmd.creation_flags(CREATE_NO_WINDOW);
            }
            let status = ps_cmd
                .status()
                .map_err(|e| format!("PowerShell download failed: {e}"))?;
            if status.success() {
                Ok(())
            } else {
                Err("PowerShell download failed".to_string())
            }
        }
    };

    if let Err(err) = curl_result {
        let _ = std::fs::remove_file(&part_path);
        return Err(err);
    }

    let size = std::fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0);
    if size < min_bytes {
        let _ = std::fs::remove_file(&part_path);
        return Err(format!(
            "Downloaded file was incomplete ({size} bytes received)"
        ));
    }

    std::fs::rename(&part_path, dest_path).map_err(|e| {
        let _ = std::fs::remove_file(&part_path);
        format!("Failed to finalize downloaded archive: {e}")
    })
}

fn fetch_small_text(url: &str) -> Result<String, String> {
    let mut cmd = Command::new("curl.exe");
    cmd.args([
        "-sSLf",
        "--connect-timeout",
        "15",
        "--max-time",
        "30",
        url,
    ]);
    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    if let Ok(out) = cmd.output() {
        if out.status.success() {
            return Ok(String::from_utf8_lossy(&out.stdout).to_string());
        }
    }

    let mut ps_cmd = Command::new("powershell");
    ps_cmd.args([
        "-NoProfile",
        "-NonInteractive",
        "-Command",
        "[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; (Invoke-WebRequest -UseBasicParsing -TimeoutSec 30 -Uri $env:FILEUC_DL_URL).Content",
    ]);
    ps_cmd.env("FILEUC_DL_URL", url);
    #[cfg(windows)]
    {
        ps_cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let out = ps_cmd
        .output()
        .map_err(|e| format!("Checksum fetch failed: {e}"))?;
    if out.status.success() {
        Ok(String::from_utf8_lossy(&out.stdout).to_string())
    } else {
        Err("Failed to download SHA-256 verification file".to_string())
    }
}

fn extract_zip_archive(zip_path: &Path, dest_dir: &Path) -> Result<(), String> {
    let _ = std::fs::create_dir_all(dest_dir);

    let mut tar_cmd = Command::new("tar.exe");
    tar_cmd.args([
        "-xf",
        &zip_path.to_string_lossy(),
        "-C",
        &dest_dir.to_string_lossy(),
    ]);
    #[cfg(windows)]
    {
        tar_cmd.creation_flags(CREATE_NO_WINDOW);
    }
    if let Ok(status) = tar_cmd.status() {
        if status.success() {
            return Ok(());
        }
    }

    let mut ps_cmd = Command::new("powershell");
    ps_cmd.args([
        "-NoProfile",
        "-NonInteractive",
        "-Command",
        "Expand-Archive -Path $env:FILEUC_ZIP_PATH -DestinationPath $env:FILEUC_ZIP_DEST -Force",
    ]);
    ps_cmd.env("FILEUC_ZIP_PATH", zip_path);
    ps_cmd.env("FILEUC_ZIP_DEST", dest_dir);
    #[cfg(windows)]
    {
        ps_cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let ps_status = ps_cmd
        .status()
        .map_err(|e| format!("Archive extraction failed: {e}"))?;
    if ps_status.success() {
        Ok(())
    } else {
        Err("Failed to extract downloaded ZIP archive".to_string())
    }
}

fn find_binary_in_extracted(root: &Path, exe_name: &str) -> Option<PathBuf> {
    let direct = root.join(exe_name);
    if direct.is_file() {
        return Some(direct);
    }
    let entries = std::fs::read_dir(root).ok()?;
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_dir() {
            continue;
        }
        let nested = path.join(exe_name);
        if nested.is_file() {
            return Some(nested);
        }
        let nested_bin = path.join("bin").join(exe_name);
        if nested_bin.is_file() {
            return Some(nested_bin);
        }
    }
    None
}

fn ensure_uv<F>(progress_cb: &F) -> Result<PathBuf, String>
where
    F: Fn(f32, &str),
{
    let bin = bin_dir();
    let local_uv = bin.join("uv.exe");
    if local_uv.is_file() {
        let mut check = Command::new(&local_uv);
        check.arg("--version");
        #[cfg(windows)]
        {
            check.creation_flags(CREATE_NO_WINDOW);
        }
        if let Ok(out) = check.output() {
            if out.status.success() {
                return Ok(local_uv);
            }
        }
        let _ = std::fs::remove_file(&local_uv);
    }

    std::fs::create_dir_all(&bin)
        .map_err(|e| format!("Failed to create FileUC bin directory: {e}"))?;

    progress_cb(0.05, "Fetching runtime installer checksum...");
    let sha_text = fetch_small_text(UV_SHA256_URL)?;
    let expected_sha = parse_sha256_sum(&sha_text)
        .ok_or_else(|| "Invalid uv SHA-256 checksum metadata".to_string())?;

    let zip_path = bin.join("uv-download.zip");
    let extract_dir = bin.join("_uv_tmp");
    let _ = std::fs::remove_dir_all(&extract_dir);

    download_with_progress(
        UV_ZIP_URL,
        &zip_path,
        1_000_000,
        0.06,
        0.16,
        18 * 1024 * 1024,
        "Downloading standalone runtime manager",
        progress_cb,
    )?;

    let actual_sha = match compute_sha256_hex(&zip_path) {
        Ok(h) => h,
        Err(e) => {
            let _ = std::fs::remove_file(&zip_path);
            return Err(e);
        }
    };
    if actual_sha != expected_sha {
        let _ = std::fs::remove_file(&zip_path);
        return Err("uv archive checksum verification failed".to_string());
    }

    progress_cb(0.18, "Preparing isolated Python manager...");
    let extract_res = extract_zip_archive(&zip_path, &extract_dir);
    let _ = std::fs::remove_file(&zip_path);
    extract_res?;

    let found_uv = find_binary_in_extracted(&extract_dir, "uv.exe").ok_or_else(|| {
        let _ = std::fs::remove_dir_all(&extract_dir);
        "uv.exe was not found in downloaded archive".to_string()
    })?;

    let tmp_uv = bin.join("uv.exe.tmp");
    let _ = std::fs::remove_file(&tmp_uv);
    std::fs::copy(&found_uv, &tmp_uv).map_err(|e| {
        let _ = std::fs::remove_dir_all(&extract_dir);
        format!("Failed to install uv.exe: {e}")
    })?;
    let _ = std::fs::remove_dir_all(&extract_dir);
    std::fs::rename(&tmp_uv, &local_uv).map_err(|e| {
        let _ = std::fs::remove_file(&tmp_uv);
        format!("Failed to finalize uv.exe: {e}")
    })?;

    Ok(local_uv)
}

pub fn install_docx<F>(progress_cb: F) -> Result<(), String>
where
    F: Fn(f32, &str) + Send + 'static,
{
    let _guard = acquire_install_guard(&DOCX_INSTALL_LOCK, "Office & Document Intelligence")?;

    let plugins = plugins_dir();
    let target_dir = plugins.join("pdf2docx");
    let managed_python_dir = plugins.join("python");
    let uv_cache_dir = plugins.join("uv-cache");
    std::fs::create_dir_all(&plugins)
        .map_err(|e| format!("Failed to create plugins directory: {e}"))?;

    let uv_bin = ensure_uv(&progress_cb)?;

    let res: Result<(), String> = (|| {
        std::fs::create_dir_all(&managed_python_dir)
            .map_err(|e| format!("Failed to prepare Python runtime folder: {e}"))?;

        progress_cb(0.22, "Downloading Python 3.13 & creating isolated environment...");

        let mut venv_cmd = Command::new(&uv_bin);
        venv_cmd.args([
            "venv",
            &target_dir.to_string_lossy(),
            "--python",
            "3.13",
            "--managed-python",
            "--clear",
        ]);
        venv_cmd.env("UV_PYTHON_INSTALL_DIR", &managed_python_dir);
        venv_cmd.env("UV_CACHE_DIR", &uv_cache_dir);
        venv_cmd.env("UV_PYTHON_PREFERENCE", "only-managed");
        #[cfg(windows)]
        {
            venv_cmd.creation_flags(CREATE_NO_WINDOW);
        }

        let venv_out = venv_cmd
            .output()
            .map_err(|e| format!("Failed to launch uv venv: {e}"))?;

        if !venv_out.status.success() {
            let stderr = String::from_utf8_lossy(&venv_out.stderr);
            let detail = stderr.lines().last().unwrap_or("unknown error").trim();
            return Err(format!("Failed to set up Python environment: {detail}"));
        }

        progress_cb(0.45, "Downloading Office, PDF & OCR packages (~120 MB)...");

        let python_exe = target_dir.join("Scripts").join("python.exe");
        let mut pip_cmd = Command::new(&uv_bin);
        pip_cmd.args([
            "pip",
            "install",
            "--python",
            &python_exe.to_string_lossy(),
            "pdf2docx",
            "openpyxl",
            "reportlab",
            "pdfplumber",
            "rapidocr-onnxruntime",
        ]);
        pip_cmd.env("UV_PYTHON_INSTALL_DIR", &managed_python_dir);
        pip_cmd.env("UV_CACHE_DIR", &uv_cache_dir);
        #[cfg(windows)]
        {
            pip_cmd.creation_flags(CREATE_NO_WINDOW);
        }

        let pip_out = pip_cmd
            .output()
            .map_err(|e| format!("Failed to install Office engine packages: {e}"))?;

        if !pip_out.status.success() {
            let stderr = String::from_utf8_lossy(&pip_out.stderr);
            let detail = stderr.lines().last().unwrap_or("check your internet connection").trim();
            return Err(format!("Failed to install Office packages: {detail}"));
        }

        progress_cb(0.95, "Validating Office & OCR installation...");

        let mut check_cmd = Command::new(&python_exe);
        check_cmd.args([
            "-c",
            "import pdf2docx; import openpyxl; import reportlab; import pdfplumber; import rapidocr_onnxruntime",
        ]);
        #[cfg(windows)]
        {
            check_cmd.creation_flags(CREATE_NO_WINDOW);
        }

        match check_cmd.output() {
            Ok(out) if out.status.success() => {
                progress_cb(1.0, "Ready");
                Ok(())
            }
            Ok(out) => {
                let stderr = String::from_utf8_lossy(&out.stderr);
                let detail = stderr.lines().last().unwrap_or("import error").trim();
                Err(format!("Office engine validation failed: {detail}"))
            }
            Err(e) => Err(format!("Failed to run validation check: {e}")),
        }
    })();

    let _ = std::fs::remove_dir_all(&uv_cache_dir);
    if res.is_err() {
        let _ = std::fs::remove_dir_all(&target_dir);
    }
    res
}

pub fn install_ffmpeg<F>(progress_cb: F) -> Result<(), String>
where
    F: Fn(f32, &str) + Send + 'static,
{
    let _guard = acquire_install_guard(&FFMPEG_INSTALL_LOCK, "FFmpeg Media Engine")?;

    let target_dir = plugins_dir().join("ffmpeg");
    let extract_tmp = target_dir.join("_extract_tmp");
    let zip_path = plugins_dir().join("ffmpeg.zip");

    let _ = std::fs::remove_dir_all(&extract_tmp);
    let _ = std::fs::remove_file(&zip_path);
    std::fs::create_dir_all(&target_dir)
        .map_err(|e| format!("Failed to create FFmpeg plugin folder: {e}"))?;

    progress_cb(0.08, "Connecting to FFmpeg mirror...");

    let mut last_err = String::from("Unable to reach any FFmpeg download mirror");
    let mut downloaded = false;
    for (idx, url) in FFMPEG_URLS.iter().enumerate() {
        let label = if idx == 0 {
            "Downloading FFmpeg Media Engine"
        } else {
            "Primary mirror unavailable — trying backup mirror"
        };
        match download_with_progress(
            url,
            &zip_path,
            10 * 1024 * 1024,
            0.10,
            0.72,
            95 * 1024 * 1024,
            label,
            &progress_cb,
        ) {
            Ok(()) => {
                downloaded = true;
                break;
            }
            Err(e) => {
                last_err = e;
            }
        }
    }

    if !downloaded {
        let _ = std::fs::remove_file(&zip_path);
        return Err(format!("FFmpeg download failed: {last_err}"));
    }

    progress_cb(0.78, "Extracting FFmpeg binaries...");
    let extract_res = extract_zip_archive(&zip_path, &extract_tmp);
    let _ = std::fs::remove_file(&zip_path);
    if let Err(e) = extract_res {
        let _ = std::fs::remove_dir_all(&extract_tmp);
        return Err(e);
    }

    progress_cb(0.90, "Verifying FFmpeg executable...");
    let direct_exe = target_dir.join("ffmpeg.exe");
    let found_exe = find_binary_in_extracted(&extract_tmp, "ffmpeg.exe");
    let Some(src_exe) = found_exe else {
        let _ = std::fs::remove_dir_all(&extract_tmp);
        return Err("FFmpeg extraction completed but ffmpeg.exe was not found".to_string());
    };

    let tmp_exe = target_dir.join("ffmpeg.exe.tmp");
    let _ = std::fs::remove_file(&tmp_exe);
    if let Err(e) = std::fs::copy(&src_exe, &tmp_exe) {
        let _ = std::fs::remove_dir_all(&extract_tmp);
        return Err(format!("Failed to stage ffmpeg.exe: {e}"));
    }
    let _ = std::fs::remove_dir_all(&extract_tmp);

    if let Err(e) = std::fs::rename(&tmp_exe, &direct_exe) {
        let _ = std::fs::remove_file(&tmp_exe);
        return Err(format!("Failed to finalize ffmpeg.exe: {e}"));
    }

    let mut verify = Command::new(&direct_exe);
    verify.arg("-version");
    #[cfg(windows)]
    {
        verify.creation_flags(CREATE_NO_WINDOW);
    }
    match verify.output() {
        Ok(out) if out.status.success() && is_ffmpeg_installed() => {
            progress_cb(1.0, "Ready");
            Ok(())
        }
        _ => {
            let _ = std::fs::remove_file(&direct_exe);
            Err("Downloaded ffmpeg.exe failed verification check".to_string())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_sha256_sum_accepts_hash_and_filename_format() {
        let valid = "a3f5c0123456789abcdef0123456789abcdef0123456789abcdef0123456789a  uv-x86_64-pc-windows-msvc.zip\n";
        assert_eq!(
            parse_sha256_sum(valid).as_deref(),
            Some("a3f5c0123456789abcdef0123456789abcdef0123456789abcdef0123456789a")
        );
        assert_eq!(parse_sha256_sum("not-a-hash"), None);
        assert_eq!(parse_sha256_sum("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"), None);
    }
}
