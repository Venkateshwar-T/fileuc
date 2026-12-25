use crate::spring::Spring;
use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};
use std::time::Instant;

#[derive(Debug, Clone, PartialEq)]
pub enum ProgressState {
    Converting(f32),
    Success,
    Failure(String),
}

/// Thread-safe exponential moving average (EMA) store for conversion durations so the
/// adaptive progress curve calibrates to the user's real machine speed over time.
fn duration_ema_store() -> &'static Mutex<HashMap<String, f32>> {
    static STORE: OnceLock<Mutex<HashMap<String, f32>>> = OnceLock::new();
    STORE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn default_expected_secs(action_key: &str) -> f32 {
    let k = action_key.to_lowercase();
    if k.contains("video") || k.contains("gif") || k.contains("mp3") || k.contains("ocr") {
        15.0
    } else if k.contains("word")
        || k.contains("doc")
        || k.contains("ppt")
        || k.contains("excel")
        || k.contains("xlsx")
        || k.contains("office")
    {
        10.0
    } else if k.contains("reduce") || k.contains("compress") || k.contains("pdf") || k.contains("merge") || k.contains("split") {
        5.0
    } else if k.contains("html") || k.contains("markdown") || k.contains("md") || k.contains("svg") {
        3.5
    } else if k.contains("png") || k.contains("jpg") || k.contains("jpeg") || k.contains("webp") || k.contains("bmp") || k.contains("ico") || k.contains("tiff") {
        2.0
    } else {
        6.0
    }
}

pub fn expected_duration_for_action(action_key: &str) -> f32 {
    let key = action_key.trim().to_lowercase();
    if !key.is_empty() {
        if let Ok(guard) = duration_ema_store().lock() {
            if let Some(&ema) = guard.get(&key) {
                return ema.clamp(1.2, 60.0);
            }
        }
    }
    default_expected_secs(&key)
}

pub fn record_action_duration(action_key: &str, elapsed_secs: f32) {
    let key = action_key.trim().to_lowercase();
    if key.is_empty() || !elapsed_secs.is_finite() || elapsed_secs < 0.2 {
        return;
    }
    let sample = elapsed_secs.clamp(0.4, 90.0);
    if let Ok(mut guard) = duration_ema_store().lock() {
        let entry = guard
            .entry(key.clone())
            .or_insert_with(|| default_expected_secs(&key));
        *entry = (*entry * 0.65 + sample * 0.35).clamp(1.2, 60.0);
    }
}

/// Computes an honest, smooth, adaptive perceived-progress ceiling for opaque single-file
/// operations whose backend has not yet emitted a >0% real fraction:
/// - `0.0s .. 0.45s`: subtle startup `0% → 6%` (fast 1s ops sweep straight to 100% cleanly)
/// - `0% → 40%`: ease-out during first ~40% of `expected_secs`
/// - `40% → 65%`: slower ease-out up to ~85% of `expected_secs`
/// - `65% → 90%`: asymptotic tail strictly capped at `0.90` until real completion arrives
pub fn adaptive_estimated_progress(elapsed_secs: f32, expected_secs: f32) -> f32 {
    let e = elapsed_secs.max(0.0);
    let exp = expected_secs.max(1.2);
    if e < 0.45 {
        return (e / 0.45) * 0.06;
    }
    let t = e - 0.45;
    let s1_end = (exp * 0.40).max(0.8);
    let s2_end = (exp * 0.85).max(s1_end + 1.2);

    if t <= s1_end {
        // Ease-out quad from 0.06 -> 0.40
        let u = (t / s1_end).clamp(0.0, 1.0);
        let eased = 1.0 - (1.0 - u) * (1.0 - u);
        0.06 + eased * 0.34
    } else if t <= s2_end {
        // Ease-out quad from 0.40 -> 0.65
        let u = ((t - s1_end) / (s2_end - s1_end)).clamp(0.0, 1.0);
        let eased = 1.0 - (1.0 - u) * (1.0 - u);
        0.40 + eased * 0.25
    } else {
        // Asymptotic tail from 0.65 -> max 0.90 (never reaches 1.0 prematurely)
        let extra = t - s2_end;
        let tau = (exp * 0.85).max(3.5);
        let tail = 1.0 - (-extra / tau).exp();
        (0.65 + tail * 0.25).min(0.90)
    }
}

pub struct ProgressTracker {
    state: ProgressState,
    shown_progress: f32,
    target_progress: f32,
    badge_scale: Spring,
    outcome_popped: bool,
    pending_success: bool,
    completed_at: Option<Instant>,
    is_detailed: bool,
    start_time: Instant,
    smoothed_remaining_secs: f32,
    action_key: String,
    expected_secs: f32,
    elapsed_override: f32,
    duration_recorded: bool,
}

impl ProgressTracker {
    pub fn new() -> Self {
        Self::new_detailed(false)
    }

    pub fn new_detailed(is_detailed: bool) -> Self {
        Self::new_for_action("", is_detailed)
    }

