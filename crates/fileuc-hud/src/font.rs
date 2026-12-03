use ab_glyph::{Font, FontArc, PxScale, ScaleFont};
use std::collections::HashMap;
use std::sync::Mutex;
use tiny_skia::{Color, Pixmap, PremultipliedColorU8};

#[derive(Clone)]
struct CachedGlyph {
    rel_min_x: i32,
    rel_min_y: i32,
    w: u32,
    h: u32,
    alpha: Vec<u8>,
}

type GlyphCacheKey = (u8, u16, u32, u8, u8);
const MAX_GLYPH_CACHE_ENTRIES: usize = 1024;

pub struct FontContext {
    bold: Option<FontArc>,
    regular: Option<FontArc>,
    cjk: Option<FontArc>,
    glyph_cache: Mutex<HashMap<GlyphCacheKey, CachedGlyph>>,
}

impl Default for FontContext {
    fn default() -> Self {
        Self::new()
    }
}

impl FontContext {
    pub fn new() -> Self {
        let fonts_dir = std::env::var("WINDIR")
            .or_else(|_| std::env::var("SystemRoot"))
            .map(|windir| std::path::PathBuf::from(windir).join("Fonts"))
            .unwrap_or_else(|_| std::path::PathBuf::from(r"C:\Windows\Fonts"));

        let bold = std::fs::read(fonts_dir.join("segoeuib.ttf"))
            .ok()
            .and_then(|bytes| FontArc::try_from_vec(bytes).ok());
        let regular = std::fs::read(fonts_dir.join("segoeui.ttf"))
            .ok()
            .and_then(|bytes| FontArc::try_from_vec(bytes).ok());

        // Fallback to Arial if Segoe UI is not present
        let (bold, regular) = if bold.is_none() && regular.is_none() {
            let arial_b = std::fs::read(fonts_dir.join("arialbd.ttf"))
                .ok()
                .and_then(|bytes| FontArc::try_from_vec(bytes).ok());
            let arial_r = std::fs::read(fonts_dir.join("arial.ttf"))
                .ok()
                .and_then(|bytes| FontArc::try_from_vec(bytes).ok());
            (arial_b, arial_r)
        } else {
            (bold, regular)
        };

        // CJK & International Fallback Font (Microsoft YaHei, Malgun Gothic, Meiryo, or Segoe UI Symbol)
        let cjk_candidates = [
            "msyh.ttc",
            "msyhl.ttc",
            "malgun.ttf",
            "meiryo.ttc",
            "msgothic.ttc",
            "seguisym.ttf",
        ];
        let cjk = cjk_candidates.iter().find_map(|name| {
            std::fs::read(fonts_dir.join(name))
                .ok()
                .and_then(|bytes| FontArc::try_from_vec(bytes).ok())
        });

        Self {
            bold,
            regular,
            cjk,
            glyph_cache: Mutex::new(HashMap::with_capacity(256)),
        }
    }

    fn resolve_primary(&self, bold: bool) -> Option<(u8, &FontArc)> {
        if bold {
            self.bold
                .as_ref()
                .map(|f| (0u8, f))
                .or_else(|| self.regular.as_ref().map(|f| (1u8, f)))
        } else {
            self.regular
                .as_ref()
                .map(|f| (1u8, f))
                .or_else(|| self.bold.as_ref().map(|f| (0u8, f)))
        }
    }

