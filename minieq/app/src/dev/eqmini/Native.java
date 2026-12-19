package dev.eqmini;

/** Rust core: parses Poweramp preset, fits it onto DynamicsProcessing FFT bands. */
public final class Native {
    static {
        System.loadLibrary("eqfit");
    }

    /**
     * Returns JSON: input_gain_db, bands[{cutoff_hz,gain_db}], limiter, errors, stats.
     *
     * @param psychoStrength 0..1 — сила психоакустического баса (0 = выключен).
     *                       Добавляет фиксированную гармоническую подсветку
     *                       110/220/340 Гц и срез саб-рубца ниже 45 Гц.
     */
    public static native String fit(String presetJson, float sampleRate, int fftSize,
                                    int maxBands, boolean withCurves, float psychoStrength);
}