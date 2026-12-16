use crate::CoverQualityResult;
use image::imageops::FilterType;
use image::{DynamicImage, GenericImageView, ImageFormat};
use std::io::Cursor;
use std::path::Path;

pub const MIN_ACCEPTABLE_PSNR_DB: f64 = 20.0;
const EVAL_SIZE: u32 = 256;
const DOWNSAMPLED_SIZE: u32 = 128;

/// Standard Peak Signal-to-Noise Ratio (dB) between two same-sized ARGB pixel buffers.
pub fn compute_psnr(reference_pixels: &[i32], test_pixels: &[i32]) -> Result<f64, String> {
    if reference_pixels.len() != test_pixels.len() {
        return Err("Pixel arrays must have equal length".to_string());
    }
    if reference_pixels.is_empty() {
        return Ok(0.0);
    }

    let mut sum_sq_error = 0.0_f64;
    for (&p1, &p2) in reference_pixels.iter().zip(test_pixels.iter()) {
        let dr = (((p1 >> 16) & 0xFF) - ((p2 >> 16) & 0xFF)) as f64;
        let dg = (((p1 >> 8) & 0xFF) - ((p2 >> 8) & 0xFF)) as f64;
        let db = ((p1 & 0xFF) - (p2 & 0xFF)) as f64;
        sum_sq_error += dr * dr + dg * dg + db * db;
    }

    let mse = sum_sq_error / (3.0 * reference_pixels.len() as f64);
    if mse <= 1e-6 {
        return Ok(60.0);
    }
    Ok(10.0 * ((255.0 * 255.0) / mse).log10())
}

fn image_to_argb(img: &DynamicImage) -> Vec<i32> {
    let rgb = img.to_rgb8();
    rgb.pixels()
        .map(|p| {
            let r = p[0] as i32;
            let g = p[1] as i32;
            let b = p[2] as i32;
            (0xFF << 24) | (r << 16) | (g << 8) | b
        })
        .collect()
}

pub fn evaluate_image(img: &DynamicImage, min_psnr_db: f64) -> CoverQualityResult {
    let (width, height) = img.dimensions();
    let min_dim = width.min(height);

    let eval_img = img.resize_exact(EVAL_SIZE, EVAL_SIZE, FilterType::Triangle);
    let down_img = eval_img.resize_exact(DOWNSAMPLED_SIZE, DOWNSAMPLED_SIZE, FilterType::Triangle);
    let reconstructed = down_img.resize_exact(EVAL_SIZE, EVAL_SIZE, FilterType::Triangle);

    let eval_pixels = image_to_argb(&eval_img);
    let recon_pixels = image_to_argb(&reconstructed);

    let raw_psnr = compute_psnr(&eval_pixels, &recon_pixels).unwrap_or(0.0);
    let resolution_penalty = if min_dim < 300 {
        (300 - min_dim) as f64 / 15.0
    } else {
        0.0
    };
    let effective_psnr = (raw_psnr - resolution_penalty).max(0.0);

    CoverQualityResult {
        psnr_db: effective_psnr,
        width,
        height,
        is_acceptable: effective_psnr >= min_psnr_db && min_dim >= 200,
    }
}

pub fn evaluate_file(path: &Path, min_psnr_db: f64) -> Option<CoverQualityResult> {
    let bytes = std::fs::read(path).ok()?;
    if bytes.is_empty() {
        return None;
    }
    let img = image::load_from_memory(&bytes).ok()?;
    Some(evaluate_image(&img, min_psnr_db))
}

/// Normalizes an image file (JPEG, PNG, or WebP) into JPEG or PNG bytes for universal MP4 covr compatibility.
pub fn normalize_cover_bytes(path: &Path) -> Option<(Vec<u8>, &'static str)> {
    let raw = std::fs::read(path).ok()?;
    if raw.is_empty() {
        return None;
    }
    match image::guess_format(&raw).ok() {
        Some(ImageFormat::Jpeg) => Some((raw, "image/jpeg")),
        Some(ImageFormat::Png) => Some((raw, "image/png")),
        _ => {
            let img = image::load_from_memory(&raw).ok()?;
            let mut out = Cursor::new(Vec::new());
            img.to_rgb8().write_to(&mut out, ImageFormat::Jpeg).ok()?;
            Some((out.into_inner(), "image/jpeg"))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{Rgb, RgbImage};

    #[test]
    fn psnr_identical_and_noisy() {
        let a = vec![0xFF102030_u32 as i32; 64];
        let b = a.clone();
        assert_eq!(compute_psnr(&a, &b).unwrap(), 60.0);

        let c = vec![0xFF8090A0_u32 as i32; 64];
        let psnr = compute_psnr(&a, &c).unwrap();
        assert!(psnr > 5.0 && psnr < 20.0);
    }

    #[test]
    fn evaluates_high_res_smooth_cover_as_acceptable() {
        let img = RgbImage::from_fn(600, 600, |x, y| {
            Rgb([(x / 3) as u8, (y / 3) as u8, 128])
        });
        let result = evaluate_image(&DynamicImage::ImageRgb8(img), MIN_ACCEPTABLE_PSNR_DB);
        assert!(result.is_acceptable);
        assert!(result.psnr_db >= 20.0);
        assert_eq!(result.width, 600);
        assert_eq!(result.height, 600);
    }

    #[test]
    fn rejects_tiny_image() {
        let img = RgbImage::from_fn(80, 80, |_, _| Rgb([100, 120, 140]));
        let result = evaluate_image(&DynamicImage::ImageRgb8(img), MIN_ACCEPTABLE_PSNR_DB);
        assert!(!result.is_acceptable);
    }
}
