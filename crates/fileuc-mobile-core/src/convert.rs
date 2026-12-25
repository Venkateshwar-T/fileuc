use crate::MobileCoreError;
use fileuc_convert::{
    archive, data, doc, excel, image as img_conv, metadata_strip, output, pdf, pptx, renamer,
    size_reducer, svg, text,
};
use fileuc_types::{ConvertError, ImageFormat};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

#[derive(Debug, Clone, Default, uniffi::Record)]
pub struct MobileConversionOptions {
    pub password: Option<String>,
    pub target_bytes: Option<u64>,
    pub resize_width: Option<u32>,
    pub resize_height: Option<u32>,
    pub rename_base: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobileConversionOutput {
    pub output_paths: Vec<String>,
    pub is_multi_dir: bool,
    pub folder_name: String,
    pub errors: Vec<String>,
}

#[uniffi::export(callback_interface)]
pub trait ConversionProgressCallback: Send + Sync {
    fn on_progress(&self, percent: u8, current_item: String);
    fn is_cancelled(&self) -> bool;
}

impl From<ConvertError> for MobileCoreError {
    fn from(err: ConvertError) -> Self {
        match err {
            ConvertError::SourceNotFound(p) => MobileCoreError::Io {
                msg: format!("Source file missing: {p}"),
            },
            ConvertError::SourceLocked(p) => MobileCoreError::Io {
                msg: format!("File permission locked: {p}"),
            },
            ConvertError::UnsupportedFormat(ext) => MobileCoreError::Conversion {
                msg: format!("Unsupported format: {ext}"),
            },
            ConvertError::EngineMissing(msg) | ConvertError::ConverterError(msg) => {
                MobileCoreError::Conversion { msg }
            }
            ConvertError::IoError(msg) => MobileCoreError::Io { msg },
        }
    }
}

fn canonicalize_ext(ext: &str) -> &str {
    match ext {
        "jpeg" => "jpg",
        "tiff" => "tif",
        "htm" => "html",
        other => other,
    }
}

fn categorize_ext(ext: &str) -> &'static str {
    match ext.to_ascii_lowercase().as_str() {
        "jpg" | "jpeg" | "png" | "webp" | "bmp" | "tiff" | "tif" | "ico" | "heic" | "heif"
        | "avif" => "image",
        "svg" => "svg",
        "pdf" => "pdf",
        "doc" | "docx" => "word",
        "ppt" | "pptx" => "pptx",
        "xlsx" | "xls" => "excel",
        "csv" => "csv",
        "json" => "json",
        "md" | "markdown" => "md",
        "txt" => "txt",
        "html" | "htm" => "html",
        "mp4" | "mov" | "mkv" | "webm" | "avi" | "3gp" => "video",
        "mp3" | "wav" | "ogg" | "aac" | "flac" | "m4a" | "opus" => "audio",
        "zip" | "tar" | "gz" | "tgz" => "archive",
        _ => "other",
    }
}

