//! High-DPI Rounded Rectangle QR Code Sharing Card.
//! Renders an elegant, zero-friction transition card when files are dropped on "Share (Mobile)".
//! Supports switchable [LOCAL | INTERNET] tabs with automatic secure internet tunneling.

use crate::card_common::{
    draw_card_body, draw_card_shadow, draw_close_button, draw_qr_matrix, draw_segmented_tabs,
    push_rounded_rect, QrPixmapCache,
};
use crate::font::FontContext;
use crate::qr_encode::QrCode;
use crate::spring::Spring;
use crate::theme::Theme;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::Instant;
use tiny_skia::{
    Color, FillRule, LineCap, LineJoin, Paint, PathBuilder, Pixmap, Stroke, Transform,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QrCardMode {
    SendFiles,
    SendText,
    ReceiveFromPhone,
}

#[derive(Debug, Clone, PartialEq)]
pub enum QrShareStatus {
    WaitingForScan,
    Scanned,
    Sending,
    Success,
    Failed(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QrShareTab {
    Local,
    Internet,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QrPairedDeviceBtn {
    pub device_id: String,
    pub device_name: String,
    pub is_online: bool,
}

pub struct QrCardState {
    pub mode: QrCardMode,
    pub local_url: String,
    pub internet_url: Option<String>,
    pub tab: QrShareTab,
    pub hovered_tab: Option<QrShareTab>,
    pub is_connecting_tunnel: bool,
    pub tunnel_error: Option<String>,
    pub is_cloudflared_installed: bool,
    pub is_downloading: bool,
    pub download_pct: Option<u8>,
    pub smooth_download_pct: f32,
    pub anim_phase: f32,
    pub is_download_btn_hovered: bool,
    pub is_retry_hovered: bool,
    pub file_name: String,
    pub file_size_formatted: String,
    pub status: QrShareStatus,
    pub receive_progress_pct: Option<u8>,
    pub received_files_count: usize,
    pub received_target_path: Option<PathBuf>,
    pub received_is_text: bool,
    pub qr_matrix: Vec<Vec<bool>>,
    pub pop_in: Spring,
    pub badge_spring: Spring,
    pub success_time: Option<Instant>,
    pub session_start: Instant,
    pub scanned_time: Option<Instant>,
    pub is_close_hovered: bool,
    pub is_copy_hovered: bool,
    pub copy_feedback_timer: Option<Instant>,
    pub paired_buttons: Vec<QrPairedDeviceBtn>,
    pub hovered_device_idx: Option<usize>,
    pub dpi_scale: f32,
    qr_cache: Mutex<Option<QrPixmapCache>>,
}

impl QrCardState {
    pub fn new(
        local_url: &str,
        file_name: &str,
        file_size_bytes: u64,
        dpi_scale: f32,
    ) -> Result<Self, String> {
        Self::new_with_mode(
            local_url,
            file_name,
            &format_file_size(file_size_bytes),
            QrCardMode::SendFiles,
            dpi_scale,
        )
    }

    pub fn new_with_mode(
        local_url: &str,
        title: &str,
        subtitle_prefix: &str,
        mode: QrCardMode,
        dpi_scale: f32,
    ) -> Result<Self, String> {
        let qr = QrCode::encode_text(local_url)?;
        let mut pop_in = Spring::new(0.0, 750.0, 36.0);
        pop_in.set_target(1.0);

        Ok(Self {
            mode,
            local_url: local_url.to_string(),
            internet_url: None,
            tab: QrShareTab::Local,
            hovered_tab: None,
            is_connecting_tunnel: false,
            tunnel_error: None,
            is_cloudflared_installed: true,
            is_downloading: false,
            download_pct: None,
            smooth_download_pct: 0.0,
            anim_phase: 0.0,
            is_download_btn_hovered: false,
            is_retry_hovered: false,
            file_name: title.to_string(),
            file_size_formatted: subtitle_prefix.to_string(),
            status: QrShareStatus::WaitingForScan,
            receive_progress_pct: None,
            received_files_count: 0,
            received_target_path: None,
            received_is_text: false,
            qr_matrix: qr.modules,
            pop_in,
            badge_spring: Spring::new(0.0, 280.0, 24.0),
            success_time: None,
            session_start: Instant::now(),
            scanned_time: None,
            is_close_hovered: false,
            is_copy_hovered: false,
            copy_feedback_timer: None,
            paired_buttons: Vec::new(),
            hovered_device_idx: None,
            dpi_scale: if dpi_scale <= 0.0 { 1.0 } else { dpi_scale },
            qr_cache: Mutex::new(None),
        })
    }

    pub fn set_paired_buttons(&mut self, buttons: Vec<QrPairedDeviceBtn>) {
        if self.mode == QrCardMode::ReceiveFromPhone {
            self.paired_buttons.clear();
            self.hovered_device_idx = None;
            return;
        }
        self.paired_buttons = buttons;
        if let Some(idx) = self.hovered_device_idx {
            if idx >= self.paired_buttons.len() || !self.paired_buttons[idx].is_online {
                self.hovered_device_idx = None;
            }
        }
    }

    fn visible_device_button_count(&self) -> usize {
        if self.mode == QrCardMode::ReceiveFromPhone || self.is_open_folder_active() {
            0
        } else {
            self.paired_buttons.len().min(2)
        }
    }

    pub fn card_height_dip(&self) -> f32 {
        let count = self.visible_device_button_count();
        if count == 0 {
            400.0
        } else {
            396.0 + (count as f32) * 38.0
        }
    }

    pub fn switch_tab(&mut self, tab: QrShareTab) {
        if self.tab == tab {
            return;
        }
        self.tab = tab;
        self.is_retry_hovered = false;
        match tab {
            QrShareTab::Local => {
                if let Ok(qr) = QrCode::encode_text(&self.local_url) {
                    self.qr_matrix = qr.modules;
                }
            }
            QrShareTab::Internet => {
                if !self.is_cloudflared_installed {
                    self.is_connecting_tunnel = false;
                    self.tunnel_error = None;
                } else if let Some(ref url) = self.internet_url {
                    if let Ok(qr) = QrCode::encode_text(url) {
                        self.qr_matrix = qr.modules;
                    }
                } else {
                    self.is_connecting_tunnel = true;
                    self.tunnel_error = None;
                }
            }
        }
    }

    pub fn set_internet_url(&mut self, url: &str) {
        self.internet_url = Some(url.to_string());
        self.is_connecting_tunnel = false;
        self.tunnel_error = None;
        if self.tab == QrShareTab::Internet {
            if let Ok(qr) = QrCode::encode_text(url) {
                self.qr_matrix = qr.modules;
            }
        }
    }

    pub fn set_tunnel_error(&mut self, err: &str) {
        self.tunnel_error = Some(err.to_string());
        self.is_connecting_tunnel = false;
    }

    pub fn set_scanned(&mut self) {
        if self.status == QrShareStatus::WaitingForScan {
            self.status = QrShareStatus::Scanned;
            self.scanned_time = Some(Instant::now());
        }
    }

    pub fn set_sending(&mut self) {
        if self.mode == QrCardMode::ReceiveFromPhone {
            if self.status != QrShareStatus::Sending {
                self.status = QrShareStatus::Sending;
                self.success_time = None;
                self.received_is_text = false;
            }
        } else if self.status != QrShareStatus::Sending && self.status != QrShareStatus::Success {
            self.status = QrShareStatus::Sending;
        }
    }

    pub fn set_receiving_progress(&mut self, pct: u8) {
        self.receive_progress_pct = Some(pct.min(100));
        self.set_sending();
    }

    pub fn set_success(&mut self) {
        if self.status != QrShareStatus::Success {
            self.status = QrShareStatus::Success;
            self.success_time = Some(Instant::now());
            self.badge_spring = Spring::new(0.0, 280.0, 24.0);
            self.badge_spring.set_target(1.0);
        }
    }

    pub fn set_receive_files_success(&mut self, count: usize, open_target: std::path::PathBuf) {
        self.received_files_count = count;
        self.received_target_path = Some(open_target);
        self.received_is_text = false;
        self.receive_progress_pct = Some(100);
        self.status = QrShareStatus::Success;
        self.success_time = Some(Instant::now());
        self.badge_spring = Spring::new(0.0, 280.0, 24.0);
        self.badge_spring.set_target(1.0);
    }

    pub fn set_receive_text_success(&mut self) {
        self.received_is_text = true;
        self.receive_progress_pct = None;
        self.status = QrShareStatus::Success;
        self.success_time = Some(Instant::now());
        self.badge_spring = Spring::new(0.0, 280.0, 24.0);
        self.badge_spring.set_target(1.0);
    }

    pub fn is_open_folder_active(&self) -> bool {
        self.mode == QrCardMode::ReceiveFromPhone
            && self.status == QrShareStatus::Success
            && !self.received_is_text
            && self.received_target_path.is_some()
    }

    pub fn set_failed(&mut self, reason: &str) {
        self.status = QrShareStatus::Failed(reason.to_string());
    }

    pub fn is_finished(&self) -> bool {
        if let Some(t) = self.success_time {
            match self.mode {
                // Keep Receive popup open after text copy so user can continue sending files or more text
                QrCardMode::ReceiveFromPhone if self.received_is_text => false,
                QrCardMode::ReceiveFromPhone => t.elapsed().as_secs_f32() > 10.0,
                QrCardMode::SendFiles | QrCardMode::SendText => t.elapsed().as_secs_f32() > 1.5,
            }
        } else {
            false
        }
    }

    pub fn tick(&mut self, dt: f32) -> bool {
        let mut animating = false;
        if self.pop_in.tick(dt) {
            animating = true;
        }
        if self.status == QrShareStatus::Success && self.badge_spring.tick(dt) {
            animating = true;
        }
        if self.is_downloading || (self.tab == QrShareTab::Internet && self.is_connecting_tunnel) {
            self.anim_phase = (self.anim_phase + dt * 3.2) % (std::f32::consts::TAU * 100.0);
            if self.is_downloading {
                let target = self.download_pct.unwrap_or(0) as f32;
                let step = (dt * 12.0).min(1.0);
                self.smooth_download_pct += (target - self.smooth_download_pct) * step;
            }
            animating = true;
        }
        if let Some(t) = self.copy_feedback_timer {
            if t.elapsed().as_secs_f32() >= 2.0 {
                self.copy_feedback_timer = None;
                animating = true;
            }
        }
        animating
    }

    pub fn card_bounds(&self, cx: f32, cy: f32) -> (f32, f32, f32, f32) {
        let card_w = 290.0 * self.dpi_scale;
        let card_h = self.card_height_dip() * self.dpi_scale;
        let left = cx - card_w / 2.0;
        let top = cy - card_h / 2.0;
        (left, top, card_w, card_h)
    }

    pub fn scaled_card_bounds(&self, cx: f32, cy: f32) -> (f32, f32, f32, f32) {
        let scale = if self.pop_in.value() > 0.0 { self.pop_in.value() } else { 1.0 };
        let card_w = 290.0 * self.dpi_scale * scale;
        let card_h = self.card_height_dip() * self.dpi_scale * scale;
        let left = cx - card_w / 2.0;
        let top = cy - card_h / 2.0;
        (left, top, card_w, card_h)
    }

    /// Computes `(left, top, width, height)` for paired device push button `idx` cleanly below `Copy Link`.
    pub fn device_btn_rect(&self, idx: usize, cx: f32, cy: f32, scale: f32) -> (f32, f32, f32, f32) {
        let dpi = self.dpi_scale;
        let (_, top, _, _) = self.scaled_card_bounds(cx, cy);
        let first_btn_top = top + 372.0 * dpi * scale;
        let btn_w = 210.0 * dpi * scale;
        let btn_h = 30.0 * dpi * scale;
        let step_y = 38.0 * dpi * scale;
        let btn_left = cx - btn_w / 2.0;
        let btn_top = first_btn_top + (idx as f32) * step_y;
        (btn_left, btn_top, btn_w, btn_h)
    }

    pub fn hit_test_device_btn(&self, rel_x: f32, rel_y: f32, cx: f32, cy: f32) -> Option<usize> {
        let count = self.visible_device_button_count();
        if count == 0 {
            return None;
        }
        let scale = if self.pop_in.value() > 0.0 { self.pop_in.value() } else { 1.0 };
        let px = cx + rel_x;
        let py = cy + rel_y;
        for idx in 0..count {
            let (l, t, w, h) = self.device_btn_rect(idx, cx, cy, scale);
            if px >= l && px <= l + w && py >= t && py <= t + h {
                return Some(idx);
            }
        }
        None
    }

    pub fn hit_test_close(&self, rel_x: f32, rel_y: f32, cx: f32, cy: f32) -> bool {
        let scale = if self.pop_in.value() > 0.0 { self.pop_in.value() } else { 1.0 };
        let (left, top, w, _) = self.scaled_card_bounds(cx, cy);
        let btn_cx = left + w - 24.0 * self.dpi_scale * scale;
        let btn_cy = top + 24.0 * self.dpi_scale * scale;
        let hit_radius = 18.0 * self.dpi_scale * scale;
        let dx = (cx + rel_x) - btn_cx;
        let dy = (cy + rel_y) - btn_cy;
        (dx * dx + dy * dy) <= (hit_radius * hit_radius)
    }

    pub fn hit_test_copy_btn(&self, rel_x: f32, rel_y: f32, cx: f32, cy: f32) -> bool {
        let show_action_btn = self.tab == QrShareTab::Local
            || (self.tab == QrShareTab::Internet
                && self.is_cloudflared_installed
                && (self.is_open_folder_active()
                    || (!self.is_connecting_tunnel && self.internet_url.is_some())));
        if !show_action_btn {
            return false;
        }
        let scale = if self.pop_in.value() > 0.0 { self.pop_in.value() } else { 1.0 };
        let dpi = self.dpi_scale;
        let (_, top, _, _) = self.scaled_card_bounds(cx, cy);
        let tabs_y = top + 64.0 * dpi * scale;
        let tab_h = 32.0 * dpi * scale;
        let pad_size = 176.0 * dpi * scale;
        let pad_top = tabs_y + tab_h + 10.0 * dpi * scale;
        let status_y = pad_top + pad_size + 18.0 * dpi * scale;
        let instruction_y = status_y + 18.0 * dpi * scale;

        let btn_w = 210.0 * dpi * scale;
        let btn_h = 32.0 * dpi * scale;
        let btn_left = cx - btn_w / 2.0;
        let btn_top = instruction_y + 14.0 * dpi * scale;

        let px = cx + rel_x;
        let py = cy + rel_y;
        px >= btn_left && px <= btn_left + btn_w && py >= btn_top && py <= btn_top + btn_h
    }

    pub fn current_share_url(&self) -> Option<&str> {
        match self.tab {
            QrShareTab::Local => Some(&self.local_url),
            QrShareTab::Internet => self.internet_url.as_deref(),
        }
    }

    pub fn hit_test_tab(&self, rel_x: f32, rel_y: f32, cx: f32, cy: f32) -> Option<QrShareTab> {
        let scale = if self.pop_in.value() > 0.0 { self.pop_in.value() } else { 1.0 };
        let (_, top, _, _) = self.scaled_card_bounds(cx, cy);
        let px = cx + rel_x;
        let py = cy + rel_y;

        let tab_w = 210.0 * self.dpi_scale * scale;
        let tab_h = 32.0 * self.dpi_scale * scale;
        let tab_left = cx - tab_w / 2.0;
        let tabs_y = top + 64.0 * self.dpi_scale * scale;

        if px >= tab_left && px <= tab_left + tab_w && py >= tabs_y && py <= tabs_y + tab_h {
            let seg_w = tab_w / 2.0;
            if px < tab_left + seg_w {
                Some(QrShareTab::Local)
            } else {
                Some(QrShareTab::Internet)
            }
        } else {
            None
        }
    }

    pub fn hit_test_download_btn(&self, rel_x: f32, rel_y: f32, cx: f32, cy: f32) -> bool {
        if self.tab != QrShareTab::Internet || self.is_cloudflared_installed || self.is_downloading {
            return false;
        }
        let scale = if self.pop_in.value() > 0.0 { self.pop_in.value() } else { 1.0 };
        let dpi = self.dpi_scale;
        let (_, top, _, _) = self.scaled_card_bounds(cx, cy);
        let tab_h = 32.0 * dpi * scale;
        let tabs_y = top + 64.0 * dpi * scale;
        let tabs_bottom = tabs_y + tab_h;

        let btn_w = 256.0 * dpi * scale;
        let btn_h = 40.0 * dpi * scale;
        let btn_left = cx - btn_w / 2.0;
        let btn_top = tabs_bottom + 98.0 * dpi * scale;

        let px = cx + rel_x;
        let py = cy + rel_y;
        px >= btn_left && px <= btn_left + btn_w && py >= btn_top && py <= btn_top + btn_h
    }

    pub fn hit_test_retry_btn(&self, rel_x: f32, rel_y: f32, cx: f32, cy: f32) -> bool {
        if self.tab != QrShareTab::Internet
            || !self.is_cloudflared_installed
            || self.is_connecting_tunnel
            || self.tunnel_error.is_none()
        {
            return false;
        }
        let scale = if self.pop_in.value() > 0.0 { self.pop_in.value() } else { 1.0 };
        let dpi = self.dpi_scale;
        let base_h = self.card_height_dip() * dpi;
        let tabs_y = cy - (base_h / 2.0 - 64.0 * dpi) * scale;
        let tab_h = 32.0 * dpi * scale;
        let pad_size = 176.0 * dpi * scale;
        let pad_top = tabs_y + tab_h + 10.0 * dpi * scale;

        let btn_w = 112.0 * dpi * scale;
        let btn_h = 30.0 * dpi * scale;
        let btn_left = cx - btn_w / 2.0;
        let btn_top = pad_top + pad_size / 2.0 + 10.0 * dpi * scale;

        let px = cx + rel_x;
        let py = cy + rel_y;
        px >= btn_left && px <= btn_left + btn_w && py >= btn_top && py <= btn_top + btn_h
    }

    pub fn hit_test_card(&self, rel_x: f32, rel_y: f32, cx: f32, cy: f32) -> bool {
        let (left, top, w, h) = self.scaled_card_bounds(cx, cy);
        let px = cx + rel_x;
        let py = cy + rel_y;
        px >= left && px <= (left + w) && py >= top && py <= (top + h)
    }
}

pub fn format_file_size(bytes: u64) -> String {
    if bytes < 1024 {
        format!("{} B", bytes)
    } else if bytes < 1024 * 1024 {
        format!("{:.1} KB", bytes as f32 / 1024.0)
    } else if bytes < 1024 * 1024 * 1024 {
        format!("{:.1} MB", bytes as f32 / (1024.0 * 1024.0))
    } else {
        format!("{:.2} GB", bytes as f32 / (1024.0 * 1024.0 * 1024.0))
    }
}

pub fn truncate_filename(name: &str, max_chars: usize) -> String {
    if name.chars().count() <= max_chars {
        name.to_string()
    } else {
        let truncated: String = name.chars().take(max_chars.saturating_sub(3)).collect();
        format!("{}...", truncated)
    }
}

pub fn render_qr_card(
    state: &QrCardState,
    theme: &Theme,
    fonts: &FontContext,
    pixmap: &mut Pixmap,
) {
    pixmap.fill(Color::TRANSPARENT);

    let scale = state.pop_in.value();
    if scale <= 0.01 {
        return;
    }

    let cx = pixmap.width() as f32 / 2.0;
    let cy = pixmap.height() as f32 / 2.0;
    let dpi = state.dpi_scale;

    let base_w = 290.0 * dpi;
    let base_h = state.card_height_dip() * dpi;
    let half_w = (base_w / 2.0) * scale;
    let half_h = (base_h / 2.0) * scale;
    let left = cx - half_w;
    let top = cy - half_h;
    let w = base_w * scale;
    let h = base_h * scale;
    let corner_r = 18.0 * dpi * scale;

    // 1. Soft Ambient Shadow (using unified card_common)
    draw_card_shadow(pixmap, left, top, w, h, corner_r, scale, dpi);

    // 2. Rounded Rectangle Solid Card Body
    draw_card_body(pixmap, left, top, w, h, corner_r, scale, dpi, theme);

    // 3. Close Button ("✕")
    let close_x = cx + (base_w / 2.0 - 24.0 * dpi) * scale;
    let close_y = cy - (base_h / 2.0 - 24.0 * dpi) * scale;
    draw_close_button(pixmap, close_x, close_y, state.is_close_hovered, scale, dpi, theme);

    // 4. Header: File Name & Size
    let short_name = truncate_filename(&state.file_name, 22);
    let title_y = cy - (base_h / 2.0 - 24.0 * dpi) * scale;
    fonts.draw_text_centered(
        pixmap,
        &short_name,
        cx,
        title_y,
        18.5 * dpi * scale,
        theme.text_primary,
        true,
    );

    let sub_y = cy - (base_h / 2.0 - 45.0 * dpi) * scale;
    let sub_text = match state.mode {
        QrCardMode::SendFiles => format!("{} • Ready to Download", state.file_size_formatted),
        QrCardMode::SendText => format!("{} • Ready to Copy", state.file_size_formatted),
        QrCardMode::ReceiveFromPhone => {
            format!("Saving to {}", truncate_filename(&state.file_size_formatted, 24))
        }
    };
    fonts.draw_text_centered(
        pixmap,
        &sub_text,
        cx,
        sub_y,
        13.5 * dpi * scale,
        theme.text_secondary,
        false,
    );

    // 5. Segmented Tabs: [ LOCAL | INTERNET ] (Height 32px, 8.0px rounded container)
    let tab_w = 210.0 * dpi * scale;
    let tab_h = 32.0 * dpi * scale;
    let tab_left = cx - tab_w / 2.0;
    let tabs_y = cy - (base_h / 2.0 - 64.0 * dpi) * scale;

    let active_idx = match state.tab {
        QrShareTab::Local => 0,
        QrShareTab::Internet => 1,
    };
    let hovered_idx = state.hovered_tab.map(|t| match t {
        QrShareTab::Local => 0,
        QrShareTab::Internet => 1,
    });
    draw_segmented_tabs(
        pixmap,
        tab_left,
        tabs_y,
        tab_w,
        tab_h,
        &["LOCAL", "INTERNET"],
        active_idx,
        hovered_idx,
        scale,
        dpi,
        theme,
        fonts,
    );

    // 6. QR Code High-Contrast Inset White Pad (only when QR or tunnel messages are active)
    let show_qr_pad = state.tab == QrShareTab::Local
        || (state.tab == QrShareTab::Internet && state.is_cloudflared_installed);
    let pad_size = 176.0 * dpi * scale;
    let pad_left = cx - pad_size / 2.0;
    let pad_top = tabs_y + tab_h + 10.0 * dpi * scale;
    let pad_r = 8.0 * dpi * scale;

    if show_qr_pad {
        let mut pad_pb = PathBuilder::new();
        push_rounded_rect(&mut pad_pb, pad_left, pad_top, pad_size, pad_size, pad_r);
        if let Some(pad_path) = pad_pb.finish() {
            let mut pad_paint = Paint::default();
            pad_paint.set_color_rgba8(255, 255, 255, 255);
            pad_paint.anti_alias = true;
            pixmap.fill_path(&pad_path, &pad_paint, FillRule::Winding, Transform::identity(), None);

            let mut pad_border = Paint::default();
            pad_border.set_color_rgba8(220, 220, 225, 255);
            pad_border.anti_alias = true;
            let pad_stroke = Stroke {
                width: 1.0 * dpi * scale,
                ..Default::default()
            };
            pixmap.stroke_path(&pad_path, &pad_border, &pad_stroke, Transform::identity(), None);
        }
    }

    // 7. QR Modules or Cloudflare Tunnel Download / Setup UI
    if state.tab == QrShareTab::Internet && !state.is_cloudflared_installed {
        let tabs_bottom = tabs_y + tab_h;
        if state.is_downloading {
            fonts.draw_text_centered(
                pixmap,
                "Setting up Internet sharing...",
                cx,
                tabs_bottom + 48.0 * dpi * scale,
                18.0 * dpi * scale,
                theme.text_primary,
                true,
            );
            fonts.draw_text_centered(
                pixmap,
                "One-time setup for secure internet sharing",
                cx,
                tabs_bottom + 76.0 * dpi * scale,
                13.5 * dpi * scale,
                theme.text_secondary,
                false,
            );

            // Full-width progress bar
            let bar_w = 256.0 * dpi * scale;
            let bar_h = 8.0 * dpi * scale;
            let bar_left = cx - bar_w / 2.0;
            let bar_top = tabs_bottom + 104.0 * dpi * scale;
            let mut bar_bg_pb = PathBuilder::new();
            push_rounded_rect(&mut bar_bg_pb, bar_left, bar_top, bar_w, bar_h, 4.0 * dpi * scale);
            if let Some(p) = bar_bg_pb.finish() {
                let mut pt = Paint::default();
                pt.set_color(theme.border_subtle);
                pt.anti_alias = true;
                pixmap.fill_path(&p, &pt, FillRule::Winding, Transform::identity(), None);
            }
            let fill_pct = (state.smooth_download_pct / 100.0).clamp(0.03, 1.0);
            let fill_w = bar_w * fill_pct;
            let mut bar_fg_pb = PathBuilder::new();
            push_rounded_rect(&mut bar_fg_pb, bar_left, bar_top, fill_w, bar_h, 4.0 * dpi * scale);
            if let Some(p) = bar_fg_pb.finish() {
                let mut pt = Paint::default();
                pt.set_color(theme.slice_hover_fill);
                pt.anti_alias = true;
                pixmap.fill_path(&p, &pt, FillRule::Winding, Transform::identity(), None);
            }

            // Live animated shimmer highlight sweeping smoothly across the progress bar
            let cycle = (state.anim_phase * 0.45) % 1.0;
            let shimmer_w = (36.0 * dpi * scale).min(fill_w.max(12.0 * dpi * scale));
            let travel_span = (bar_w + shimmer_w).max(1.0);
            let raw_left = bar_left - shimmer_w + cycle * travel_span;
            let clip_left = raw_left.max(bar_left);
            let clip_right = (raw_left + shimmer_w).min(bar_left + fill_w.max(bar_w * 0.14));
            if clip_right > clip_left + 1.0 {
                let mut shim_pb = PathBuilder::new();
                push_rounded_rect(&mut shim_pb, clip_left, bar_top, clip_right - clip_left, bar_h, 4.0 * dpi * scale);
                if let Some(sp) = shim_pb.finish() {
                    let mut spt = Paint::default();
                    spt.set_color_rgba8(255, 255, 255, 115);
                    spt.anti_alias = true;
                    pixmap.fill_path(&sp, &spt, FillRule::Winding, Transform::identity(), None);
                }
            }

            let pct = state.download_pct.unwrap_or(0);
            let pct_text = if pct >= 93 {
                format!("{pct}% • Verifying signature...")
            } else {
                format!("{pct}% • Downloading...")
            };
            fonts.draw_text_centered(
                pixmap,
                &pct_text,
                cx,
                tabs_bottom + 132.0 * dpi * scale,
                13.0 * dpi * scale,
                theme.text_secondary,
                false,
            );
        } else {
            fonts.draw_text_centered(
                pixmap,
                "Internet Sharing",
                cx,
                tabs_bottom + 42.0 * dpi * scale,
                18.5 * dpi * scale,
                theme.text_primary,
                true,
            );
            fonts.draw_text_centered(
                pixmap,
                "Sets up secure encrypted Internet transfers",
                cx,
                tabs_bottom + 70.0 * dpi * scale,
                13.5 * dpi * scale,
                theme.text_secondary,
                false,
            );

            // Download & Enable button directly on popup body
            let btn_w = 256.0 * dpi * scale;
            let btn_h = 40.0 * dpi * scale;
            let btn_left = cx - btn_w / 2.0;
            let btn_top = tabs_bottom + 98.0 * dpi * scale;
            let mut btn_pb = PathBuilder::new();
            push_rounded_rect(&mut btn_pb, btn_left, btn_top, btn_w, btn_h, 8.0 * dpi * scale);
            if let Some(btn_path) = btn_pb.finish() {
                let mut btn_paint = Paint::default();
                if state.is_download_btn_hovered {
                    let r = (theme.slice_hover_fill.red() * 1.15).min(1.0);
                    let g = (theme.slice_hover_fill.green() * 1.15).min(1.0);
                    let b = (theme.slice_hover_fill.blue() * 1.15).min(1.0);
                    btn_paint.set_color_rgba8((r * 255.0) as u8, (g * 255.0) as u8, (b * 255.0) as u8, 255);
                } else {
                    btn_paint.set_color(theme.slice_hover_fill);
                }
                btn_paint.anti_alias = true;
                pixmap.fill_path(&btn_path, &btn_paint, FillRule::Winding, Transform::identity(), None);
            }
            fonts.draw_text_centered(
                pixmap,
                "Download & Enable",
                cx,
                btn_top + btn_h / 2.0,
                15.0 * dpi * scale,
                Color::WHITE,
                true,
            );

            fonts.draw_text_centered(
                pixmap,
                "~50 MB • One-time setup",
                cx,
                btn_top + btn_h + 20.0 * dpi * scale,
                12.5 * dpi * scale,
                theme.text_secondary,
                false,
            );
        }
    } else if state.tab == QrShareTab::Internet && state.is_connecting_tunnel {
        // Animated rotating spinner arc above connecting text
        let spin_cy = pad_top + pad_size / 2.0 - 30.0 * dpi * scale;
        let spin_r = 14.0 * dpi * scale;
        let mut ring_pb = PathBuilder::new();
        let steps = 28;
        for i in 0..=steps {
            let a = (i as f32 / steps as f32) * std::f32::consts::TAU;
            let px = cx + a.cos() * spin_r;
            let py = spin_cy + a.sin() * spin_r;
            if i == 0 {
                ring_pb.move_to(px, py);
            } else {
                ring_pb.line_to(px, py);
            }
        }
        if let Some(rp) = ring_pb.finish() {
            let mut rpt = Paint::default();
            rpt.set_color_rgba8(220, 224, 232, 255);
            rpt.anti_alias = true;
            let rs = Stroke { width: 3.0 * dpi * scale, ..Default::default() };
            pixmap.stroke_path(&rp, &rpt, &rs, Transform::identity(), None);
        }

        let arc_start = state.anim_phase * 2.2;
        let arc_span = std::f32::consts::PI * 1.15;
        let mut arc_pb = PathBuilder::new();
        let arc_steps = 18;
        for i in 0..=arc_steps {
            let a = arc_start + (i as f32 / arc_steps as f32) * arc_span;
            let px = cx + a.cos() * spin_r;
            let py = spin_cy + a.sin() * spin_r;
            if i == 0 {
                arc_pb.move_to(px, py);
            } else {
                arc_pb.line_to(px, py);
            }
        }
        if let Some(ap) = arc_pb.finish() {
            let mut apt = Paint::default();
            apt.set_color(theme.slice_hover_fill);
            apt.anti_alias = true;
            let arc_stroke = Stroke {
                width: 3.2 * dpi * scale,
                line_cap: tiny_skia::LineCap::Round,
                ..Default::default()
            };
            pixmap.stroke_path(&ap, &apt, &arc_stroke, Transform::identity(), None);
        }

        fonts.draw_text_centered(
            pixmap,
            "Creating secure link...",
            cx,
            pad_top + pad_size / 2.0 + 4.0 * dpi * scale,
            15.5 * dpi * scale,
            Color::from_rgba8(60, 60, 75, 255),
            true,
        );
        fonts.draw_text_centered(
            pixmap,
            "Preparing public share",
            cx,
            pad_top + pad_size / 2.0 + 24.0 * dpi * scale,
            13.0 * dpi * scale,
            Color::from_rgba8(120, 120, 135, 255),
            false,
        );
    } else if state.tab == QrShareTab::Internet && state.tunnel_error.is_some() {
        let mid_y = pad_top + pad_size / 2.0;
        fonts.draw_text_centered(
            pixmap,
            "Connection Failed",
            cx,
            mid_y - 34.0 * dpi * scale,
            15.5 * dpi * scale,
            Color::from_rgba8(220, 60, 60, 255),
            true,
        );
        let detail = state
            .tunnel_error
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .map(|s| truncate_filename(s, 26))
            .unwrap_or_else(|| "Network unreachable".to_string());
        fonts.draw_text_centered(
            pixmap,
            &detail,
            cx,
            mid_y - 12.0 * dpi * scale,
            12.0 * dpi * scale,
            Color::from_rgba8(110, 110, 125, 255),
            false,
        );

        let btn_w = 112.0 * dpi * scale;
        let btn_h = 30.0 * dpi * scale;
        let btn_left = cx - btn_w / 2.0;
        let btn_top = mid_y + 10.0 * dpi * scale;
        let mut rbtn_pb = PathBuilder::new();
        push_rounded_rect(&mut rbtn_pb, btn_left, btn_top, btn_w, btn_h, 7.0 * dpi * scale);
        if let Some(rbp) = rbtn_pb.finish() {
            let mut rp = Paint::default();
            if state.is_retry_hovered {
                let r = (theme.slice_hover_fill.red() * 1.15).min(1.0);
                let g = (theme.slice_hover_fill.green() * 1.15).min(1.0);
                let b = (theme.slice_hover_fill.blue() * 1.15).min(1.0);
                rp.set_color_rgba8((r * 255.0) as u8, (g * 255.0) as u8, (b * 255.0) as u8, 255);
            } else {
                rp.set_color(theme.slice_hover_fill);
            }
            rp.anti_alias = true;
            pixmap.fill_path(&rbp, &rp, FillRule::Winding, Transform::identity(), None);
        }
        fonts.draw_text_centered(
            pixmap,
            "Retry",
            cx,
            btn_top + btn_h / 2.0,
            13.5 * dpi * scale,
            Color::WHITE,
            true,
        );

        fonts.draw_text_centered(
            pixmap,
            "or switch to Local tab",
            cx,
            btn_top + btn_h + 18.0 * dpi * scale,
            12.0 * dpi * scale,
            Color::from_rgba8(130, 130, 145, 255),
            false,
        );
    } else {
        draw_qr_matrix(
            pixmap,
            &state.qr_cache,
            &state.qr_matrix,
            pad_left,
            pad_top,
            pad_size,
            [18, 18, 20, 255],
        );
    }

    // 8. Footer Status (only when QR code is visible)
    if show_qr_pad {
        let status_y = pad_top + pad_size + 18.0 * dpi * scale;
        let instruction_y = status_y + 18.0 * dpi * scale;

        match &state.status {
            QrShareStatus::WaitingForScan => {
                fonts.draw_text_centered(
                    pixmap,
                    "Scan with Phone Camera",
                    cx,
                    status_y,
                    16.0 * dpi * scale,
                    theme.text_primary,
                    true,
                );
                let mode_desc = match state.tab {
                    QrShareTab::Local => "Connects via Local Wi-Fi",
                    QrShareTab::Internet => "Connects securely over the Internet",
                };
                fonts.draw_text_centered(
                    pixmap,
                    mode_desc,
                    cx,
                    instruction_y,
                    13.5 * dpi * scale,
                    theme.text_secondary,
                    false,
                );
            }
            QrShareStatus::Scanned => {
                fonts.draw_text_centered(
                    pixmap,
                    "Device Connected",
                    cx,
                    status_y,
                    16.0 * dpi * scale,
                    theme.slice_hover_fill,
                    true,
                );
                let scanned_sub = match state.mode {
                    QrCardMode::SendFiles => "Tap download on phone to begin",
                    QrCardMode::SendText => "Preview opened on phone",
                    QrCardMode::ReceiveFromPhone => "Select files or paste text on phone",
                };
                fonts.draw_text_centered(
                    pixmap,
                    scanned_sub,
                    cx,
                    instruction_y,
                    13.5 * dpi * scale,
                    theme.text_secondary,
                    false,
                );
            }
            QrShareStatus::Sending => {
                let sending_title = match state.mode {
                    QrCardMode::ReceiveFromPhone => {
                        if let Some(pct) = state.receive_progress_pct {
                            format!("Receiving from Phone... {}%", pct)
                        } else {
                            "Receiving from Phone...".to_string()
                        }
                    }
                    QrCardMode::SendFiles | QrCardMode::SendText => "Sending to Phone...".to_string(),
                };
                let sending_sub = match state.mode {
                    QrCardMode::ReceiveFromPhone => "Uploading files to PC",
                    QrCardMode::SendText => "Syncing clipboard to device",
                    QrCardMode::SendFiles => "Downloading file on device",
                };
                fonts.draw_text_centered(
                    pixmap,
                    &sending_title,
                    cx,
                    status_y,
                    16.0 * dpi * scale,
                    theme.slice_hover_fill,
                    true,
                );
                fonts.draw_text_centered(
                    pixmap,
                    sending_sub,
                    cx,
                    instruction_y,
                    13.5 * dpi * scale,
                    theme.text_secondary,
                    false,
                );
            }
            QrShareStatus::Success => {
                let emerald = Color::from_rgba8(34, 197, 94, 255);
                let b_scale = state.badge_spring.value().max(0.0) * dpi * scale;

                if b_scale > 0.01 {
                    let mut check_pb = PathBuilder::new();
                    let ch_y = status_y - 2.0 * dpi * scale;
                    let p1 = (cx - 74.0 * dpi * scale, ch_y);
                    let p2 = (cx - 68.0 * dpi * scale, ch_y + 5.0 * dpi * scale);
                    let p3 = (cx - 58.0 * dpi * scale, ch_y - 6.0 * dpi * scale);
                    check_pb.move_to(p1.0, p1.1);
                    check_pb.line_to(p2.0, p2.1);
                    check_pb.line_to(p3.0, p3.1);

                    if let Some(check_path) = check_pb.finish() {
                        let mut check_paint = Paint::default();
                        check_paint.set_color(emerald);
                        check_paint.anti_alias = true;
                        let check_stroke = Stroke {
                            width: 2.6 * b_scale,
                            line_cap: LineCap::Round,
                            line_join: LineJoin::Round,
                            ..Default::default()
                        };
                        pixmap.stroke_path(&check_path, &check_paint, &check_stroke, Transform::identity(), None);
                    }
                }

                let success_title = match state.mode {
                    QrCardMode::ReceiveFromPhone if state.received_is_text => {
                        "Copied to PC Clipboard!".to_string()
                    }
                    QrCardMode::ReceiveFromPhone => {
                        if state.received_files_count == 1 {
                            "Received 1 File!".to_string()
                        } else {
                            format!("Received {} Files!", state.received_files_count)
                        }
                    }
                    QrCardMode::SendText => "Copied to Phone!".to_string(),
                    QrCardMode::SendFiles => "Downloaded to Phone!".to_string(),
                };
                let success_sub = match state.mode {
                    QrCardMode::ReceiveFromPhone if state.received_is_text => "Ready to paste on PC",
                    QrCardMode::ReceiveFromPhone => "Saved to destination folder",
                    QrCardMode::SendFiles | QrCardMode::SendText => "Transfer Complete",
                };

                fonts.draw_text_centered(
                    pixmap,
                    &success_title,
                    cx + 10.0 * dpi * scale,
                    status_y,
                    15.5 * dpi * scale,
                    emerald,
                    true,
                );
                fonts.draw_text_centered(
                    pixmap,
                    success_sub,
                    cx,
                    instruction_y,
                    13.0 * dpi * scale,
                    theme.text_secondary,
                    false,
                );
            }
            QrShareStatus::Failed(err) => {
                fonts.draw_text_centered(
                    pixmap,
                    "Transfer Failed",
                    cx,
                    status_y,
                    15.5 * dpi * scale,
                    theme.danger_text,
                    true,
                );
                fonts.draw_text_centered(
                    pixmap,
                    err,
                    cx,
                    instruction_y,
                    12.5 * dpi * scale,
                    theme.danger_text,
                    false,
                );
            }
        }

        // 9. "Copy Link" / "Open Folder" Action Button
        let copy_btn_w = 210.0 * dpi * scale;
        let copy_btn_h = 32.0 * dpi * scale;
        let copy_btn_left = cx - copy_btn_w / 2.0;
        let copy_btn_top = instruction_y + 14.0 * dpi * scale;
        let copy_btn_r = 8.0 * dpi * scale;

        let is_open_folder = state.is_open_folder_active();
        let is_feedback = !is_open_folder
            && state.copy_feedback_timer
                .map(|t| t.elapsed().as_secs_f32() < 2.0)
                .unwrap_or(false);

        let is_generating = !is_open_folder
            && state.tab == QrShareTab::Internet
            && (state.is_connecting_tunnel || state.internet_url.is_none());

        let mut copy_btn_pb = PathBuilder::new();
        push_rounded_rect(&mut copy_btn_pb, copy_btn_left, copy_btn_top, copy_btn_w, copy_btn_h, copy_btn_r);
        if let Some(btn_path) = copy_btn_pb.finish() {
            let mut btn_paint = Paint::default();
            btn_paint.anti_alias = true;

            if is_feedback {
                btn_paint.set_color_rgba8(34, 197, 94, 255);
                pixmap.fill_path(&btn_path, &btn_paint, FillRule::Winding, Transform::identity(), None);
            } else if is_generating {
                if theme.is_dark {
                    btn_paint.set_color_rgba8(40, 40, 44, 255);
                } else {
                    btn_paint.set_color_rgba8(240, 240, 244, 255);
                }
                pixmap.fill_path(&btn_path, &btn_paint, FillRule::Winding, Transform::identity(), None);
            } else if state.is_copy_hovered {
                if theme.is_dark {
                    btn_paint.set_color_rgba8(55, 55, 62, 255);
                } else {
                    btn_paint.set_color_rgba8(230, 230, 236, 255);
                }
                pixmap.fill_path(&btn_path, &btn_paint, FillRule::Winding, Transform::identity(), None);
            } else {
                if theme.is_dark {
                    btn_paint.set_color_rgba8(35, 35, 38, 255);
                } else {
                    btn_paint.set_color_rgba8(245, 245, 248, 255);
                }
                pixmap.fill_path(&btn_path, &btn_paint, FillRule::Winding, Transform::identity(), None);
            }

            let mut border_paint = Paint::default();
            border_paint.anti_alias = true;
            if is_feedback {
                border_paint.set_color_rgba8(34, 197, 94, 255);
            } else {
                border_paint.set_color(theme.border_subtle);
            }
            let border_stroke = Stroke {
                width: 1.0 * dpi * scale,
                ..Default::default()
            };
            pixmap.stroke_path(&btn_path, &border_paint, &border_stroke, Transform::identity(), None);

            let label_y = copy_btn_top + copy_btn_h / 2.0;
            if is_feedback {
                fonts.draw_text_centered(
                    pixmap,
                    "Copied to Clipboard!",
                    cx,
                    label_y,
                    13.0 * dpi * scale,
                    Color::from_rgba8(255, 255, 255, 255),
                    true,
                );
            } else if is_generating {
                fonts.draw_text_centered(
                    pixmap,
                    "Generating Link...",
                    cx,
                    label_y,
                    13.0 * dpi * scale,
                    theme.text_secondary,
                    false,
                );
            } else {
                let btn_label = if is_open_folder { "Open Folder" } else { "Copy Link" };
                fonts.draw_text_centered(
                    pixmap,
                    btn_label,
                    cx,
                    label_y,
                    13.0 * dpi * scale,
                    theme.text_primary,
                    true,
                );
            }
        }
    }

    // 10. Paired Mobile Direct-Push Buttons ("Send to <Phone Name>") below Copy Link
    let device_btn_count = state.visible_device_button_count();
    for idx in 0..device_btn_count {
        let dev = &state.paired_buttons[idx];
        let (btn_left, btn_top, btn_w, btn_h) = state.device_btn_rect(idx, cx, cy, scale);
        let btn_r = 8.0 * dpi * scale;
        let is_hovered = dev.is_online && state.hovered_device_idx == Some(idx);

        let mut dev_pb = PathBuilder::new();
        push_rounded_rect(&mut dev_pb, btn_left, btn_top, btn_w, btn_h, btn_r);
        if let Some(dev_path) = dev_pb.finish() {
            let mut fill_paint = Paint::default();
            fill_paint.anti_alias = true;
            if !dev.is_online {
                if theme.is_dark {
                    fill_paint.set_color_rgba8(28, 28, 32, 220);
                } else {
                    fill_paint.set_color_rgba8(244, 244, 247, 220);
                }
            } else if is_hovered {
                fill_paint.set_color(theme.slice_hover_fill);
            } else if theme.is_dark {
                fill_paint.set_color_rgba8(112, 102, 224, 38);
            } else {
                fill_paint.set_color_rgba8(108, 99, 216, 26);
            }
            pixmap.fill_path(&dev_path, &fill_paint, FillRule::Winding, Transform::identity(), None);

            let mut border_paint = Paint::default();
            border_paint.anti_alias = true;
            if !dev.is_online {
                border_paint.set_color(theme.border_subtle);
            } else if is_hovered {
                border_paint.set_color(theme.slice_hover_border);
            } else {
                border_paint.set_color_rgba8(112, 102, 224, 150);
            }
            let stroke = Stroke {
                width: 1.0 * dpi * scale,
                ..Default::default()
            };
            pixmap.stroke_path(&dev_path, &border_paint, &stroke, Transform::identity(), None);
        }

        let display_name = truncate_filename(&dev.device_name, 13);
        let btn_text = if dev.is_online {
            format!("Send to {display_name}")
        } else {
            format!("Send to {display_name} (Offline)")
        };

        let dot_r = 3.2 * dpi * scale;
        let dot_gap = 6.0 * dpi * scale;
        let font_sz = 12.5 * dpi * scale;
        let txt_w = fonts.measure_text(&btn_text, font_sz, dev.is_online);
        let group_w = dot_r * 2.0 + dot_gap + txt_w;
        let group_left = (cx - group_w / 2.0).max(btn_left + 10.0 * dpi * scale);
        let dot_cx = group_left + dot_r;
        let label_cy = btn_top + btn_h / 2.0;

        let mut dot_pb = PathBuilder::new();
        dot_pb.push_circle(dot_cx, label_cy, dot_r);
        if let Some(dot_path) = dot_pb.finish() {
            let mut dot_paint = Paint::default();
            dot_paint.anti_alias = true;
            if dev.is_online {
                dot_paint.set_color_rgba8(34, 197, 94, 255);
            } else {
                dot_paint.set_color_rgba8(130, 134, 145, 200);
            }
            pixmap.fill_path(&dot_path, &dot_paint, FillRule::Winding, Transform::identity(), None);
        }

        let text_color = if !dev.is_online {
            theme.text_secondary
        } else if is_hovered {
            Color::WHITE
        } else if theme.is_dark {
            Color::from_rgba8(224, 221, 255, 255)
        } else {
            Color::from_rgba8(75, 65, 185, 255)
        };
        fonts.draw_text_left(
            pixmap,
            &btn_text,
            dot_cx + dot_r + dot_gap,
            label_cy,
            font_sz,
            text_color,
            dev.is_online,
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_qr_card_close_hit_testing() {
        let card = QrCardState::new("http://192.168.1.100:8080/share/abc", "test.mp4", 1024, 1.0).unwrap();
        let cx = 240.0;
        let cy = 240.0;
        let (left, top, w, _) = card.card_bounds(cx, cy);

        let close_rel_x = (left + w - 24.0) - cx;
        let close_rel_y = (top + 24.0) - cy;
        assert!(card.hit_test_close(close_rel_x, close_rel_y, cx, cy));

        let other_rel_x = (left + w - 54.0) - cx;
        let other_rel_y = (top + 24.0) - cy;
        assert!(!card.hit_test_close(other_rel_x, other_rel_y, cx, cy));
    }

    #[test]
    fn test_qr_card_copy_button_hit_testing_and_url() {
        let mut card = QrCardState::new("http://192.168.1.100:8080/share/abc", "test.mp4", 1024, 1.0).unwrap();
        for _ in 0..60 {
            card.tick(1.0 / 60.0);
        }
        assert_eq!(card.current_share_url(), Some("http://192.168.1.100:8080/share/abc"));

        let cx = 240.0;
        let cy = 240.0;

        // In Local tab, hit testing copy button at center of button
        let scale = card.pop_in.value();
        let (_, top, _, _) = card.card_bounds(cx, cy);
        let tabs_y = top + 64.0 * scale;
        let tab_h = 32.0 * scale;
        let pad_size = 176.0 * scale;
        let pad_top = tabs_y + tab_h + 10.0 * scale;
        let status_y = pad_top + pad_size + 18.0 * scale;
        let instruction_y = status_y + 18.0 * scale;
        let btn_top = instruction_y + 14.0 * scale;
        let btn_center_y = btn_top + 16.0 * scale;
        let rel_y = btn_center_y - cy;
        let rel_x = 0.0; // center x

        assert!(card.hit_test_copy_btn(rel_x, rel_y, cx, cy));

        // Switch to internet without URL -> not ready
        card.switch_tab(QrShareTab::Internet);
        assert_eq!(card.current_share_url(), None);
        assert!(!card.hit_test_copy_btn(rel_x, rel_y, cx, cy));

        // Internet URL ready
        card.set_internet_url("https://share-tunnel.trycloudflare.com/share/abc");
        assert_eq!(card.current_share_url(), Some("https://share-tunnel.trycloudflare.com/share/abc"));
        assert!(card.hit_test_copy_btn(rel_x, rel_y, cx, cy));
    }

    #[test]
    fn test_qr_card_receive_and_text_modes() {
        let mut recv = QrCardState::new_with_mode(
            "http://192.168.1.50:9090/r/tok",
            "Receive from Phone",
            "Documents\\FileUC Received",
            QrCardMode::ReceiveFromPhone,
            1.0,
        )
        .unwrap();
        assert!(!recv.is_open_folder_active());
        recv.set_receiving_progress(45);
        assert_eq!(recv.status, QrShareStatus::Sending);
        assert_eq!(recv.receive_progress_pct, Some(45));

        recv.set_receive_files_success(2, std::path::PathBuf::from("C:\\tmp\\a.png"));
        assert_eq!(recv.status, QrShareStatus::Success);
        assert!(recv.is_open_folder_active());
        assert!(!recv.is_finished());

        let mut recv_text = QrCardState::new_with_mode(
            "http://192.168.1.50:9090/r/tok",
            "Receive from Phone",
            "Documents\\FileUC Received",
            QrCardMode::ReceiveFromPhone,
            1.0,
        )
        .unwrap();
        recv_text.set_receive_text_success();
        assert_eq!(recv_text.status, QrShareStatus::Success);
        assert!(recv_text.received_is_text);
        assert!(!recv_text.is_open_folder_active());
        // Must remain open so user can still send files or another text afterwards
        assert!(!recv_text.is_finished());

        // Subsequent file upload transitions cleanly out of text-success back to progress -> file-success
        recv_text.set_receiving_progress(35);
        assert_eq!(recv_text.status, QrShareStatus::Sending);
        assert!(!recv_text.received_is_text);
        recv_text.set_receive_files_success(1, std::path::PathBuf::from("C:\\tmp\\b.jpg"));
        assert!(recv_text.is_open_folder_active());

        let text_card = QrCardState::new_with_mode(
            "http://192.168.1.50:9090/s/tok",
            "Clipboard Text",
            "42 B",
            QrCardMode::SendText,
            1.0,
        )
        .unwrap();
        assert_eq!(text_card.mode, QrCardMode::SendText);
        assert!(!text_card.is_open_folder_active());
    }

    #[test]
    fn test_qr_card_paired_device_buttons_layout_and_hit_testing() {
        let mut card = QrCardState::new("http://192.168.1.100:8080/share/abc", "demo.pdf", 2048, 1.0).unwrap();
        for _ in 0..60 {
            card.tick(1.0 / 60.0);
        }
        assert_eq!(card.card_height_dip(), 400.0);
        assert_eq!(card.hit_test_device_btn(0.0, 180.0, 260.0, 260.0), None);

        card.set_paired_buttons(vec![
            QrPairedDeviceBtn {
                device_id: "d1".into(),
                device_name: "Pixel 8".into(),
                is_online: true,
            },
            QrPairedDeviceBtn {
                device_id: "d2".into(),
                device_name: "Galaxy S24".into(),
                is_online: false,
            },
        ]);
        assert!(card.card_height_dip() > 460.0);

        let cx = 260.0;
        let cy = 260.0;
        let scale = card.pop_in.value();
        for idx in 0..2 {
            let (l, t, w, h) = card.device_btn_rect(idx, cx, cy, scale);
            let rel_x = (l + w / 2.0) - cx;
            let rel_y = (t + h / 2.0) - cy;
            assert_eq!(card.hit_test_device_btn(rel_x, rel_y, cx, cy), Some(idx));
        }

        // ReceiveFromPhone mode never displays paired send buttons
        let mut recv = QrCardState::new_with_mode(
            "http://192.168.1.50:9090/r/tok",
            "Receive from Phone",
            "Downloads",
            QrCardMode::ReceiveFromPhone,
            1.0,
        )
        .unwrap();
        recv.set_paired_buttons(vec![QrPairedDeviceBtn {
            device_id: "d1".into(),
            device_name: "Pixel 8".into(),
            is_online: true,
        }]);
        assert_eq!(recv.card_height_dip(), 400.0);
        assert_eq!(recv.hit_test_device_btn(0.0, 180.0, 260.0, 260.0), None);
    }

    #[test]
    fn test_qr_card_download_animation_and_retry_hit_test() {
        let mut card = QrCardState::new("http://192.168.1.100:8080/share/abc", "demo.pdf", 2048, 1.0).unwrap();
        for _ in 0..60 {
            card.tick(1.0 / 60.0);
        }
        assert!(!card.tick(1.0 / 60.0));

        card.switch_tab(QrShareTab::Internet);
        assert!(card.is_connecting_tunnel);
        assert!(card.tick(1.0 / 60.0));

        card.is_connecting_tunnel = false;
        card.is_downloading = true;
        card.download_pct = Some(50);
        assert!(card.tick(1.0 / 60.0));
        assert!(card.smooth_download_pct > 0.0 && card.smooth_download_pct <= 50.0);

        card.is_downloading = false;
        card.set_tunnel_error("Network timeout");
        let cx = 240.0;
        let cy = 240.0;
        let base_h = card.card_height_dip();
        let tabs_y = cy - (base_h / 2.0 - 64.0);
        let pad_top = tabs_y + 32.0 + 10.0;
        let btn_center_y = pad_top + 176.0 / 2.0 + 25.0;
        assert!(card.hit_test_retry_btn(0.0, btn_center_y - cy, cx, cy));
        assert!(!card.hit_test_retry_btn(0.0, -50.0, cx, cy));
    }
}
