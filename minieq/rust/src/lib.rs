//! eqfit — fits a Poweramp parametric EQ preset onto the Android
//! DynamicsProcessing effect (VARIANT_FAVOR_FREQUENCY_RESOLUTION).
//!
//! AOSP's frequency-variant EQ multiplies FFT bins by a per-band linear gain:
//!   binStop = round(cutoffHz * fftSize / sampleRate)
//!   bins [prevStop+1 .. binStop] get factor 10^(gainDb/20) * inputGainFactor
//! So the realized magnitude response is a piecewise-constant "staircase".
//! We compute the exact target response of the Poweramp biquad cascade and
//! segment the FFT bins into <= max_bands contiguous groups, choosing each
//! group's gain as the weighted mean of the target (dB) inside it. Greedy
//! splitting by largest weighted SSE gives a near-optimal staircase.
//!
//! Poweramp preset band types (verified against exported presets):
//!   0 = Low Shelf, 1 = High Shelf, 2 = Peaking.
//! `preamp` is mapped to DynamicsProcessing input gain.

use serde::Deserialize;

pub const TYPE_LOW_SHELF: i32 = 0;
pub const TYPE_HIGH_SHELF: i32 = 1;
pub const TYPE_PEAKING: i32 = 2;

#[derive(Debug, Deserialize)]
pub struct Preset {
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub preamp: f64,
    #[serde(default)]
    pub parametric: bool,
    #[serde(default)]
    pub bands: Vec<PresetBand>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PresetBand {
    #[serde(rename = "type")]
    pub kind: i32,
    #[serde(default)]
    pub channels: i32,
    pub frequency: f64,
    #[serde(default = "default_q")]
    pub q: f64,
    #[serde(default)]
    pub gain: f64,
}

fn default_q() -> f64 {
    1.0
}

/// Psycho-acoustic bass shaping, appended to the active preset when enabled.
///
/// DynamicsProcessing cannot run a dynamic harmonic exciter, so we
/// approximate the "perceived bass" trick with a static EQ shape.
/// Peaking filters are used for the boost so the sub region stays untouched
/// (a low shelf would re-amplify the rumble we cut below):
///   * +110 Hz peak       — body/weight of the bass fundamentals,
///   * +220 Hz peak       — 2nd-harmonic region: small speakers render the
///                          "missing fundamental" from its harmonics,
///   * +340 Hz peak       — 3rd-harmonic region,
///   * −45 Hz low shelf   — sub-rumble cut: removes the hand-felt vibration
///                          and frees limiter headroom.
/// `strength` in 0..1 scales every gain (dB) linearly.
pub fn psycho_bass_bands(strength: f64) -> Vec<PresetBand> {
    let s = strength.clamp(0.0, 1.0);
    if s <= 0.0 {
        return Vec::new();
    }
    vec![
        PresetBand { kind: TYPE_PEAKING,   channels: 0, frequency: 110.0, q: 0.8,   gain: 2.0 * s },
        PresetBand { kind: TYPE_PEAKING,   channels: 0, frequency: 220.0, q: 1.0,   gain: 2.5 * s },
        PresetBand { kind: TYPE_PEAKING,   channels: 0, frequency: 340.0, q: 1.2,   gain: 1.8 * s },
        PresetBand { kind: TYPE_LOW_SHELF, channels: 0, frequency: 45.0,  q: 0.707, gain: -3.0 * s },
    ]
}

/// RBJ biquad, coefficients normalized by a0.
#[derive(Clone, Copy, Debug)]
pub struct Biquad {
    pub b0: f64,
    pub b1: f64,
    pub b2: f64,
    pub a1: f64,
    pub a2: f64,
}

impl Biquad {
    pub fn new(kind: i32, f0: f64, q: f64, gain_db: f64, fs: f64) -> Option<Biquad> {
        if !(f0 > 0.0 && f0 < fs * 0.5) || !(q > 0.0) || !gain_db.is_finite() {
            return None;
        }
        let w0 = 2.0 * std::f64::consts::PI * f0 / fs;
        let (sn, cs) = (w0.sin(), w0.cos());
        let alpha = sn / (2.0 * q);
        let a = 10.0_f64.powf(gain_db / 40.0); // sqrt of linear gain
        let (b0, b1, b2, a0, a1, a2) = match kind {
            TYPE_PEAKING => (
                1.0 + alpha * a,
                -2.0 * cs,
                1.0 - alpha * a,
                1.0 + alpha / a,
                -2.0 * cs,
                1.0 - alpha / a,
            ),
            TYPE_LOW_SHELF => {
                let sa = 2.0 * a.sqrt() * alpha;
                (
                    a * ((a + 1.0) - (a - 1.0) * cs + sa),
                    2.0 * a * ((a - 1.0) - (a + 1.0) * cs),
                    a * ((a + 1.0) - (a - 1.0) * cs - sa),
                    (a + 1.0) + (a - 1.0) * cs + sa,
                    -2.0 * ((a - 1.0) + (a + 1.0) * cs),
                    (a + 1.0) + (a - 1.0) * cs - sa,
                )
            }
            TYPE_HIGH_SHELF => {
                let sa = 2.0 * a.sqrt() * alpha;
                (
                    a * ((a + 1.0) + (a - 1.0) * cs + sa),
                    -2.0 * a * ((a - 1.0) + (a + 1.0) * cs),
                    a * ((a + 1.0) + (a - 1.0) * cs - sa),
                    (a + 1.0) - (a - 1.0) * cs + sa,
                    2.0 * ((a - 1.0) - (a + 1.0) * cs),
                    (a + 1.0) - (a - 1.0) * cs - sa,
                )
            }
            _ => return None,
        };
        Some(Biquad {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
        })
    }