/// Returns ordered mobile conversion action IDs matching desktop smart-filter categories.
#[uniffi::export]
pub fn detect_mobile_actions(file_names: Vec<String>, is_pdf_locked: Vec<bool>) -> Vec<String> {
    if file_names.is_empty() {
        return vec!["create_zip".into()];
    }

    let exts: Vec<String> = file_names
        .iter()
        .map(|f| {
            Path::new(f)
                .extension()
                .and_then(|s| s.to_str())
                .map(|s| s.to_ascii_lowercase())
                .unwrap_or_default()
        })
        .collect();
    let cats: Vec<&'static str> = exts.iter().map(|e| categorize_ext(e)).collect();
    let first = cats[0];
    let all_same = cats.iter().all(|&c| c == first);

    let mut actions: Vec<&'static str> = if all_same {
        match first {
            "image" => {
                let mut list = vec![
                    "to_png",
                    "to_jpg",
                    "to_webp",
                    "to_bmp",
                    "to_ico",
                    "to_tiff",
                    "to_grayscale",
                    "resize",
                    "to_svg",
                    "create_icon_pack",
                    "to_pdf",
                    "reduce_size",
                    "strip_metadata",
                ];
                let first_canon = canonicalize_ext(&exts[0]);
                if exts.iter().all(|e| canonicalize_ext(e) == first_canon) {
                    match first_canon {
                        "png" => list.retain(|&a| a != "to_png"),
                        "jpg" => list.retain(|&a| a != "to_jpg"),
                        "webp" => list.retain(|&a| a != "to_webp"),
                        "bmp" => list.retain(|&a| a != "to_bmp"),
                        "tif" => list.retain(|&a| a != "to_tiff"),
                        "ico" => list.retain(|&a| a != "to_ico"),
                        _ => {}
                    }
                }
                list
            }
            "svg" => vec![
                "to_png",
                "to_jpg",
                "to_webp",
                "create_icon_pack",
                "create_zip",
            ],
            "pdf" => {
                let all_locked =
                    !is_pdf_locked.is_empty() && is_pdf_locked.iter().all(|&locked| locked);
                let mut list = Vec::new();
                if file_names.len() > 1 {
                    if all_locked {
                        list.push("unlock_pdf");
                    }
                    list.extend([
                        "merge_pdf",
                        "pdf_to_images",
                        "pdf_to_docx",
                        "pdf_to_excel",
                        "compress_pdf",
                        "reduce_size",
                    ]);
                } else {
                    if all_locked {
                        list.push("unlock_pdf");
                    } else {
                        list.push("lock_pdf");
                    }
                    list.extend([
                        "split_pdf",
                        "pdf_to_images",
                        "pdf_to_docx",
                        "pdf_to_excel",
                        "compress_pdf",
                        "reduce_size",
                    ]);
                }
                list
            }
            "word" => vec!["doc_to_pdf", "reduce_size", "create_zip"],
            "pptx" => vec!["pptx_to_pdf", "reduce_size", "create_zip"],
            "excel" => vec![
                "excel_to_pdf",
                "xlsx_to_csv",
                "xlsx_to_json",
                "reduce_size",
                "create_zip",
            ],
            "csv" => vec!["csv_to_xlsx", "csv_to_json", "create_zip"],
            "json" => vec!["json_to_xlsx", "json_to_csv", "create_zip"],
            "md" => vec!["md_to_pdf", "to_html", "md_to_txt", "create_zip"],
            "txt" => vec!["txt_to_pdf", "to_html", "txt_to_md", "create_zip"],
            "html" => vec!["html_to_pdf", "create_zip"],
            "video" => vec!["compress_video", "video_to_gif", "video_to_m4a", "to_wav"],
            "audio" => vec!["to_aac", "to_wav"],
            "archive" => vec!["extract_archive"],
            _ => vec!["create_zip"],
        }
    } else if cats.iter().all(|&c| c == "image" || c == "svg") {
        vec!["to_png", "to_jpg", "to_webp", "to_pdf", "create_zip"]
    } else {
        vec!["create_zip"]
    };

    if file_names.len() > 1 && !actions.contains(&"bulk_rename") {
        actions.push("bulk_rename");
    }
    if !actions.contains(&"create_zip") && first != "archive" {
        actions.push("create_zip");
    }

    actions.into_iter().map(str::to_string).collect()
}

#[uniffi::export]
pub fn is_pdf_file_encrypted(path: String) -> bool {
    pdf::is_pdf_password_protected(Path::new(&path))
}

fn ensure_unique_out_path(dir: &Path, file_name: &str) -> PathBuf {
    let candidate = dir.join(file_name);
    if !candidate.exists() {
        return candidate;
    }
    let p = Path::new(file_name);
    let stem = p
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("output");
    let ext = p.extension().and_then(|s| s.to_str()).unwrap_or("");
    for i in 2..1000 {
        let name = if ext.is_empty() {
            format!("{stem} ({i})")
        } else {
            format!("{stem} ({i}).{ext}")
        };
        let c = dir.join(name);
        if !c.exists() {
            return c;
        }
    }
    candidate
}