    pub fn new_for_action(action_key: &str, is_detailed: bool) -> Self {
        let mut badge = Spring::new(0.0, 420.0, 16.0);
        badge.set_target(1.0);
        let expected_secs = expected_duration_for_action(action_key);
        Self {
            state: ProgressState::Converting(0.0),
            shown_progress: 0.0,
            target_progress: 0.0,
            badge_scale: badge,
            outcome_popped: false,
            pending_success: false,
            completed_at: None,
            is_detailed,
            start_time: Instant::now(),
            smoothed_remaining_secs: 0.0,
            action_key: action_key.trim().to_string(),
            expected_secs,
            elapsed_override: 0.0,
            duration_recorded: false,
        }
    }

    pub fn is_detailed(&self) -> bool {
        self.is_detailed
    }

    pub fn update(&mut self, fraction: f32) {
        let f = fraction.clamp(0.0, 1.0);
        self.target_progress = self.target_progress.max(f);
        if matches!(self.state, ProgressState::Converting(_)) {
            self.state = ProgressState::Converting(self.shown_progress.max(self.target_progress));
        }
    }

    pub fn mark_success(&mut self) {
        if !self.duration_recorded && !self.action_key.is_empty() {
            record_action_duration(&self.action_key, self.start_time.elapsed().as_secs_f32());
            self.duration_recorded = true;
        }
        self.target_progress = 1.0;
        self.pending_success = true;
        self.state = ProgressState::Success;
    }

    pub fn mark_failure(&mut self, reason: String) {
        self.duration_recorded = true;
        self.state = ProgressState::Failure(reason);
        self.completed_at = Some(Instant::now());
    }

    pub fn state(&self) -> &ProgressState {
        &self.state
    }

    pub fn shown_progress(&self) -> f32 {
        self.shown_progress
    }

    pub fn badge_scale(&self) -> f32 {
        if self.outcome_popped {
            self.badge_scale.value().max(0.0)
        } else {
            0.0
        }
    }

    pub fn is_popped(&self) -> bool {
        self.outcome_popped
    }

    pub fn eta_text(&self) -> String {
        let elapsed = self.start_time.elapsed().as_secs_f32().max(self.elapsed_override);
        if self.target_progress >= 0.995 || self.pending_success {
            return "Finishing...".to_string();
        }
        // When the backend has not emitted real fractional progress yet, show calm honest copy
        // rather than a misleading oscillating countdown.
        if self.target_progress < 0.02 {
            return if elapsed < 0.6 {
                "Starting...".to_string()
            } else if elapsed < 6.5 {
                "Working...".to_string()
            } else {
                "Still working...".to_string()
            };
        }

        let f = self.target_progress.max(self.shown_progress).clamp(0.0, 1.0);
        if elapsed < 0.8 {
            return "Calculating...".to_string();
        }

        let secs = if self.smoothed_remaining_secs > 0.0 {
            self.smoothed_remaining_secs
        } else {
            let raw_rate = f / elapsed.max(0.1);
            ((1.0 - f) / raw_rate.max(0.001)).max(0.0)
        };

        if secs < 1.0 {
            "~1 sec".to_string()
        } else if secs < 60.0 {
            format!("~{:.0} sec", secs)
        } else if secs < 3600.0 {
            let mins = (secs / 60.0).round().max(1.0);
            format!("~{:.0} min", mins)
        } else {
            let hrs = (secs / 3600.0).floor();
            let mins = ((secs % 3600.0) / 60.0).round();
            format!("~{:.0}h {:.0}m", hrs, mins)
        }
    }

    pub fn hit_test_stop(&self, rel_x: f32, rel_y: f32, _cx: f32, _cy: f32, dpi_scale: f32) -> bool {
        if !self.is_detailed {
            return false;
        }
        // In detailed mode, STOP button is centered horizontally at rel_x = 0,
        // vertically at rel_y = 22.0 * dpi_scale, width ~48px, height ~20px.
        let stop_center_y = 22.0 * dpi_scale;
        let half_w = 26.0 * dpi_scale;
        let half_h = 12.0 * dpi_scale;
        rel_x.abs() <= half_w && (rel_y - stop_center_y).abs() <= half_h
    }

