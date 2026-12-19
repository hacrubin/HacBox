//! Pure-Rust QR code decoder supporting raw RGBA pixel buffers (e.g. from `rune::clipboard`)
//! and encoded image bytes (PNG, JPEG, BMP, WebP) via `image` + `rqrr`.

use std::fmt;

/// Errors returned while decoding QR codes from raw pixels or encoded images.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum QrDecodeError {
    EmptyDimensions,
    BufferSizeMismatch { expected: usize, actual: usize },
    InvalidImage(String),
    NoQrFound,
    DecodeFailed(String),
}

impl fmt::Display for QrDecodeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::EmptyDimensions => write!(f, "image dimensions must be non-zero"),
            Self::BufferSizeMismatch { expected, actual } => {
                write!(
                    f,
                    "pixel buffer size mismatch: expected {expected} bytes, got {actual}"
                )
            }
            Self::InvalidImage(err) => write!(f, "failed to decode image bytes: {err}"),
            Self::NoQrFound => write!(f, "no QR code found in image"),
            Self::DecodeFailed(err) => write!(f, "QR grid detected but decoding failed: {err}"),
        }
    }
}

impl std::error::Error for QrDecodeError {}

/// Decodes all QR payloads from an encoded image buffer (PNG, JPEG, BMP, WebP).
///
/// Alpha channels are composited over opaque white so transparent QR PNGs decode cleanly,
/// and dark-mode (inverted) QR codes are automatically retried if normal polarity finds none.
pub fn decode_qr_image_bytes(bytes: &[u8]) -> Result<Vec<String>, QrDecodeError> {
    if bytes.is_empty() {
        return Err(QrDecodeError::InvalidImage("empty input buffer".to_owned()));
    }
    let dyn_img =
        image::load_from_memory(bytes).map_err(|e| QrDecodeError::InvalidImage(e.to_string()))?;
    let rgba = dyn_img.to_rgba8();
    decode_qr_rgba(rgba.width(), rgba.height(), rgba.as_raw())
}

/// Decodes the first QR payload from encoded image bytes (PNG, JPEG, BMP, WebP).
pub fn decode_qr_first_from_bytes(bytes: &[u8]) -> Result<String, QrDecodeError> {
    decode_qr_image_bytes(bytes)?
        .into_iter()
        .next()
        .ok_or(QrDecodeError::NoQrFound)
}

/// Decodes all QR payloads from an RGBA8888 pixel buffer (matching `rune::clipboard` images).
pub fn decode_qr_rgba(width: u32, height: u32, rgba: &[u8]) -> Result<Vec<String>, QrDecodeError> {
    let w = width as usize;
    let h = height as usize;
    if w == 0 || h == 0 {
        return Err(QrDecodeError::EmptyDimensions);
    }
    let pixel_count = w.checked_mul(h).ok_or(QrDecodeError::EmptyDimensions)?;
    let expected = pixel_count
        .checked_mul(4)
        .ok_or(QrDecodeError::EmptyDimensions)?;
    if rgba.len() != expected {
        return Err(QrDecodeError::BufferSizeMismatch {
            expected,
            actual: rgba.len(),
        });
    }

    // Composite straight-alpha RGBA over opaque white and compute Rec.709 luma.
    let mut luma = Vec::with_capacity(pixel_count);
    for px in rgba.as_chunks::<4>().0 {
        let a = u32::from(px[3]);
        let inv_a = 255 - a;
        let r = (u32::from(px[0]) * a + 255 * inv_a) / 255;
        let g = (u32::from(px[1]) * a + 255 * inv_a) / 255;
        let b = (u32::from(px[2]) * a + 255 * inv_a) / 255;
        let y = (54 * r + 183 * g + 19 * b) / 256;
        luma.push(y.min(255) as u8);
    }

    decode_qr_luma(width, height, &luma)
}

/// Decodes the first QR payload from an RGBA8888 pixel buffer.
pub fn decode_qr_first_from_rgba(
    width: u32,
    height: u32,
    rgba: &[u8],
) -> Result<String, QrDecodeError> {
    decode_qr_rgba(width, height, rgba)?
        .into_iter()
        .next()
        .ok_or(QrDecodeError::NoQrFound)
}

/// Decodes all QR payloads from an 8-bit greyscale luma buffer (`width * height` bytes).
pub fn decode_qr_luma(width: u32, height: u32, luma: &[u8]) -> Result<Vec<String>, QrDecodeError> {
    let w = width as usize;
    let h = height as usize;
    if w == 0 || h == 0 {
        return Err(QrDecodeError::EmptyDimensions);
    }
    let expected = w.checked_mul(h).ok_or(QrDecodeError::EmptyDimensions)?;
    if luma.len() != expected {
        return Err(QrDecodeError::BufferSizeMismatch {
            expected,
            actual: luma.len(),
        });
    }

    match run_rqrr(w, h, luma, false) {
        Ok(found) if !found.is_empty() => Ok(found),
        first_err => {
            // Retry with inverted luminance to support white-on-dark QR codes.
            match run_rqrr(w, h, luma, true) {
                Ok(found) if !found.is_empty() => Ok(found),
                Ok(_) => first_err.and(Err(QrDecodeError::NoQrFound)),
                Err(inv_err) => match first_err {
                    Err(QrDecodeError::DecodeFailed(msg)) => Err(QrDecodeError::DecodeFailed(msg)),
                    _ => Err(inv_err),
                },
            }
        }
    }
}

fn run_rqrr(
    width: usize,
    height: usize,
    luma: &[u8],
    invert: bool,
) -> Result<Vec<String>, QrDecodeError> {
    let mut prepared = rqrr::PreparedImage::prepare_from_greyscale(width, height, |x, y| {
        let v = luma[y * width + x];
        if invert { 255 - v } else { v }
    });
    let grids = prepared.detect_grids();
    if grids.is_empty() {
        return Err(QrDecodeError::NoQrFound);
    }

    let mut results = Vec::new();
    let mut last_err: Option<String> = None;
    for grid in grids {
        match grid.decode() {
            Ok((_meta, content)) => {
                let trimmed = content.trim().to_owned();
                if !trimmed.is_empty() && !results.contains(&trimmed) {
                    results.push(trimmed);
                }
            }
            Err(err) => {
                last_err = Some(err.to_string());
            }
        }
    }

    if results.is_empty() {
        Err(match last_err {
            Some(err) => QrDecodeError::DecodeFailed(err),
            None => QrDecodeError::NoQrFound,
        })
    } else {
        Ok(results)
    }
}