    /// Magnitude response in dB at frequency f (Hz).
    pub fn mag_db(&self, f: f64, fs: f64) -> f64 {
        let w = 2.0 * std::f64::consts::PI * f / fs;
        let (s1, c1) = (w.sin(), w.cos());
        let (s2, c2) = ((2.0 * w).sin(), (2.0 * w).cos());
        let nr = self.b0 + self.b1 * c1 + self.b2 * c2;
        let ni = -(self.b1 * s1 + self.b2 * s2);
        let dr = 1.0 + self.a1 * c1 + self.a2 * c2;
        let di = -(self.a1 * s1 + self.a2 * s2);
        let mag2 = (nr * nr + ni * ni) / (dr * dr + di * di);
        10.0 * mag2.max(1e-30).log10()
    }
}

/// Exact target magnitude (dB, incl. preamp) at every FFT bin center.
pub fn target_curve(preset: &Preset, fs: f64, fft: usize) -> (Vec<f64>, Vec<Biquad>, Vec<String>) {
    let mut warnings = Vec::new();
    let mut filters = Vec::new();
    for b in &preset.bands {
        if b.gain.abs() < 0.005 {
            continue; // inactive band
        }
        match Biquad::new(b.kind, b.frequency, b.q, b.gain, fs) {
            Some(f) => filters.push(f),
            None => warnings.push(format!(
                "band type {} @ {} Hz unsupported/skipped",
                b.kind, b.frequency
            )),
        }
    }
    let half = fft / 2 + 1;
    let mut curve = Vec::with_capacity(half);
    for k in 0..half {
        let f = k as f64 * fs / fft as f64;
        let mut db = preset.preamp;
        for fl in &filters {
            db += fl.mag_db(f, fs);
        }
        curve.push(db.clamp(-80.0, 60.0));
    }
    (curve, filters, warnings)
}

#[derive(Debug, Clone)]
pub struct FitBand {
    pub cutoff_hz: f64,
    pub gain_db: f64,
}

#[derive(Debug)]
pub struct Fit {
    pub input_gain_db: f64,
    pub bands: Vec<FitBand>,
    pub fft_size: usize,
    pub sample_rate: f64,
    pub bin_width_hz: f64,
    pub max_error_db: f64,
    pub rms_error_db: f64,
    pub warnings: Vec<String>,
    pub target_db: Vec<f64>,
    pub realized_db: Vec<f64>,
}

fn weight(f: f64) -> f64 {
    // Audible-band emphasis: full weight 45 Hz .. 15 kHz, tapered outside.
    let lo = ((f - 20.0) / 25.0).clamp(0.02, 1.0);
    let hi = ((20000.0 - f) / 5000.0).clamp(0.02, 1.0);
    lo * hi
}

/// Fit the preset onto <= max_bands DynamicsProcessing EQ bands.
pub fn fit(preset: &Preset, fs: f64, fft: usize, max_bands: usize) -> Fit {
    let fft = fft.max(8);
    let max_bands = max_bands.max(1);
    let (target, _filters, warnings) = target_curve(preset, fs, fft);
    let half = target.len();
    let binw = fs / fft as f64;
    let preamp = preset.preamp.clamp(-40.0, 40.0);

    // Band gains exclude the global input gain.
    let xs: Vec<f64> = target.iter().map(|t| t - preamp).collect();
    let ws: Vec<f64> = (0..half).map(|k| weight(k as f64 * binw)).collect();

    // Prefix sums for O(1) weighted mean / SSE of any bin range.
    let mut pw = vec![0.0; half + 1];
    let mut pwx = vec![0.0; half + 1];
    let mut pwxx = vec![0.0; half + 1];
    for k in 0..half {
        pw[k + 1] = pw[k] + ws[k];
        pwx[k + 1] = pwx[k] + ws[k] * xs[k];
        pwxx[k + 1] = pwxx[k] + ws[k] * xs[k] * xs[k];
    }
    let mean = |a: usize, b: usize| -> f64 {
        let w = pw[b + 1] - pw[a];
        if w <= 0.0 { 0.0 } else { (pwx[b + 1] - pwx[a]) / w }
    };
    let sse = |a: usize, b: usize| -> f64 {
        let w = pw[b + 1] - pw[a];
        if w <= 0.0 { return 0.0; }
        let sx = pwx[b + 1] - pwx[a];
        let sxx = pwxx[b + 1] - pwxx[a];
        (sxx - sx * sx / w).max(0.0)
    };

    // Greedy adaptive segmentation.
    let mut segs: Vec<(usize, usize)> = vec![(0, half - 1)];
    let mut blocked = vec![false; 1]; // per-segment "cannot improve by splitting"
    while segs.len() < max_bands {
        // pick splittable segment with largest SSE
        let mut pick: Option<usize> = None;
        let mut best = 0.0;
        for (i, &(a, b)) in segs.iter().enumerate() {
            if blocked[i] || b - a < 1 { continue; }
            let c = sse(a, b);
            if c > best { best = c; pick = Some(i); }
        }
        let i = match pick { Some(i) => i, None => break };
        let (a, b) = segs[i];
        // best split point
        let mut bs = a + 1;
        let mut bc = f64::INFINITY;
        for s in (a + 1)..=b {
            let c = sse(a, s - 1) + sse(s, b);
            if c < bc { bc = c; bs = s; }
        }
        if bc >= best - 1e-9 {
            blocked[i] = true;
            continue;
        }
        segs[i] = (a, bs - 1);
        segs.insert(i + 1, (bs, b));
        blocked.insert(i + 1, false);
        // early exit when staircase is already accurate enough
        let mut maxerr = 0.0_f64;
        for &(sa, sb) in &segs {
            let m = mean(sa, sb);
            for k in sa..=sb {
                let e = (xs[k] - m).abs();
                if e > maxerr { maxerr = e; }
            }
        }
        if maxerr < 0.25 { break; }
    }

    let mut bands = Vec::with_capacity(segs.len());
    let mut realized = vec![0.0; half];
    let mut max_error = 0.0_f64;
    let mut werr = 0.0_f64;
    for &(a, b) in &segs {
        let m = mean(a, b).clamp(-60.0, 60.0);
        // cutoff such that round(cutoff * fft / fs) == b
        let cutoff = (b as f64 * binw).max(0.01);
        bands.push(FitBand { cutoff_hz: cutoff, gain_db: m });
        for k in a..=b {
            realized[k] = m + preamp;
            let e = xs[k] - m;
            max_error = max_error.max(e.abs());
            werr += ws[k] * e * e;
        }
    }
    let rms = (werr / pw[half]).sqrt();

    Fit {
        input_gain_db: preamp,
        bands,
        fft_size: fft,
        sample_rate: fs,
        bin_width_hz: binw,
        max_error_db: max_error,
        rms_error_db: rms,
        warnings,
        target_db: target,
        realized_db: realized,
    }
}

/// Full JSON report (used by the app and by the host-side fitreport tool).
/// `psy_strength` (0..1) adds the psycho-acoustic bass shape on top of the preset.
pub fn fit_json(preset_json: &str, fs: f64, fft: usize, max_bands: usize, with_curves: bool,
                psy_strength: f64) -> String {
    let mut preset: Preset = match serde_json::from_str(preset_json) {
        Ok(p) => p,
        Err(e) => return serde_json::json!({ "error": format!("preset parse: {e}") }).to_string(),
    };
    let psycho = psycho_bass_bands(psy_strength);
    if !psycho.is_empty() {
        preset.bands.extend(psycho);
    }
    let f = fit(&preset, fs, fft, max_bands);
    let bands: Vec<_> = f.bands.iter().map(|b| serde_json::json!({
        "cutoff_hz": b.cutoff_hz, "gain_db": b.gain_db
    })).collect();
    let mut out = serde_json::json!({
        "preset_name": preset.name,
        "input_gain_db": f.input_gain_db,
        "band_count": f.bands.len(),
        "bands": bands,
        "fft_size": f.fft_size,
        "sample_rate": f.sample_rate,
        "bin_width_hz": f.bin_width_hz,
        "max_error_db": f.max_error_db,
        "rms_error_db": f.rms_error_db,
        "psycho_bass": psy_strength.clamp(0.0, 1.0),
        "warnings": f.warnings,
        "limiter": {
            "link_group": 0, "attack_ms": 2.0, "release_ms": 120.0,
            "ratio": 12.0, "threshold_db": -1.5, "post_gain_db": 0.0
        }
    });
    if with_curves {
        let freqs: Vec<f64> = (0..f.target_db.len()).map(|k| k as f64 * f.bin_width_hz).collect();
        out["freqs"] = serde_json::json!(freqs);
        out["target_db"] = serde_json::json!(f.target_db);
        out["realized_db"] = serde_json::json!(f.realized_db);
    }
    out.to_string()
}

// ---------------- JNI ----------------
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jfloat, jint, jstring};
use jni::JNIEnv;

