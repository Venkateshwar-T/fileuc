//! High-quality QR Code encoder wrapper based on Project Nayuki's ISO/IEC 18004 engine.

use crate::qrcodegen::{QrCode as NayukiQr, QrCodeEcc};

#[derive(Clone, Debug, PartialEq)]
pub struct QrCode {
    pub size: usize,
    pub modules: Vec<Vec<bool>>,
}

impl QrCode {
    pub fn encode_text(text: &str) -> Result<Self, String> {
        let qr = NayukiQr::encode_text(text, QrCodeEcc::Medium)
            .map_err(|e| e.to_string())?;
        let size = qr.size() as usize;
        let mut modules = vec![vec![false; size]; size];
        for y in 0..size {
            for x in 0..size {
                modules[y][x] = qr.get_module(x as i32, y as i32);
            }
        }
        Ok(Self { size, modules })
    }

    /// Encodes all dark modules into a compact single-path SVG `d` string (`viewBox 0 0 size size`).
    pub fn to_svg_path(&self) -> String {
        let mut d = String::new();
        for (y, row) in self.modules.iter().enumerate() {
            for (x, &dark) in row.iter().enumerate() {
                if dark {
                    d.push_str(&format!("M{x},{y}h1v1h-1z"));
                }
            }
        }
        d
    }
}
