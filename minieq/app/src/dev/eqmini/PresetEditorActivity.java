package dev.eqmini;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Minimal parametric-EQ preset editor (Poweramp-compatible JSON).
 * Every change is written to files/preset.json and pushed to the running
 * service (ACTION_REFRESH), so the result is audible within ~0.5 s while
 * dragging the sliders — no restart needed.
 */
public class PresetEditorActivity extends Activity {
    private static final int MAX_BANDS = 10;
    // Slider mappings
    private static final int FREQ_STEPS = 1000; // log 20 Hz .. 20 kHz
    private static final int GAIN_STEPS = 300;  // -15.0 .. +15.0 dB, step 0.1
    private static final int Q_STEPS = 390;     // 0.10 .. 4.00, step 0.01
    private static final String[] TYPE_NAMES = {"Полка НЧ", "Полка ВЧ", "Пик"};

    static class Band {
        int type;   // 0 = low shelf, 1 = high shelf, 2 = peaking
        float freq; // Hz
        float q;
        float gain; // dB

        Band(int type, float freq, float q, float gain) {
            this.type = type;
            this.freq = freq;
            this.q = q;
            this.gain = gain;
        }
    }

    private final List<Band> bands = new ArrayList<>();
    private final LinearLayout list = new LinearLayout(this);
    private final Handler h = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private TextView info;
    private Button addBtn;
    private boolean truncated;
    private Runnable applySoon;
    private long lastApply;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            prefs = getSharedPreferences("eq", MODE_PRIVATE);
            loadCurrent();
            buildEditorUI();
        } catch (Exception e) {
            toast("Ошибка редактора: " + e);
            Log.e(TAG, "editor create failed", e);
            finish();
        }
    }

    private static final String TAG = "PresetEditor";

    private void buildEditorUI() {

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#121212"));
        root.setPadding(dp(20), dp(24), dp(20), dp(24));

        TextView title = new TextView(this);
        title.setText("Свой пресет");
        title.setTextSize(26);
        title.setTextColor(Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Полосы в формате Poweramp (полка / пик). Изменения применяются "
                + "сразу во время воспроизведения и сохраняются автоматически. "
                + "Максимум " + MAX_BANDS + " полос; для больших усилений держите лимитер включённым.");
        hint.setTextSize(13);
        hint.setTextColor(Color.parseColor("#9E9E9E"));
        hint.setPadding(0, dp(6), 0, dp(8));
        root.addView(hint);

        info = new TextView(this);
        info.setTextSize(13);
        info.setTextColor(Color.parseColor("#80CBC4"));
        info.setPadding(0, 0, 0, dp(6));
        root.addView(info);

        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        addBtn = button("＋ Добавить полосу", v -> {
            if (bands.size() >= MAX_BANDS) return;
            bands.add(new Band(2, 1000f, 1f, 0f));
            rebuild();
            scheduleApply();
        });
        root.addView(addBtn);
        root.addView(button("Очистить (плоский звук)", v -> {
            bands.clear();
            rebuild();
            scheduleApply();
        }));
        root.addView(button("Сохранить и закрыть", v -> {
            doApply();
            toast("Пресет сохранён и применён");
            finish();
        }));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#121212"));
        scroll.addView(root);
        setContentView(scroll);

        rebuild();
    }

    @Override
    protected void onResume() {
        super.onResume();
        h.postDelayed(infobar, 1000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(infobar);
        doApply(); // всё равно сохранить изменения
    }

    private final Runnable infobar = new Runnable() {
        @Override
        public void run() {
            updateInfo();
            h.postDelayed(this, 1000);
        }
    };

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    // ---------------- slider mappings ----------------

    private static float freqFromSlider(int v) {
        return (float) (20.0 * Math.pow(1000.0, v / 1000.0)); // 20..20000 Гц, лог
    }

    private static int sliderFromFreq(float f) {
        double t = Math.log(f / 20.0) / Math.log(1000.0);
        return (int) Math.round(Math.min(1.0, Math.max(0.0, t)) * FREQ_STEPS);
    }

    private static String typeName(int type) {
        return TYPE_NAMES[((type % 3) + 3) % 3];
    }

    // ---------------- UI ----------------

    private void rebuild() {
        list.removeAllViews();
        for (int i = 0; i < bands.size(); i++) {
            list.addView(bandRow(i, bands.get(i)));
        }
        addBtn.setEnabled(bands.size() < MAX_BANDS);
        updateInfo();
    }

    private View bandRow(final int idx, final Band b) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(Color.parseColor("#1C1C1E"));
        card.setPadding(dp(12), dp(8), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        card.setLayoutParams(lp);

        // header: № + тип + удалить
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(this);
        name.setText("Полоса " + (idx + 1));
        name.setTextSize(15);
        name.setTextColor(Color.WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(name, nlp);

        Button typeBtn = new Button(this);
        typeBtn.setText(typeName(b.type));
        typeBtn.setAllCaps(false);
        typeBtn.setTextSize(12);
        typeBtn.setOnClickListener(v -> {
            b.type = (b.type + 1) % 3;
            typeBtn.setText(typeName(b.type));
            scheduleApply();
        });
        header.addView(typeBtn);

        Button delBtn = new Button(this);
        delBtn.setText("✕");
        delBtn.setTextSize(12);
        delBtn.setOnClickListener(v -> {
            bands.remove(b);
            rebuild();
            scheduleApply();
        });
        header.addView(delBtn);
        card.addView(header);

        // частота
        final TextView fLab = new TextView(this);
        fLab.setTextSize(13);
        fLab.setTextColor(Color.parseColor("#BDBDBD"));
        fLab.setText(String.format(Locale.ROOT, "Частота: %.0f Гц", b.freq));
        card.addView(fLab);
        SeekBar fSb = new SeekBar(this);
        fSb.setMax(FREQ_STEPS);
        fSb.setProgress(sliderFromFreq(b.freq));
        fSb.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                b.freq = freqFromSlider(progress);
                fLab.setText(String.format(Locale.ROOT, "Частота: %.0f Гц", b.freq));
                scheduleApply();
            }
        });
        card.addView(fSb);

        // усиление
        final TextView gLab = new TextView(this);
        gLab.setTextSize(13);
        gLab.setTextColor(Color.parseColor("#BDBDBD"));
        gLab.setText(String.format(Locale.ROOT, "Усиление: %+.1f дБ", b.gain));
        card.addView(gLab);
        SeekBar gSb = new SeekBar(this);
        gSb.setMax(GAIN_STEPS);
        gSb.setProgress(Math.round(b.gain * 10f) + 150);
        gSb.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                b.gain = (progress - 150) / 10f;
                gLab.setText(String.format(Locale.ROOT, "Усиление: %+.1f дБ", b.gain));
                scheduleApply();
            }
        });
        card.addView(gSb);

        // добротность
        final TextView qLab = new TextView(this);
        qLab.setTextSize(13);
        qLab.setTextColor(Color.parseColor("#BDBDBD"));
        qLab.setText(String.format(Locale.ROOT, "Q: %.2f", b.q));
        card.addView(qLab);
        SeekBar qSb = new SeekBar(this);
        qSb.setMax(Q_STEPS);
        qSb.setProgress(Math.round(b.q * 100f) - 10);
        qSb.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                b.q = (progress + 10) / 100f;
                qLab.setText(String.format(Locale.ROOT, "Q: %.2f", b.q));
                scheduleApply();
            }
        });
        card.addView(qSb);

        return card;
    }

    private abstract static class SimpleSeek implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onStartTrackingTouch(SeekBar sb) { }

        @Override
        public void onStopTrackingTouch(SeekBar sb) { }
    }

    private void updateInfo() {
        StringBuilder s = new StringBuilder();
        if (bands.isEmpty()) {
            s.append("Полос нет — звук плоский (эквалайзер выключен).");
        } else {
            s.append("Полос: ").append(bands.size());
        }
        if (truncated) {
            s.append(" · исходный пресет длиннее ").append(MAX_BANDS)
                    .append(" полос — при сохранении хвост обрежется");
        }
        if (prefs.getBoolean("enabled", false)) {
            s.append("\nПрименяется на лету · активных сессий: ").append(EqService.sessionCount);
        } else {
            s.append("\nОбработка выключена — изменения применятся при включении.");
        }
        info.setText(s.toString());
    }

    // ---------------- persistence / live apply ----------------

    private void loadCurrent() {
        try {
            File f = new File(getFilesDir(), "preset.json");
            InputStream in = f.exists() ? new FileInputStream(f) : getAssets().open("preset.json");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
            JSONObject o = new JSONObject(sb.toString());
            JSONArray arr = o.optJSONArray("bands");
            if (arr != null) {
                truncated = arr.length() > MAX_BANDS;
                for (int i = 0; i < arr.length() && i < MAX_BANDS; i++) {
                    JSONObject pb = arr.getJSONObject(i);
                    int type = pb.optInt("type", 2);
                    if (type < 0 || type > 2) type = 2;
                    float freq = (float) Math.min(20000, Math.max(20, pb.optDouble("frequency", 1000)));
                    float q = (float) Math.min(4, Math.max(0.1, pb.optDouble("q", 1)));
                    float gain = (float) Math.min(15, Math.max(-15, pb.optDouble("gain", 0)));
                    bands.add(new Band(type, freq, q, gain));
                }
            }
        } catch (Exception ignored) {
            // пустой редактор
        }
        if (bands.isEmpty()) {
            bands.add(new Band(2, 1000f, 1f, 0f));
        }
    }

    private String buildJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("name", "Мой пресет (MiniEQ)");
        o.put("preamp", 0.0);
        o.put("parametric", true);
        JSONArray arr = new JSONArray();
        for (Band b : bands) {
            JSONObject pb = new JSONObject();
            pb.put("type", b.type);
            pb.put("channels", 0);
            pb.put("frequency", Math.round(b.freq * 10f) / 10f);
            pb.put("q", Math.round(b.q * 100f) / 100f);
            pb.put("gain", Math.round(b.gain * 10f) / 10f);
            pb.put("color", 0);
            arr.put(pb);
        }
        o.put("bands", arr);
        return o.toString();
    }

    /** Throttle: apply immediately, but not more often than every ~500 ms. */
    private void scheduleApply() {
        long now = SystemClock.uptimeMillis();
        long wait = 500 - (now - lastApply);
        if (wait <= 0) {
            doApply();
            return;
        }
        if (applySoon != null) h.removeCallbacks(applySoon);
        applySoon = this::doApply;
        h.postDelayed(applySoon, wait);
    }

    private void doApply() {
        try {
            if (applySoon != null) {
                h.removeCallbacks(applySoon);
                applySoon = null;
            }
            lastApply = SystemClock.uptimeMillis();
            try (FileOutputStream out = new FileOutputStream(new File(getFilesDir(), "preset.json"))) {
                out.write(buildJson().getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                toast("Ошибка записи пресета: " + e);
                return;
            }
            if (prefs.getBoolean("enabled", false)) {
                try {
                    startForegroundService(new Intent(this, EqService.class)
                            .setAction(EqService.ACTION_REFRESH));
                } catch (Exception ignored) {
                    // сервис может быть запрещён фоном — применится при следующем запуске
                }
            }
            updateInfo();
        } catch (Exception e) {
            toast("Ошибка применения пресета: " + e);
            Log.e(TAG, "doApply failed", e);
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}