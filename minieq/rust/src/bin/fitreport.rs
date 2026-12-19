//! Host-side tool: fit a Poweramp preset and dump a full JSON report
//! (including target vs realized curves) for verification / plotting.
//! Usage: fitreport <preset.json> [sampleRate] [fftSize] [maxBands] [psyStrength]

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 2 {
        eprintln!("usage: fitreport <preset.json> [sampleRate] [fftSize] [maxBands] [psyStrength]");
        std::process::exit(1);
    }
    let json = std::fs::read_to_string(&args[1]).expect("read preset");
    let fs: f64 = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(48000.0);
    let fft: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(8192);
    let bands: usize = args.get(4).and_then(|s| s.parse().ok()).unwrap_or(96);
    let psy: f64 = args.get(5).and_then(|s| s.parse().ok()).unwrap_or(0.0);
    println!("{}", eqfit::fit_json(&json, fs, fft, bands, true, psy));
}