#[no_mangle]
pub extern "system" fn Java_dev_eqmini_Native_fit(
    mut env: JNIEnv,
    _class: JClass,
    preset_json: JString,
    sample_rate: jfloat,
    fft_size: jint,
    max_bands: jint,
    with_curves: jboolean,
    psycho_strength: jfloat,
) -> jstring {
    let s: String = match env.get_string(&preset_json) {
        Ok(s) => s.into(),
        Err(_) => return env.new_string(r#"{"error":"jni string"}"#).unwrap().into_raw(),
    };
    let out = fit_json(
        &s,
        sample_rate as f64,
        fft_size.max(8) as usize,
        max_bands.max(1) as usize,
        with_curves != 0,
        psycho_strength as f64,
    );
    match env.new_string(out) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const PRESET: &str = include_str!("../../app/assets/preset.json");

    #[test]
    fn fit_user_preset_accurate() {
        let p: Preset = serde_json::from_str(PRESET).unwrap();
        let f = fit(&p, 48000.0, 8192, 96);
        assert!(f.bands.len() <= 96);
        assert!(f.max_error_db < 1.0, "max err {}", f.max_error_db);
        assert!(f.rms_error_db < 0.5, "rms err {}", f.rms_error_db);
        let last = f.bands.last().unwrap();
        assert!((last.cutoff_hz - 24000.0).abs() < 1.0);
        // gains must be finite and sane
        for b in &f.bands {
            assert!(b.gain_db.is_finite() && b.gain_db.abs() <= 60.0);
        }
    }

    #[test]
    fn peaking_center_gain() {
        let bq = Biquad::new(TYPE_PEAKING, 1000.0, 1.0, 12.0, 48000.0).unwrap();
        assert!((bq.mag_db(1000.0, 48000.0) - 12.0).abs() < 0.05);
        assert!(bq.mag_db(100.0, 48000.0).abs() < 0.2);
        assert!(bq.mag_db(10000.0, 48000.0).abs() < 0.2);
    }

    #[test]
    fn shelf_asymptotes() {
        let ls = Biquad::new(TYPE_LOW_SHELF, 100.0, 0.707, 10.0, 48000.0).unwrap();
        assert!((ls.mag_db(20.0, 48000.0) - 10.0).abs() < 0.6);
        assert!(ls.mag_db(2000.0, 48000.0).abs() < 0.3);
        let hs = Biquad::new(TYPE_HIGH_SHELF, 2000.0, 0.707, -15.0, 48000.0).unwrap();
        assert!((hs.mag_db(10000.0, 48000.0) + 15.0).abs() < 0.6);
        assert!(hs.mag_db(100.0, 48000.0).abs() < 0.3);
    }

    #[test]
    fn flat_preset_gives_flat_fit() {
        let p = Preset { name: "flat".into(), preamp: 0.0, parametric: true, bands: vec![] };
        let f = fit(&p, 48000.0, 4096, 64);
        assert!(f.max_error_db < 1e-6);
        assert!(f.bands.iter().all(|b| b.gain_db.abs() < 1e-6));
    }

    #[test]
    fn psycho_bass_scales_linearly() {
        assert!(psycho_bass_bands(0.0).is_empty());
        assert!(psycho_bass_bands(-1.0).is_empty());
        let full = psycho_bass_bands(1.0);
        assert_eq!(full.len(), 4);
        assert!((full[0].gain - 2.0).abs() < 1e-9);   // 110 Hz peak
        assert!((full[1].gain - 2.5).abs() < 1e-9);   // 220 Hz peak
        assert!((full[2].gain - 1.8).abs() < 1e-9);   // 340 Hz peak
        assert!(full[3].gain < 0.0);                  // 45 Hz rumble cut
        let half = psycho_bass_bands(0.5);
        for (a, b) in full.iter().zip(half.iter()) {
            assert!((a.gain * 0.5 - b.gain).abs() < 1e-9);
        }
        assert!((psycho_bass_bands(2.0)[1].gain - 2.5).abs() < 1e-9); // clamped
    }

    #[test]
    fn psycho_bass_shape_is_harmonic_plus_rumble_cut() {
        let p = Preset {
            name: "flat".into(), preamp: 0.0, parametric: true,
            bands: psycho_bass_bands(1.0),
        };
        let filters: Vec<Biquad> = p.bands.iter()
            .filter_map(|b| Biquad::new(b.kind, b.frequency, b.q, b.gain, 48000.0))
            .collect();
        let db = |f: f64| filters.iter().map(|fl| fl.mag_db(f, 48000.0)).sum::<f64>();
        assert!(db(110.0) > 1.2, "fundamental weight {}", db(110.0));
        assert!(db(220.0) > 2.0, "2nd harmonic region {}", db(220.0));
        assert!(db(340.0) > 1.2, "3rd harmonic region {}", db(340.0));
        assert!(db(30.0) < -1.0, "sub rumble cut {}", db(30.0));
        assert!(db(30.0) < db(110.0));
        assert!(db(1000.0).abs() < 0.5, "mids untouched {}", db(1000.0));
    }

    #[test]
    fn fit_json_with_psycho_stays_accurate() {
        let out = fit_json(PRESET, 48000.0, 8192, 96, false, 0.5);
        let o: serde_json::Value = serde_json::from_str(&out).unwrap();
        assert!((o["psycho_bass"].as_f64().unwrap() - 0.5).abs() < 1e-9);
        assert!(o["max_error_db"].as_f64().unwrap() < 1.5);
        let out0 = fit_json(PRESET, 48000.0, 8192, 96, false, 0.0);
        let o0: serde_json::Value = serde_json::from_str(&out0).unwrap();
        assert!(o0["psycho_bass"].as_f64().unwrap() == 0.0);
    }
}