    fn resolve_font_for_char<'a>(
        &'a self,
        ch: char,
        primary_slot: u8,
        primary: &'a FontArc,
    ) -> (u8, &'a FontArc) {
        if primary.glyph_id(ch).0 != 0 {
            (primary_slot, primary)
        } else if let Some(ref cjk) = self.cjk {
            if cjk.glyph_id(ch).0 != 0 {
                (2u8, cjk)
            } else {
                (primary_slot, primary)
            }
        } else {
            (primary_slot, primary)
        }
    }

    fn layout_glyphs<'a>(
        &'a self,
        text: &str,
        font_size: f32,
        primary_slot: u8,
        primary: &'a FontArc,
    ) -> (f32, Vec<(char, f32, u8, &'a FontArc, ab_glyph::GlyphId)>) {
        let scale = PxScale::from(font_size);
        let mut glyph_data = Vec::with_capacity(text.len());
        let mut current_x = 0.0f32;
        let mut last_glyph: Option<(u8, ab_glyph::GlyphId)> = None;

        for ch in text.chars() {
            if ch.is_control() {
                continue;
            }
            let (slot, active_font) = self.resolve_font_for_char(ch, primary_slot, primary);
            let scaled_font = active_font.as_scaled(scale);
            let glyph_id = scaled_font.glyph_id(ch);

            if let Some((prev_slot, prev_glyph)) = last_glyph {
                if prev_slot == slot {
                    current_x += scaled_font.kern(prev_glyph, glyph_id);
                }
            }
            let rel_x = current_x;
            current_x += scaled_font.h_advance(glyph_id);
            last_glyph = Some((slot, glyph_id));
            glyph_data.push((ch, rel_x, slot, active_font, glyph_id));
        }

        (current_x, glyph_data)
    }

    pub fn measure_text(&self, text: &str, font_size: f32, bold: bool) -> f32 {
        let (primary_slot, font) = match self.resolve_primary(bold) {
            Some(pair) => pair,
            None => return text.chars().count() as f32 * font_size * 0.55,
        };
        self.layout_glyphs(text, font_size, primary_slot, font).0
    }

    pub fn draw_text_left(
        &self,
        pixmap: &mut Pixmap,
        text: &str,
        start_x: f32,
        cy: f32,
        font_size: f32,
        color: Color,
        bold: bool,
    ) -> f32 {
        self.draw_text_aligned(pixmap, text, start_x, cy, font_size, color, bold, false)
    }

    pub fn draw_text_centered(
        &self,
        pixmap: &mut Pixmap,
        text: &str,
        cx: f32,
        cy: f32,
        font_size: f32,
        color: Color,
        bold: bool,
    ) {
        self.draw_text_aligned(pixmap, text, cx, cy, font_size, color, bold, true);
    }

    #[allow(clippy::too_many_arguments)]
    fn draw_text_aligned(
        &self,
        pixmap: &mut Pixmap,
        text: &str,
        anchor_x: f32,
        cy: f32,
        font_size: f32,
        color: Color,
        bold: bool,
        centered: bool,
    ) -> f32 {
        let (primary_slot, font) = match self.resolve_primary(bold) {
            Some(pair) => pair,
            None => return 0.0,
        };

        let scale = PxScale::from(font_size);
        let (total_width, glyph_data) = self.layout_glyphs(text, font_size, primary_slot, font);
        let start_x = if centered {
            anchor_x - total_width / 2.0
        } else {
            anchor_x
        };

        let ascent = font.as_scaled(scale).ascent();
        let cap_height = ascent * 0.72;
        let baseline_y = cy + (cap_height / 2.0);
        let iy = baseline_y.floor() as i32;
        let y_bin = (((baseline_y - iy as f32).clamp(0.0, 0.999)) * 4.0) as u8;

        let width = pixmap.width() as i32;
        let height = pixmap.height() as i32;
        let pixels = pixmap.pixels_mut();

        let color_a = (color.alpha() * 255.0).round() as u32;
        if color_a == 0 {
            return total_width;
        }
        let color_r = (color.red() * 255.0).round() as u32;
        let color_g = (color.green() * 255.0).round() as u32;
        let color_b = (color.blue() * 255.0).round() as u32;
        let size_bits = font_size.to_bits();

        let mut cache = self.glyph_cache.lock().unwrap_or_else(|e| e.into_inner());

        for (ch, rel_x, slot, active_font, glyph_id) in glyph_data {
            let abs_x = start_x + rel_x;
            let ix = abs_x.floor() as i32;
            let x_bin = (((abs_x - ix as f32).clamp(0.0, 0.999)) * 4.0) as u8;
            let key: GlyphCacheKey = (slot, glyph_id.0, size_bits, x_bin, y_bin);

            let entry = if let Some(hit) = cache.get(&key) {
                hit
            } else {
                if cache.len() >= MAX_GLYPH_CACHE_ENTRIES {
                    cache.clear();
                }
                let scaled_font = active_font.as_scaled(scale);
                let mut glyph = scaled_font.scaled_glyph(ch);
                glyph.position = ab_glyph::point(
                    (x_bin as f32 + 0.5) * 0.25,
                    (y_bin as f32 + 0.5) * 0.25,
                );

                let raster = if let Some(outlined) = active_font.outline_glyph(glyph) {
                    let bounds = outlined.px_bounds();
                    let w = ((bounds.max.x - bounds.min.x).ceil() as i32).max(0) as u32;
                    let h = ((bounds.max.y - bounds.min.y).ceil() as i32).max(0) as u32;
                    let mut alpha = vec![0u8; (w * h) as usize];
                    outlined.draw(|gx, gy, coverage| {
                        if gx < w && gy < h {
                            alpha[(gy * w + gx) as usize] =
                                (coverage * 255.0).round().clamp(0.0, 255.0) as u8;
                        }
                    });
                    CachedGlyph {
                        rel_min_x: bounds.min.x.floor() as i32,
                        rel_min_y: bounds.min.y.floor() as i32,
                        w,
                        h,
                        alpha,
                    }
                } else {
                    CachedGlyph {
                        rel_min_x: 0,
                        rel_min_y: 0,
                        w: 0,
                        h: 0,
                        alpha: Vec::new(),
                    }
                };
                cache.entry(key).or_insert(raster)
            };

            if entry.w == 0 || entry.h == 0 {
                continue;
            }

            let base_px = ix + entry.rel_min_x;
            let base_py = iy + entry.rel_min_y;
            for gy in 0..entry.h as i32 {
                let py = base_py + gy;
                if py < 0 || py >= height {
                    continue;
                }
                let row_offset = (gy as u32 * entry.w) as usize;
                let pix_row = (py * width) as usize;
                for gx in 0..entry.w as i32 {
                    let cov = entry.alpha[row_offset + gx as usize];
                    if cov <= 2 {
                        continue;
                    }
                    let px = base_px + gx;
                    if px < 0 || px >= width {
                        continue;
                    }
                    let idx = pix_row + px as usize;
                    let dst = pixels[idx];

                    let src_a = (color_a * cov as u32 + 127) / 255;
                    if src_a == 0 {
                        continue;
                    }
                    let src_r = (color_r * src_a + 127) / 255;
                    let src_g = (color_g * src_a + 127) / 255;
                    let src_b = (color_b * src_a + 127) / 255;

                    let inv_a = 255 - src_a;
                    let out_r = src_r + (dst.red() as u32 * inv_a + 127) / 255;
                    let out_g = src_g + (dst.green() as u32 * inv_a + 127) / 255;
                    let out_b = src_b + (dst.blue() as u32 * inv_a + 127) / 255;
                    let out_a = src_a + (dst.alpha() as u32 * inv_a + 127) / 255;

                    let out_a_clamped = out_a.min(255) as u8;
                    if let Some(c) = PremultipliedColorU8::from_rgba(
                        out_r.min(out_a).min(255) as u8,
                        out_g.min(out_a).min(255) as u8,
                        out_b.min(out_a).min(255) as u8,
                        out_a_clamped,
                    ) {
                        pixels[idx] = c;
                    }
                }
            }
        }

        total_width
    }
}
