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

/// Converts a CPU-backed [`rune::VideoFrame`] (from [`rune::NativeSurface::latest_video_frame`],
/// e.g. Windows Media Foundation or Linux GStreamer `Camera` under `CpuFirst::Only`) into:
/// - a downscaled RGBA [`rune::Pixels`] preview (width capped at `max_preview_w.max(64)`)
/// - an 8-bit greyscale luma plane `(luma_w, luma_h, luma)` ready for [`decode_qr_luma`].
///
/// Returns `None` for GPU-backed frames (`as_strided_bytes()` is `None`) or unsupported 10/16-bit
/// HDR pixel formats. 100% pure CPU, zero `NeedsGpu`.
pub fn video_frame_to_preview_and_luma(
    frame: &rune::VideoFrame,
    max_preview_w: u32,
) -> Option<(rune::Pixels, u32, u32, Vec<u8>)> {
    use rune::native_surface::Format;

    let view = frame.as_strided_bytes()?;
    let bf = view.frame;
    let src_w = bf.width as usize;
    let src_h = bf.height as usize;
    if src_w == 0 || src_h == 0 {
        return None;
    }
    let stride = view.stride_bytes;
    let p0 = &bf.planes[0];
    let p1 = &bf.planes[1];

    let max_prev = max_preview_w.max(64) as usize;
    let prev_step = src_w.div_ceil(max_prev).max(1);
    let prev_w = src_w.div_ceil(prev_step);
    let prev_h = src_h.div_ceil(prev_step);
    let mut prev_rgba = vec![255u8; prev_w.checked_mul(prev_h)?.checked_mul(4)?];

    // Cap QR luma decode width at 960px for crisp sub-20ms scanning even on 1080p/4K webcams.
    let luma_step = src_w.div_ceil(960).max(1);
    let luma_w = src_w.div_ceil(luma_step);
    let luma_h = src_h.div_ceil(luma_step);
    let mut luma = vec![0u8; luma_w.checked_mul(luma_h)?];

    match bf.format {
        Format::Bgra | Format::Bgrx | Format::Rgbx => {
            let is_rgb = matches!(bf.format, Format::Rgbx);
            let min_row = src_w.checked_mul(4)?;
            if stride < min_row
                || p0.len() < (src_h - 1).checked_mul(stride)?.checked_add(min_row)?
            {
                return None;
            }
            for (dy, py) in (0..src_h).step_by(prev_step).enumerate() {
                let row_off = py * stride;
                for (dx, px) in (0..src_w).step_by(prev_step).enumerate() {
                    let i = row_off + px * 4;
                    let dst = (dy * prev_w + dx) * 4;
                    if is_rgb {
                        prev_rgba[dst] = p0[i];
                        prev_rgba[dst + 1] = p0[i + 1];
                        prev_rgba[dst + 2] = p0[i + 2];
                    } else {
                        prev_rgba[dst] = p0[i + 2];
                        prev_rgba[dst + 1] = p0[i + 1];
                        prev_rgba[dst + 2] = p0[i];
                    }
                    prev_rgba[dst + 3] = 255;
                }
            }
            for (dy, py) in (0..src_h).step_by(luma_step).enumerate() {
                let row_off = py * stride;
                for (dx, px) in (0..src_w).step_by(luma_step).enumerate() {
                    let i = row_off + px * 4;
                    let (r, g, b) = if is_rgb {
                        (u32::from(p0[i]), u32::from(p0[i + 1]), u32::from(p0[i + 2]))
                    } else {
                        (u32::from(p0[i + 2]), u32::from(p0[i + 1]), u32::from(p0[i]))
                    };
                    luma[dy * luma_w + dx] = ((54 * r + 183 * g + 19 * b) >> 8).min(255) as u8;
                }
            }
        }
        Format::Nv12Video | Format::Nv12Full => {
            let full_range = matches!(bf.format, Format::Nv12Full);
            if stride < src_w || p0.len() < (src_h - 1).checked_mul(stride)?.checked_add(src_w)? {
                return None;
            }
            let uv_stride = src_w;
            let has_uv = p1.len() >= (src_h / 2).saturating_mul(uv_stride);
            for (dy, py) in (0..src_h).step_by(prev_step).enumerate() {
                let y_row = py * stride;
                let uv_row = (py / 2) * uv_stride;
                for (dx, px) in (0..src_w).step_by(prev_step).enumerate() {
                    let y_raw = i32::from(p0[y_row + px]);
                    let (cb, cr) = if has_uv {
                        let uv_idx = uv_row + (px & !1);
                        if uv_idx + 1 < p1.len() {
                            (i32::from(p1[uv_idx]) - 128, i32::from(p1[uv_idx + 1]) - 128)
                        } else {
                            (0, 0)
                        }
                    } else {
                        (0, 0)
                    };
                    let (r, g, b) = if full_range {
                        let r = y_raw + ((359 * cr) >> 8);
                        let g = y_raw - ((88 * cb + 183 * cr) >> 8);
                        let b = y_raw + ((454 * cb) >> 8);
                        (r, g, b)
                    } else {
                        let c = (y_raw - 16).max(0) * 298;
                        let r = (c + 409 * cr + 128) >> 8;
                        let g = (c - 100 * cb - 208 * cr + 128) >> 8;
                        let b = (c + 516 * cb + 128) >> 8;
                        (r, g, b)
                    };
                    let dst = (dy * prev_w + dx) * 4;
                    prev_rgba[dst] = r.clamp(0, 255) as u8;
                    prev_rgba[dst + 1] = g.clamp(0, 255) as u8;
                    prev_rgba[dst + 2] = b.clamp(0, 255) as u8;
                    prev_rgba[dst + 3] = 255;
                }
            }
            for (dy, py) in (0..src_h).step_by(luma_step).enumerate() {
                let y_row = py * stride;
                for (dx, px) in (0..src_w).step_by(luma_step).enumerate() {
                    luma[dy * luma_w + dx] = p0[y_row + px];
                }
            }
        }
        _ => return None,
    }

    let pixels = rune::Pixels::from_rgba(prev_w as u32, prev_h as u32, prev_rgba);
    Some((pixels, luma_w as u32, luma_h as u32, luma))
}

/// Decodes the first QR payload directly from a CPU-backed [`rune::VideoFrame`].
pub fn decode_qr_from_video_frame(frame: &rune::VideoFrame) -> Result<String, QrDecodeError> {
    let (_, w, h, luma) = video_frame_to_preview_and_luma(frame, 128).ok_or_else(|| {
        QrDecodeError::InvalidImage("camera frame has no readable CPU pixel planes".to_owned())
    })?;
    decode_qr_luma(w, h, &luma)?
        .into_iter()
        .next()
        .ok_or(QrDecodeError::NoQrFound)
}
