use serde::{Deserialize, Serialize};
use std::f32::consts::PI;

const SAMPLE_RATE: f32 = 16_000.0;
const FRAME_LEN: usize = 400; // 25 ms at 16 kHz
const FRAME_HOP: usize = 160; // 10 ms at 16 kHz
const FFT_SIZE: usize = 512;
const NUM_MEL_BINS: usize = 26;
const NUM_MFCC: usize = 13;
const FEAT_DIM: usize = NUM_MFCC * 2; // 13 MFCC + 13 Delta MFCC

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceTemplate {
    /// Flattened [num_frames * FEAT_DIM] L2-normalized per-frame MFCC+Delta vectors
    pub frames: Vec<Vec<f32>>,
    pub duration_ms: u32,
    pub rms_peak: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceMatchProfile {
    pub wake_word: String,
    pub templates: Vec<VoiceTemplate>,
    /// Auto-calibrated cosine DTW similarity threshold in [0.62, 0.88]
    pub recommended_threshold: f32,
    /// Mean pairwise similarity among the enrolled samples
    pub self_consistency: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EnrollmentSampleResult {
    pub accepted: bool,
    pub reason: String,
    pub duration_ms: u32,
    pub frame_count: usize,
    pub rms_peak: f32,
    pub template: Option<VoiceTemplate>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceMatchScore {
    pub matched: bool,
    pub best_similarity: f32,
    pub mean_similarity: f32,
    pub threshold_used: f32,
    pub active_duration_ms: u32,
    pub speech_rms: f32,
}

/// Extracts a clean voice template from a single enrollment recording (16 kHz PCM16).
/// Trims leading/trailing silence, verifies speech quality, and computes CMVN MFCC+Delta features.
pub fn extract_enrollment_sample(pcm16: &[i16]) -> EnrollmentSampleResult {
    if pcm16.len() < 3200 {
        return EnrollmentSampleResult {
            accepted: false,
            reason: "Grabación demasiado corta. Di 'Oye PEGO' con claridad.".into(),
            duration_ms: 0,
            frame_count: 0,
            rms_peak: 0.0,
            template: None,
        };
    }

    let float_pcm: Vec<f32> = pcm16.iter().map(|&s| s as f32 / 32768.0).collect();
    let (trimmed, peak_rms) = match trim_active_speech(&float_pcm) {
        Some(v) => v,
        None => {
            return EnrollmentSampleResult {
                accepted: false,
                reason: "No se detectó voz clara. Acércate un poco más al micrófono.".into(),
                duration_ms: 0,
                frame_count: 0,
                rms_peak: 0.0,
                template: None,
            };
        }
    };

    let duration_ms = ((trimmed.len() as f32 / SAMPLE_RATE) * 1000.0) as u32;
    if duration_ms < 280 {
        return EnrollmentSampleResult {
            accepted: false,
            reason: "Sonido demasiado breve. Di la frase completa (ej. 'Oye PEGO').".into(),
            duration_ms,
            frame_count: 0,
            rms_peak: peak_rms,
            template: None,
        };
    }
    if duration_ms > 2300 {
        return EnrollmentSampleResult {
            accepted: false,
            reason: "Demasiado ruido o frase muy larga. Intenta decir solo 'Oye PEGO'.".into(),
            duration_ms,
            frame_count: 0,
            rms_peak: peak_rms,
            template: None,
        };
    }

    let frames = compute_mfcc_delta_frames(&trimmed);
    if frames.len() < 18 {
        return EnrollmentSampleResult {
            accepted: false,
            reason: "Voz insuficiente para crear huella acústica. Intenta de nuevo.".into(),
            duration_ms,
            frame_count: frames.len(),
            rms_peak: peak_rms,
            template: None,
        };
    }

    let fc = frames.len();
    let template = VoiceTemplate {
        frames,
        duration_ms,
        rms_peak: round4(peak_rms),
    };

    EnrollmentSampleResult {
        accepted: true,
        reason: "Muestra grabada correctamente".into(),
        duration_ms,
        frame_count: fc,
        rms_peak: round4(peak_rms),
        template: Some(template),
    }
}

/// Builds a calibrated VoiceMatchProfile from 2..5 enrolled templates of the user's voice.
pub fn build_voice_profile(wake_word: &str, templates: Vec<VoiceTemplate>) -> Option<VoiceMatchProfile> {
    if templates.is_empty() {
        return None;
    }

    let mut pair_sims = Vec::new();
    for i in 0..templates.len() {
        for j in (i + 1)..templates.len() {
            pair_sims.push(dtw_cosine_similarity(&templates[i].frames, &templates[j].frames));
        }
    }

    let self_consistency = if pair_sims.is_empty() {
        0.82
    } else {
        pair_sims.iter().sum::<f32>() / pair_sims.len() as f32
    };

    // Calibrate threshold slightly below the user's own inter-sample consistency so
    // natural variations of YOUR voice pass reliably while ambient noise/other speakers fail.
    let recommended = (self_consistency - 0.085).clamp(0.66, 0.84);

    Some(VoiceMatchProfile {
        wake_word: wake_word.trim().to_string(),
        templates,
        recommended_threshold: round4(recommended),
        self_consistency: round4(self_consistency),
    })
}

/// Evaluates a live audio window (16 kHz PCM16, typically 1.5s–2.0s) against the user's
/// enrolled VoiceMatchProfile using MFCC+Delta features and Sakoe-Chiba banded DTW.
/// `sensitivity_offset`: -0.06 (strict) .. 0.0 (balanced) .. +0.06 (sensitive).
pub fn match_live_audio(
    pcm16: &[i16],
    profile: &VoiceMatchProfile,
    sensitivity_offset: f32,
) -> VoiceMatchScore {
    let effective_threshold = (profile.recommended_threshold - sensitivity_offset).clamp(0.58, 0.90);
    if pcm16.len() < 3200 || profile.templates.is_empty() {
        return VoiceMatchScore {
            matched: false,
            best_similarity: 0.0,
            mean_similarity: 0.0,
            threshold_used: round4(effective_threshold),
            active_duration_ms: 0,
            speech_rms: 0.0,
        };
    }

    let float_pcm: Vec<f32> = pcm16.iter().map(|&s| s as f32 / 32768.0).collect();

    // Fast energy + noise-floor gate: skip silent/flat background windows in <0.1ms
    let (trimmed, peak_rms) = match trim_active_speech(&float_pcm) {
        Some(v) => v,
        None => {
            return VoiceMatchScore {
                matched: false,
                best_similarity: 0.0,
                mean_similarity: 0.0,
                threshold_used: round4(effective_threshold),
                active_duration_ms: 0,
                speech_rms: 0.0,
            };
        }
    };

    let active_ms = ((trimmed.len() as f32 / SAMPLE_RATE) * 1000.0) as u32;
    let avg_template_ms = profile
        .templates
        .iter()
        .map(|t| t.duration_ms as f32)
        .sum::<f32>()
        / profile.templates.len() as f32;

    // Reject tiny knocks/claps or very long continuous music/chatter bursts
    let min_ms = (avg_template_ms * 0.50).max(240.0) as u32;
    let max_ms = (avg_template_ms * 1.85).min(2400.0) as u32;
    if active_ms < min_ms || active_ms > max_ms {
        return VoiceMatchScore {
            matched: false,
            best_similarity: 0.0,
            mean_similarity: 0.0,
            threshold_used: round4(effective_threshold),
            active_duration_ms: active_ms,
            speech_rms: round4(peak_rms),
        };
    }

    let live_frames = compute_mfcc_delta_frames(&trimmed);
    if live_frames.len() < 16 {
        return VoiceMatchScore {
            matched: false,
            best_similarity: 0.0,
            mean_similarity: 0.0,
            threshold_used: round4(effective_threshold),
            active_duration_ms: active_ms,
            speech_rms: round4(peak_rms),
        };
    }

    let mut best_sim = 0.0_f32;
    let mut sum_sim = 0.0_f32;
    for tpl in &profile.templates {
        let s = dtw_cosine_similarity(&live_frames, &tpl.frames);
        if s > best_sim {
            best_sim = s;
        }
        sum_sim += s;
    }
    let mean_sim = sum_sim / profile.templates.len() as f32;

    // Require BOTH best template >= threshold AND mean across all enrolled samples >= threshold - 0.055
    // so random ambient noise spikes that accidentally resemble 1 sample don't false-trigger.
    let matched = best_sim >= effective_threshold && mean_sim >= (effective_threshold - 0.055);

    VoiceMatchScore {
        matched,
        best_similarity: round4(best_sim),
        mean_similarity: round4(mean_sim),
        threshold_used: round4(effective_threshold),
        active_duration_ms: active_ms,
        speech_rms: round4(peak_rms),
    }
}

/// Finds the strongest contiguous speech island in the buffer and trims silence around it.
fn trim_active_speech(pcm: &[f32]) -> Option<(&[f32], f32)> {
    let hop = 160usize; // 10ms
    let win = 320usize; // 20ms
    if pcm.len() < win {
        return None;
    }

    let num_frames = (pcm.len() - win) / hop + 1;
    let mut energies = Vec::with_capacity(num_frames);
    let mut peak_rms = 0.0_f32;

    for f in 0..num_frames {
        let start = f * hop;
        let slice = &pcm[start..start + win];
        let mut sum_sq = 0.0_f32;
        for &s in slice {
            sum_sq += s * s;
        }
        let rms = (sum_sq / win as f32).sqrt();
        if rms > peak_rms {
            peak_rms = rms;
        }
        energies.push(rms);
    }

    // Require meaningful voice energy (ignore dead silence / quiet room hum)
    if peak_rms < 0.015 {
        return None;
    }

    // Estimate ambient noise floor from the quietest 25% of frames
    let mut sorted = energies.clone();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let noise_floor = sorted[sorted.len() / 4];

    // If audio is completely flat constant noise/loud music with no speech envelope modulation, reject
    if peak_rms < noise_floor * 1.45 && noise_floor > 0.02 {
        return None;
    }

    let thresh = (noise_floor * 1.8).max(peak_rms * 0.22).max(0.010);

    let first_active = energies.iter().position(|&e| e >= thresh)?;
    let last_active = energies.iter().rposition(|&e| e >= thresh)?;
    if last_active <= first_active + 10 {
        return None;
    }

    // Keep 40ms padding on each side to preserve initial plosives ("P", "G")
    let pad = 4usize;
    let start_frame = first_active.saturating_sub(pad);
    let end_frame = (last_active + pad).min(num_frames - 1);

    let start_sample = start_frame * hop;
    let end_sample = (end_frame * hop + win).min(pcm.len());
    Some((&pcm[start_sample..end_sample], peak_rms))
}

/// Computes per-frame 26-dim (13 MFCC + 13 Delta MFCC) with Cepstral Mean & Variance Normalization
/// and L2 unit-normalization per frame.
fn compute_mfcc_delta_frames(pcm: &[f32]) -> Vec<Vec<f32>> {
    if pcm.len() < FRAME_LEN {
        return Vec::new();
    }

    // 1. Pre-emphasis filter (boosts consonants like P, G, Y)
    let mut pre = Vec::with_capacity(pcm.len());
    pre.push(pcm[0]);
    for i in 1..pcm.len() {
        pre.push(pcm[i] - 0.97 * pcm[i - 1]);
    }

    let hamming: Vec<f32> = (0..FRAME_LEN)
        .map(|n| 0.54 - 0.46 * (2.0 * PI * n as f32 / (FRAME_LEN - 1) as f32).cos())
        .collect();

    let mel_filters = build_mel_filterbank();
    let dct_matrix = build_dct_matrix();

    let num_frames = (pre.len() - FRAME_LEN) / FRAME_HOP + 1;
    let mut mfccs: Vec<[f32; NUM_MFCC]> = Vec::with_capacity(num_frames);

    let mut re = vec![0.0_f32; FFT_SIZE];
    let mut im = vec![0.0_f32; FFT_SIZE];

    for f in 0..num_frames {
        let offset = f * FRAME_HOP;
        for i in 0..FRAME_LEN {
            re[i] = pre[offset + i] * hamming[i];
            im[i] = 0.0;
        }
        for i in FRAME_LEN..FFT_SIZE {
            re[i] = 0.0;
            im[i] = 0.0;
        }

        fft_radix2(&mut re, &mut im);

        // Power spectrum (bins 0..=FFT_SIZE/2)
        let mut power = [0.0_f32; FFT_SIZE / 2 + 1];
        for k in 0..=FFT_SIZE / 2 {
            power[k] = (re[k] * re[k] + im[k] * im[k]) / FFT_SIZE as f32;
        }

        // Mel energies -> log
        let mut log_mel = [0.0_f32; NUM_MEL_BINS];
        for m in 0..NUM_MEL_BINS {
            let mut sum = 0.0_f32;
            for &(bin, weight) in &mel_filters[m] {
                sum += power[bin] * weight;
            }
            log_mel[m] = (sum.max(1e-10)).ln();
        }

        // DCT-II -> 13 MFCCs (skip c0 energy? Keep c1..c13 for pitch/formant invariance to volume!)
        let mut c = [0.0_f32; NUM_MFCC];
        for k in 0..NUM_MFCC {
            let mut acc = 0.0_f32;
            for m in 0..NUM_MEL_BINS {
                acc += log_mel[m] * dct_matrix[k][m];
            }
            c[k] = acc;
        }
        mfccs.push(c);
    }

    if mfccs.len() < 4 {
        return Vec::new();
    }

    // Subsample by 2x if very long (>90 frames) so DTW stays <2ms on mobile CPU
    let step = if mfccs.len() > 95 { 2 } else { 1 };
    let sampled: Vec<[f32; NUM_MFCC]> = mfccs.into_iter().step_by(step).collect();
    let n = sampled.len();

    // 2. Delta MFCCs (captures syllable transitions "O-ye Pe-go"!)
    let mut full = vec![vec![0.0_f32; FEAT_DIM]; n];
    for t in 0..n {
        let prev = sampled[t.saturating_sub(1)];
        let next = sampled[(t + 1).min(n - 1)];
        for k in 0..NUM_MFCC {
            full[t][k] = sampled[t][k];
            full[t][NUM_MFCC + k] = 0.5 * (next[k] - prev[k]);
        }
    }

    // 3. Cepstral Mean & Variance Normalization (CMVN) across utterance
    for d in 0..FEAT_DIM {
        let mean = full.iter().map(|v| v[d]).sum::<f32>() / n as f32;
        let var = full.iter().map(|v| (v[d] - mean).powi(2)).sum::<f32>() / n as f32;
        let std = var.sqrt().max(1e-5);
        for v in &mut full {
            v[d] = (v[d] - mean) / std;
        }
    }

    // 4. L2 normalize each frame for fast dot-product cosine similarity
    for v in &mut full {
        let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt().max(1e-6);
        for x in v.iter_mut() {
            *x /= norm;
        }
    }

    full
}

/// Sakoe-Chiba banded DTW using cosine distance `(1 - dot(a, b))`, returning similarity in [0, 1].
pub fn dtw_cosine_similarity(a: &[Vec<f32>], b: &[Vec<f32>]) -> f32 {
    let m = a.len();
    let n = b.len();
    if m == 0 || n == 0 {
        return 0.0;
    }

    let band = ((m.max(n) as f32 * 0.28) as usize).max(m.abs_diff(n) + 4);
    let inf = 1e9_f32;

    let mut prev = vec![inf; n + 1];
    let mut curr = vec![inf; n + 1];
    prev[0] = 0.0;

    for i in 1..=m {
        curr.fill(inf);
        let center = (i * n) / m;
        let j_start = center.saturating_sub(band).max(1);
        let j_end = (center + band).min(n);

        for j in j_start..=j_end {
            let dot: f32 = a[i - 1]
                .iter()
                .zip(b[j - 1].iter())
                .map(|(x, y)| x * y)
                .sum();
            let cost = (1.0 - dot).clamp(0.0, 2.0);
            let best_prev = prev[j].min(curr[j - 1]).min(prev[j - 1]);
            curr[j] = cost + best_prev;
        }
        std::mem::swap(&mut prev, &mut curr);
    }

    let total_cost = prev[n];
    if !total_cost.is_finite() || total_cost >= inf * 0.5 {
        return 0.0;
    }
    // Average per-step cost normalized by path length (m + n)/2 -> map to [0, 1] similarity
    let avg_cost = total_cost / ((m + n) as f32 * 0.5);
    (1.0 - (avg_cost * 0.5)).clamp(0.0, 1.0)
}

fn hz_to_mel(hz: f32) -> f32 {
    2595.0 * (1.0 + hz / 700.0).log10()
}

fn mel_to_hz(mel: f32) -> f32 {
    700.0 * (10.0_f32.powf(mel / 2595.0) - 1.0)
}

fn build_mel_filterbank() -> Vec<Vec<(usize, f32)>> {
    let low_mel = hz_to_mel(80.0);
    let high_mel = hz_to_mel(7600.0);
    let mut mel_points = Vec::with_capacity(NUM_MEL_BINS + 2);
    for i in 0..(NUM_MEL_BINS + 2) {
        let mel = low_mel + (high_mel - low_mel) * (i as f32 / (NUM_MEL_BINS + 1) as f32);
        let hz = mel_to_hz(mel);
        let bin = ((FFT_SIZE + 1) as f32 * hz / SAMPLE_RATE).floor() as usize;
        mel_points.push(bin.min(FFT_SIZE / 2));
    }

    let mut bank = Vec::with_capacity(NUM_MEL_BINS);
    for m in 1..=NUM_MEL_BINS {
        let left = mel_points[m - 1];
        let center = mel_points[m];
        let right = mel_points[m + 1];
        let mut weights = Vec::new();
        if center > left {
            for k in left..center {
                weights.push((k, (k - left) as f32 / (center - left) as f32));
            }
        }
        if right > center {
            for k in center..=right {
                weights.push((k, (right - k) as f32 / (right - center) as f32));
            }
        }
        bank.push(weights);
    }
    bank
}

fn build_dct_matrix() -> Vec<Vec<f32>> {
    // Use coefficients k = 1..=NUM_MFCC (skipping k=0 pure energy for gain invariance!)
    let mut mat = Vec::with_capacity(NUM_MFCC);
    for idx in 0..NUM_MFCC {
        let k = (idx + 1) as f32;
        let row: Vec<f32> = (0..NUM_MEL_BINS)
            .map(|m| (PI * k * (m as f32 + 0.5) / NUM_MEL_BINS as f32).cos())
            .collect();
        mat.push(row);
    }
    mat
}

/// In-place Radix-2 Cooley-Tukey FFT (FFT_SIZE must be a power of 2).
fn fft_radix2(re: &mut [f32], im: &mut [f32]) {
    let n = re.len();
    let mut j = 0usize;
    for i in 1..n {
        let mut bit = n >> 1;
        while (j & bit) != 0 {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if i < j {
            re.swap(i, j);
            im.swap(i, j);
        }
    }

    let mut len = 2usize;
    while len <= n {
        let half = len / 2;
        let ang = -2.0 * PI / len as f32;
        let wlen_re = ang.cos();
        let wlen_im = ang.sin();
        let mut i = 0usize;
        while i < n {
            let mut w_re = 1.0_f32;
            let mut w_im = 0.0_f32;
            for k in 0..half {
                let u_re = re[i + k];
                let u_im = im[i + k];
                let v_re = re[i + k + half] * w_re - im[i + k + half] * w_im;
                let v_im = re[i + k + half] * w_im + im[i + k + half] * w_re;
                re[i + k] = u_re + v_re;
                im[i + k] = u_im + v_im;
                re[i + k + half] = u_re - v_re;
                im[i + k + half] = u_im - v_im;
                let next_re = w_re * wlen_re - w_im * wlen_im;
                let next_im = w_re * wlen_im + w_im * wlen_re;
                w_re = next_re;
                w_im = next_im;
            }
            i += len;
        }
        len <<= 1;
    }
}

fn round4(v: f32) -> f32 {
    (v * 10000.0).round() / 10000.0
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synth_phrase(freqs: &[(f32, usize)], amp: f32) -> Vec<i16> {
        let mut out = vec![0i16; 1600]; // 100ms leading silence
        for &(base_f, dur_samples) in freqs {
            for i in 0..dur_samples {
                let t = i as f32 / SAMPLE_RATE;
                // Rich harmonic vowel-like wave (fundamental + 2 formants)
                let env = (PI * i as f32 / dur_samples as f32).sin().powf(0.4);
                let sig = 0.55 * (2.0 * PI * base_f * t).sin()
                    + 0.30 * (2.0 * PI * (base_f * 2.7) * t).sin()
                    + 0.15 * (2.0 * PI * (base_f * 5.1) * t).sin();
                out.push((sig * env * amp * 26000.0).clamp(-32767.0, 32767.0) as i16);
            }
        }
        out.extend(vec![0i16; 1600]); // trailing silence
        out
    }

    #[test]
    fn voice_match_accepts_same_phrase_and_rejects_different_phrase() {
        // Simulate 3 user enrollments of a 4-syllable wake word ("O-ye Pe-go")
        let s1 = synth_phrase(&[(260.0, 2400), (420.0, 2200), (310.0, 2400), (210.0, 2600)], 0.85);
        let s2 = synth_phrase(&[(265.0, 2500), (415.0, 2300), (305.0, 2300), (215.0, 2500)], 0.70);
        let s3 = synth_phrase(&[(255.0, 2300), (425.0, 2100), (315.0, 2500), (205.0, 2700)], 0.90);

        let e1 = extract_enrollment_sample(&s1);
        let e2 = extract_enrollment_sample(&s2);
        let e3 = extract_enrollment_sample(&s3);
        assert!(e1.accepted && e2.accepted && e3.accepted);

        let profile = build_voice_profile(
            "Oye PEGO",
            vec![e1.template.unwrap(), e2.template.unwrap(), e3.template.unwrap()],
        )
        .unwrap();

        // Similar spoken utterance (slightly faster & quieter) -> MUST MATCH!
        let live_same = synth_phrase(&[(262.0, 2200), (418.0, 2100), (308.0, 2250), (212.0, 2400)], 0.55);
        let hit = match_live_audio(&live_same, &profile, 0.0);
        assert!(hit.matched, "Expected match, got {:?}", hit);
        assert!(hit.best_similarity >= 0.80);

        // Completely different acoustic contour -> MUST NOT MATCH!
        let live_other = synth_phrase(&[(780.0, 2600), (190.0, 2200), (920.0, 2500), (650.0, 2200)], 0.80);
        let miss = match_live_audio(&live_other, &profile, 0.0);
        assert!(!miss.matched, "Expected rejection, got {:?}", miss);
        assert!(miss.best_similarity < hit.best_similarity - 0.12);
    }
}