    pub fn tick(&mut self, dt: f32) -> bool {
        let mut animating = false;
        let dt_clamped = dt.max(0.0);

        if self.pending_success {
            // Rapid, fluid completion sweep (sweeps remaining distance to 100% in ~220ms)
            let remaining = (1.0 - self.shown_progress).max(0.0);
            if remaining > 0.001 {
                let sweep_speed = (remaining / 0.22).clamp(3.8, 6.0);
                self.shown_progress = (self.shown_progress + sweep_speed * dt_clamped).min(1.0);
                animating = true;
            }

            if self.shown_progress >= 0.995 {
                self.shown_progress = 1.0;
                if !self.outcome_popped {
                    self.outcome_popped = true;
                    self.badge_scale.set_velocity(9.5);
                    self.completed_at = Some(Instant::now());
                    animating = true;
                }
            }
        } else if matches!(self.state, ProgressState::Converting(_)) {
            self.elapsed_override += dt_clamped;
            let elapsed = self.start_time.elapsed().as_secs_f32().max(self.elapsed_override);

            // Real progress wins strictly whenever the backend reports >0% progress
            // (multi-file batches, ffmpeg, PDF splits). For opaque single-file ops that stay
            // at 0.0 until completion, smoothly glide through 40% -> 65% -> max 90%.
            let desired = if self.target_progress >= 0.995 {
                self.target_progress
            } else if self.target_progress > 0.0 {
                self.target_progress.max(self.shown_progress)
            } else {
                adaptive_estimated_progress(elapsed, self.expected_secs).min(0.90)
            };

            let diff = desired - self.shown_progress;
            if diff > 0.0001 {
                let track_rate = (diff * 4.5).clamp(0.12, 3.5);
                self.shown_progress = (self.shown_progress + track_rate * dt_clamped).min(desired);
                animating = true;
            } else if self.target_progress == 0.0 && desired < 0.90 {
                // Keep ticking gently while an opaque conversion is still running
                animating = true;
            }

            self.state = ProgressState::Converting(self.shown_progress);

            // Update smoothed ETA only when backed by real fractional progress
            let f = self.target_progress.clamp(0.0, 1.0);
            if f >= 0.02 && elapsed >= 0.8 {
                let raw_rate = f / elapsed;
                let instant_rem = ((1.0 - f) / raw_rate.max(0.001)).max(0.0);
                if self.smoothed_remaining_secs <= 0.0 {
                    self.smoothed_remaining_secs = instant_rem;
                } else {
                    let counted_down = (self.smoothed_remaining_secs - dt_clamped).max(1.0);
                    let alpha = if instant_rem > counted_down { 0.05 } else { 0.20 };
                    self.smoothed_remaining_secs = (1.0 - alpha) * counted_down + alpha * instant_rem;
                }
            }
        }

        if self.outcome_popped {
            if self.badge_scale.tick(dt_clamped) {
                animating = true;
            }
        }

        animating
    }

    pub fn fade_elapsed(&self) -> bool {
        match (&self.state, self.completed_at) {
            (ProgressState::Success, Some(at)) => {
                self.outcome_popped && at.elapsed().as_secs_f32() >= 0.9
            }
            (ProgressState::Failure(_), Some(at)) => at.elapsed().as_secs_f32() >= 3.5,
            _ => false,
        }
    }
}

impl Default for ProgressTracker {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_adaptive_curve_stages_and_cap() {
        let p_start = adaptive_estimated_progress(0.2, 10.0);
        let p_mid1 = adaptive_estimated_progress(4.0, 10.0);
        let p_mid2 = adaptive_estimated_progress(9.0, 10.0);
        let p_long = adaptive_estimated_progress(120.0, 10.0);

        assert!(p_start > 0.0 && p_start < 0.06, "startup should stay subtle: {p_start}");
        assert!(p_mid1 >= 0.35 && p_mid1 <= 0.45, "stage 1 should approach ~40%: {p_mid1}");
        assert!(p_mid2 >= 0.60 && p_mid2 <= 0.68, "stage 2 should approach ~65%: {p_mid2}");
        assert!(p_long <= 0.90 && p_long > 0.85, "tail must cap strictly at 0.90: {p_long}");
    }

    #[test]
    fn test_tracker_never_regresses_and_sweeps_to_100() {
        let mut tracker = ProgressTracker::new_for_action("doc_to_pdf", true);
        let mut prev = 0.0;
        for _ in 0..300 {
            tracker.tick(0.05); // 15s simulated
            let cur = tracker.shown_progress();
            assert!(cur >= prev, "progress regressed: {cur} < {prev}");
            assert!(cur <= 0.90, "opaque progress exceeded 90%: {cur}");
            prev = cur;
        }
        assert!(prev > 0.60, "expected slow op to glide past 60%, got {prev}");
        // Late real update below shown value must never pull progress backward
        tracker.update(0.25);
        tracker.tick(0.05);
        assert!(tracker.shown_progress() >= prev);

        tracker.mark_success();
        for _ in 0..40 {
            tracker.tick(0.02);
        }
        assert_eq!(tracker.shown_progress(), 1.0);
        assert!(tracker.is_popped());
    }

    #[test]
    fn test_fast_op_sweeps_cleanly() {
        let mut tracker = ProgressTracker::new_for_action("to_png", false);
        tracker.tick(0.1);
        assert!(tracker.shown_progress() < 0.06);
        tracker.mark_success();
        for _ in 0..30 {
            tracker.tick(0.02);
        }
        assert_eq!(tracker.shown_progress(), 1.0);
        assert!(tracker.is_popped());
    }
}