fn move_into_output_dir(generated: PathBuf, out_dir: &Path) -> Result<PathBuf, ConvertError> {
    if generated.parent() == Some(out_dir) {
        return Ok(generated);
    }
    let name = generated
        .file_name()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "output.bin".to_string());
    let dest = ensure_unique_out_path(out_dir, &name);
    if std::fs::rename(&generated, &dest).is_err() {
        std::fs::copy(&generated, &dest).map_err(|e| ConvertError::IoError(e.to_string()))?;
        let _ = std::fs::remove_file(&generated);
    }
    Ok(dest)
}

fn suffixed_name(src: &Path, suffix: &str, ext: &str, strip: Option<&str>) -> String {
    let mut stem = src
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("output")
        .to_string();
    if let Some(s) = strip {
        if stem.ends_with(s) {
            stem.truncate(stem.len() - s.len());
        }
    }
    let clean_ext = ext.trim_start_matches('.');
    if clean_ext.is_empty() {
        format!("{stem}{suffix}")
    } else {
        format!("{stem}{suffix}.{clean_ext}")
    }
}

/// Runs pure-Rust file conversions into `output_dir`, reporting cooperative progress & cancellation.
#[uniffi::export]
pub fn run_mobile_conversion(
    action_id: String,
    input_paths: Vec<String>,
    output_dir: String,
    options: MobileConversionOptions,
    callback: Box<dyn ConversionProgressCallback>,
) -> Result<MobileConversionOutput, MobileCoreError> {
    if input_paths.is_empty() {
        return Err(MobileCoreError::Conversion {
            msg: "No input files selected".into(),
        });
    }
    let out_dir = PathBuf::from(&output_dir);
    std::fs::create_dir_all(&out_dir).map_err(|e| MobileCoreError::Io { msg: e.to_string() })?;

    let inputs: Vec<PathBuf> = input_paths.iter().map(PathBuf::from).collect();
    let total = inputs.len().max(1);
    let mut outputs: Vec<String> = Vec::new();
    let mut errors: Vec<String> = Vec::new();
    let mut is_multi_dir = false;
    let mut folder_name = String::new();

    callback.on_progress(
        1,
        inputs[0]
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_default(),
    );

    match action_id.as_str() {
        "to_png" | "to_jpg" | "to_jpeg" | "to_webp" | "to_bmp" | "to_ico" | "to_tiff"
        | "to_grayscale" | "resize" => {
            let (fmt, custom_ext, grayscale, resize) = match action_id.as_str() {
                "to_png" => (ImageFormat::Png, None, false, None),
                "to_jpg" => (ImageFormat::Jpeg, None, false, None),
                "to_jpeg" => (ImageFormat::Jpeg, Some("jpeg"), false, None),
                "to_webp" => (ImageFormat::WebP, None, false, None),
                "to_bmp" => (ImageFormat::Bmp, None, false, None),
                "to_ico" => (ImageFormat::Ico, None, false, None),
                "to_tiff" => (ImageFormat::Tiff, None, false, None),
                "to_grayscale" => (ImageFormat::Png, None, true, None),
                "resize" => (
                    ImageFormat::Png,
                    None,
                    false,
                    Some(img_conv::ResizeSpec {
                        width: options.resize_width.unwrap_or(1920).max(16),
                        height: options.resize_height.unwrap_or(1080).max(16),
                    }),
                ),
                _ => unreachable!(),
            };
            let opts = img_conv::ImageOptions {
                quality: None,
                resize,
                grayscale,
                custom_ext,
            };
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src
                    .file_name()
                    .map(|s| s.to_string_lossy().to_string())
                    .unwrap_or_default();
                callback.on_progress(((idx * 100) / total) as u8, name.clone());
                let res = if src
                    .extension()
                    .and_then(|s| s.to_str())
                    .is_some_and(|e| e.eq_ignore_ascii_case("svg"))
                {
                    svg::render_svg(src, fmt, None).and_then(|gen| move_into_output_dir(gen, &out_dir))
                } else {
                    img_conv::convert_image(src, fmt, &opts)
                        .and_then(|gen| move_into_output_dir(gen, &out_dir))
                };
                match res {
                    Ok(dst) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "to_svg" => {
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let dst = ensure_unique_out_path(&out_dir, &suffixed_name(src, "", "svg", None));
                match img_conv::image_to_svg(src, &dst) {
                    Ok(()) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "svg_to_png" | "svg_to_jpg" | "svg_to_webp" => {
            let fmt = match action_id.as_str() {
                "svg_to_png" => ImageFormat::Png,
                "svg_to_jpg" => ImageFormat::Jpeg,
                "svg_to_webp" => ImageFormat::WebP,
                _ => unreachable!(),
            };
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                match svg::render_svg(src, fmt, None)
                    .and_then(|gen| move_into_output_dir(gen, &out_dir))
                {
                    Ok(dst) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "create_icon_pack" => {
            is_multi_dir = true;
            let stem = inputs[0]
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("icon");
            folder_name = format!("{stem}_icon_pack");
            let pack_dir = out_dir.join(&folder_name);
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                match img_conv::create_icon_pack(src, &pack_dir) {
                    Ok(files) => {
                        for f in files {
                            outputs.push(f.to_string_lossy().to_string());
                        }
                    }
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "to_pdf" => {
            let out_pdf = ensure_unique_out_path(
                &out_dir,
                &suffixed_name(&inputs[0], "", "pdf", None),
            );
            pdf::images_to_pdf(&inputs, &out_pdf)?;
            outputs.push(out_pdf.to_string_lossy().to_string());
            callback.on_progress(100, out_pdf.file_name().unwrap_or_default().to_string_lossy().into());
        }
        "merge_pdf" => {
            let out_pdf = ensure_unique_out_path(
                &out_dir,
                &suffixed_name(&inputs[0], "_merged", "pdf", None),
            );
            pdf::merge_pdfs(&inputs, &out_pdf)?;
            outputs.push(out_pdf.to_string_lossy().to_string());
            callback.on_progress(100, out_pdf.file_name().unwrap_or_default().to_string_lossy().into());
        }
        "split_pdf" => {
            is_multi_dir = true;
            let stem = inputs[0]
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("pdf");
            folder_name = format!("{stem}_pages");
            let split_dir = out_dir.join(&folder_name);
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                match pdf::split_pdf(src, &split_dir) {
                    Ok(pages) => {
                        for p in pages {
                            outputs.push(p.to_string_lossy().to_string());
                        }
                    }
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "compress_pdf" => {
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let dst = ensure_unique_out_path(
                    &out_dir,
                    &suffixed_name(src, "_compressed", "pdf", None),
                );
                match pdf::compress_pdf(src, &dst) {
                    Ok(()) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "lock_pdf" => {
            let pass = options.password.unwrap_or_default();
            if pass.trim().is_empty() {
                return Err(MobileCoreError::Conversion {
                    msg: "Password cannot be empty".into(),
                });
            }
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let dst = ensure_unique_out_path(
                    &out_dir,
                    &suffixed_name(src, "_locked", "pdf", Some("_unlocked")),
                );
                match pdf::lock_pdf_with_owner(src, &pass, &pass, &dst) {
                    Ok(()) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "unlock_pdf" => {
            let pass_opt = options.password.filter(|s| !s.is_empty());
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let dst = ensure_unique_out_path(
                    &out_dir,
                    &suffixed_name(src, "_unlocked", "pdf", Some("_locked")),
                );
                match pdf::unlock_pdf(src, pass_opt.as_deref(), &dst) {
                    Ok(true) => outputs.push(dst.to_string_lossy().to_string()),
                    Ok(false) => {
                        let _ = std::fs::remove_file(&dst);
                        errors.push(format!("{name}: Password required or incorrect"));
                    }
                    Err(e) => {
                        let _ = std::fs::remove_file(&dst);
                        errors.push(format!("{name}: {e}"));
                    }
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "pdf_to_docx" => {
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let dst = ensure_unique_out_path(&out_dir, &suffixed_name(src, "", "docx", None));
                match doc::pdf_to_docx(src, &dst) {
                    Ok(()) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "pdf_to_excel" => {
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let dst = ensure_unique_out_path(&out_dir, &suffixed_name(src, "", "xlsx", None));
                match excel::pdf_to_excel(src, &dst) {
                    Ok(()) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "doc_to_pdf" | "pptx_to_pdf" | "excel_to_pdf" | "md_to_pdf" | "txt_to_pdf"
        | "html_to_pdf" => {
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let dst = ensure_unique_out_path(&out_dir, &suffixed_name(src, "", "pdf", None));
                let res = match action_id.as_str() {
                    "doc_to_pdf" => doc::doc_to_pdf(src, &dst),
                    "pptx_to_pdf" => pptx::pptx_to_pdf(src, &dst),
                    "excel_to_pdf" => excel::excel_to_pdf(src, &dst),
                    "md_to_pdf" => text::md_to_pdf(src, &dst),
                    "txt_to_pdf" => text::txt_to_pdf(src, &dst),
                    "html_to_pdf" => text::html_to_pdf(src, &dst),
                    _ => unreachable!(),
                };
                match res {
                    Ok(()) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "to_html" | "md_to_txt" | "txt_to_md" | "xlsx_to_csv" | "xlsx_to_json"
        | "csv_to_xlsx" | "csv_to_json" | "json_to_xlsx" | "json_to_csv" => {
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let target_ext = match action_id.as_str() {
                    "to_html" => "html",
                    "md_to_txt" => "txt",
                    "txt_to_md" => "md",
                    "xlsx_to_csv" | "json_to_csv" => "csv",
                    "xlsx_to_json" | "csv_to_json" => "json",
                    "csv_to_xlsx" | "json_to_xlsx" => "xlsx",
                    _ => unreachable!(),
                };
                let dst = ensure_unique_out_path(
                    &out_dir,
                    &suffixed_name(src, "", target_ext, None),
                );
                let src_ext = src
                    .extension()
                    .and_then(|s| s.to_str())
                    .map(|s| s.to_ascii_lowercase())
                    .unwrap_or_default();
                let res = match action_id.as_str() {
                    "to_html" => {
                        if src_ext == "md" || src_ext == "markdown" {
                            text::md_to_html(src, &dst)
                        } else {
                            text::txt_to_html(src, &dst)
                        }
                    }
                    "md_to_txt" => text::markdown_to_text(src, &dst),
                    "txt_to_md" => text::text_to_markdown(src, &dst),
                    "xlsx_to_csv" => data::xlsx_to_csv(src, &dst),
                    "xlsx_to_json" => data::xlsx_to_json(src, &dst),
                    "csv_to_xlsx" => data::csv_to_xlsx(src, &dst),
                    "csv_to_json" => data::csv_to_json(src, &dst),
                    "json_to_xlsx" => data::json_to_xlsx(src, &dst),
                    "json_to_csv" => data::json_to_csv(src, &dst),
                    _ => unreachable!(),
                };
                match res {
                    Ok(()) => outputs.push(dst.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "strip_metadata" => {
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let ext = src.extension().and_then(|s| s.to_str()).unwrap_or("");
                let dst = ensure_unique_out_path(&out_dir, &suffixed_name(src, "_clean", ext, None));
                match metadata_strip::strip_metadata(src, Some(&dst)) {
                    Ok(p) => outputs.push(p.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "reduce_size" => {
            let target_bytes = options.target_bytes.unwrap_or(500 * 1024);
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                let ext = src.extension().and_then(|s| s.to_str()).unwrap_or("");
                let dst = ensure_unique_out_path(
                    &out_dir,
                    &suffixed_name(src, "_reduced", ext, None),
                );
                match size_reducer::reduce_size(src, Some(&dst), target_bytes) {
                    Ok(p) => outputs.push(p.to_string_lossy().to_string()),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "create_zip" => {
            let out_zip = ensure_unique_out_path(
                &out_dir,
                &suffixed_name(&inputs[0], "_zipped", "zip", None),
            );
            let cancel_flag = Arc::new(AtomicBool::new(false));
            let cb_ref = callback.as_ref();
            let cancel_poll = cancel_flag.clone();
            let first_name = inputs[0].file_name().unwrap_or_default().to_string_lossy().to_string();
            archive::create_zip_with_progress_and_cancel(
                &inputs,
                &out_zip,
                Some(cancel_flag),
                |p| {
                    if cb_ref.is_cancelled() {
                        cancel_poll.store(true, Ordering::Relaxed);
                    }
                    cb_ref.on_progress((p * 100.0).round().clamp(0.0, 100.0) as u8, first_name.clone());
                },
            )?;
            outputs.push(out_zip.to_string_lossy().to_string());
        }
        "extract_archive" => {
            is_multi_dir = true;
            let stem = inputs[0]
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("extracted");
            folder_name = output::resolve_output_path(&out_dir.join(stem), "")
                .file_name()
                .map(|s| s.to_string_lossy().to_string())
                .unwrap_or_else(|| stem.to_string());
            let extract_dir = out_dir.join(&folder_name);
            for (idx, src) in inputs.iter().enumerate() {
                if callback.is_cancelled() {
                    return Err(MobileCoreError::Cancelled);
                }
                let name = src.file_name().unwrap_or_default().to_string_lossy().to_string();
                match archive::extract_archive(src, &extract_dir) {
                    Ok(()) => collect_files_recursive(&extract_dir, &mut outputs),
                    Err(e) => errors.push(format!("{name}: {e}")),
                }
                callback.on_progress((((idx + 1) * 100) / total) as u8, name);
            }
        }
        "bulk_rename" => {
            let base_name = options
                .rename_base
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("File");
            let renamed = renamer::bulk_rename(&inputs, base_name)?;
            if renamed.len() > 1 {
                is_multi_dir = true;
                folder_name = format!("{base_name}_renamed");
            }
            for f in renamed {
                let moved = move_into_output_dir(f, &out_dir)?;
                outputs.push(moved.to_string_lossy().to_string());
            }
            callback.on_progress(100, base_name.to_string());
        }
        other => {
            return Err(MobileCoreError::Conversion {
                msg: format!("Unsupported operation on mobile: {other}"),
            });
        }
    }

    if outputs.is_empty() && !errors.is_empty() {
        return Err(MobileCoreError::Conversion {
            msg: errors.join(" | "),
        });
    }

    Ok(MobileConversionOutput {
        output_paths: outputs,
        is_multi_dir,
        folder_name,
        errors,
    })
}

fn collect_files_recursive(dir: &Path, out: &mut Vec<String>) {
    if let Ok(entries) = std::fs::read_dir(dir) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_dir() {
                collect_files_recursive(&p, out);
            } else if p.is_file() {
                out.push(p.to_string_lossy().to_string());
            }
        }
    }
}

/// Encodes sampled RGBA frames into an animated GIF file cleanly in pure Rust.
#[uniffi::export]
pub fn encode_rgba_frames_to_gif(
    frames_rgba: Vec<Vec<u8>>,
    width: u32,
    height: u32,
    frame_delay_cs: u16,
    output_path: String,
    callback: Box<dyn ConversionProgressCallback>,
) -> Result<(), MobileCoreError> {
    if frames_rgba.is_empty() || width == 0 || height == 0 {
        return Err(MobileCoreError::Conversion {
            msg: "No video frames extracted for GIF".into(),
        });
    }
    let w_u16 = u16::try_from(width).map_err(|_| MobileCoreError::Conversion {
        msg: "GIF width exceeds 65535".into(),
    })?;
    let h_u16 = u16::try_from(height).map_err(|_| MobileCoreError::Conversion {
        msg: "GIF height exceeds 65535".into(),
    })?;

    let out_file = std::fs::File::create(&output_path)
        .map_err(|e| MobileCoreError::Io { msg: e.to_string() })?;
    let mut encoder = gif::Encoder::new(out_file, w_u16, h_u16, &[])
        .map_err(|e| MobileCoreError::Conversion { msg: e.to_string() })?;
    encoder
        .set_repeat(gif::Repeat::Infinite)
        .map_err(|e| MobileCoreError::Conversion { msg: e.to_string() })?;

    let total = frames_rgba.len();
    for (idx, mut rgba) in frames_rgba.into_iter().enumerate() {
        if callback.is_cancelled() {
            let _ = std::fs::remove_file(&output_path);
            return Err(MobileCoreError::Cancelled);
        }
        let expected_len = (width as usize) * (height as usize) * 4;
        if rgba.len() != expected_len {
            continue;
        }
        let mut frame = gif::Frame::from_rgba_speed(w_u16, h_u16, &mut rgba, 10);
        frame.delay = frame_delay_cs.max(2);
        encoder
            .write_frame(&frame)
            .map_err(|e| MobileCoreError::Conversion { msg: e.to_string() })?;
        callback.on_progress((((idx + 1) * 100) / total) as u8, format!("Frame {}/{}", idx + 1, total));
    }
    Ok(())
}

/// Converts a `.docx` file to self-contained, XSS-safe styled HTML on disk so Android
/// can render crisp offline vector PDFs via hardened offscreen WebView without JNI string limits.
#[uniffi::export]
pub fn docx_to_html_file(src_path: String, out_html_path: String) -> Result<(), MobileCoreError> {
    let src = PathBuf::from(src_path.trim());
    let dst = PathBuf::from(out_html_path.trim());
    fileuc_convert::docx_html::docx_to_html_file(&src, &dst)
        .map_err(|e| MobileCoreError::Conversion { msg: e.to_string() })
}

#[cfg(test)]
mod convert_tests {
    use super::*;

    struct NullCb;
    impl ConversionProgressCallback for NullCb {
        fn on_progress(&self, _: u8, _: String) {}
        fn is_cancelled(&self) -> bool {
            false
        }
    }

    #[test]
    fn test_detect_mobile_actions_routing() {
        let png_actions = detect_mobile_actions(vec!["photo.png".into()], vec![false]);
        assert!(png_actions.contains(&"to_jpg".to_string()));
        assert!(!png_actions.contains(&"to_png".to_string()));

        let pdf_actions = detect_mobile_actions(vec!["doc.pdf".into()], vec![false]);
        assert!(pdf_actions.contains(&"split_pdf".to_string()));
        assert!(pdf_actions.contains(&"lock_pdf".to_string()));
        assert!(!pdf_actions.contains(&"merge_pdf".to_string()));

        let multi_pdf =
            detect_mobile_actions(vec!["a.pdf".into(), "b.pdf".into()], vec![false, false]);
        assert!(multi_pdf.contains(&"merge_pdf".to_string()));
    }

    #[test]
    fn test_encode_rgba_frames_to_gif() {
        let dir = tempfile::tempdir().unwrap();
        let out_gif = dir.path().join("anim.gif");
        let frame1 = vec![255u8; 4 * 4 * 4];
        let frame2 = vec![100u8; 4 * 4 * 4];
        encode_rgba_frames_to_gif(
            vec![frame1, frame2],
            4,
            4,
            10,
            out_gif.to_string_lossy().to_string(),
            Box::new(NullCb),
        )
        .unwrap();
        assert!(out_gif.exists());
        assert!(std::fs::metadata(&out_gif).unwrap().len() > 20);
    }
}
