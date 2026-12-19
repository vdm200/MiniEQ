package dev.eqmini;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int REQ_IMPORT = 10;
    private static final String DUMP_CMD = "adb shell pm grant dev.eqmini android.permission.DUMP";

    private SharedPreferences prefs;
    private Switch swMaster, swLimiter, swLowLat, swLegacy, swPsycho;
    private SeekBar sbPsycho;
    private TextView status, presetInfo, tvPsycho;
    private boolean touchingPsycho;
    private long lastPsyApply;
    private Runnable psyApply;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            h.postDelayed(this, 1000);
        }
    };

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("eq", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#121212"));
        root.setPadding(dp(20), dp(24), dp(20), dp(24));

        TextView title = new TextView(this);
        title.setText("MiniEQ");
        title.setTextSize(30);
        title.setTextColor(Color.WHITE);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Глобальный EQ · системный DynamicsProcessing\nDSP работает в audioserver, приложение только управляет");
        sub.setTextSize(13);
        sub.setTextColor(Color.parseColor("#9E9E9E"));
        sub.setPadding(0, dp(4), 0, dp(16));
        root.addView(sub);

        status = new TextView(this);
        status.setTextSize(14);
        status.setTextColor(Color.parseColor("#80CBC4"));
        status.setPadding(0, 0, 0, dp(12));
        root.addView(status);

        swMaster = addSwitch(root, "Обработка звука");
        swLimiter = addSwitch(root, "Лимитер (защита от клиппинга)");
        swLowLat = addSwitch(root, "Низкая задержка (грубее бас)");
        swLegacy = addSwitch(root, "Legacy: session 0 (запасной режим)");

        swPsycho = addSwitch(root, "Психоакустический бас");
        sbPsycho = new SeekBar(this);
        sbPsycho.setMax(100);
        sbPsycho.setEnabled(false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.setMargins(dp(20), dp(2), 0, 0);
        sbPsycho.setLayoutParams(slp);
        root.addView(sbPsycho);
        tvPsycho = new TextView(this);
        tvPsycho.setTextSize(13);
        tvPsycho.setTextColor(Color.parseColor("#9E9E9E"));
        tvPsycho.setPadding(dp(20), dp(2), 0, dp(8));
        root.addView(tvPsycho);

        presetInfo = new TextView(this);
        presetInfo.setTextSize(13);
        presetInfo.setTextColor(Color.parseColor("#BDBDBD"));
        presetInfo.setPadding(0, dp(12), 0, dp(4));
        root.addView(presetInfo);

        root.addView(button("Свой пресет — редактор полос", v ->
                startActivity(new Intent(this, PresetEditorActivity.class))));
        root.addView(button("Импорт пресета Poweramp (.json)", v -> importPreset()));
        root.addView(button("Сбросить пресет (встроенный)", v -> resetPreset()));
        root.addView(button("Выдать DUMP — инструкция", v -> showDumpDialog()));
        root.addView(button("Отключить оптимизацию батареи", v -> requestBattery()));

        TextView note = new TextView(this);
        note.setTextSize(12);
        note.setTextColor(Color.parseColor("#757575"));
        note.setPadding(0, dp(16), 0, 0);
        note.setText("Без DUMP обрабатываются только плееры, шлющие broadcast (VLC, Poweramp, …). "
                + "С DUMP — почти все приложения (YouTube, Spotify, …). "
                + "Обработка добавляет ~85–170 мс задержки (FFT). "
                + "Отключи Dolby Atmos / другие EQ в настройках звука Samsung, чтобы не было двойной обработки.");
        root.addView(note);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#121212"));
        scroll.addView(root);
        setContentView(scroll);

        swMaster.setOnClickListener(v -> {
            boolean on = swMaster.isChecked();
            if (on && !prefs.getBoolean("eq_warned_volume", false)) {
                // откатываем переключатель, пока пользователь не подтвердит предупреждение
                swMaster.setChecked(false);
                showVolumeWarningDialog();
                return;
            }
            prefs.edit().putBoolean("enabled", on).apply();
            if (on) {
                if (Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 11);
                }
                startForegroundService(new Intent(this, EqService.class));
            } else {
                stopService(new Intent(this, EqService.class));
            }
            h.postDelayed(this::refreshStatus, 400);
        });
        swLimiter.setOnClickListener(v -> {
            prefs.edit().putBoolean("limiter", swLimiter.isChecked()).apply();
            refreshService();
        });
        swLowLat.setOnClickListener(v -> {
            prefs.edit().putBoolean("low_latency", swLowLat.isChecked()).apply();
            refreshService();
        });
        swLegacy.setOnClickListener(v -> {
            prefs.edit().putBoolean("legacy", swLegacy.isChecked()).apply();
            refreshService();
        });
        swPsycho.setOnClickListener(v -> {
            boolean on = swPsycho.isChecked();
            prefs.edit().putBoolean("psy_on", on).apply();
            sbPsycho.setEnabled(on);
            refreshService();
        });
        sbPsycho.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                prefs.edit().putInt("psy_pct", progress).apply();
                tvPsycho.setText(psychoLabel(progress));
                schedulePsyApply();
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                touchingPsycho = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                touchingPsycho = false;
            }
        });
    }

    private static String psychoLabel(int pct) {
        return "Сила: " + pct + " %  ·  гармоническая подсветка 110–340 Гц, срез рубца <45 Гц";
    }

    /** Apply at most every ~500 ms while dragging, final value always applied. */
    private void schedulePsyApply() {
        long now = SystemClock.uptimeMillis();
        long wait = 500 - (now - lastPsyApply);
        if (wait <= 0) {
            doPsyApply();
            return;
        }
        if (psyApply != null) h.removeCallbacks(psyApply);
        psyApply = this::doPsyApply;
        h.postDelayed(psyApply, wait);
    }

    private void doPsyApply() {
        psyApply = null;
        lastPsyApply = SystemClock.uptimeMillis();
        refreshService();
    }

    private Switch addSwitch(LinearLayout root, String text) {
        Switch s = new Switch(this);
        s.setText(text);
        s.setTextSize(16);
        s.setTextColor(Color.parseColor("#ECECEC"));
        s.setPadding(0, dp(10), 0, dp(10));
        root.addView(s);
        return s;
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

    private void refreshService() {
        if (prefs.getBoolean("enabled", false)) {
            startForegroundService(new Intent(this, EqService.class).setAction(EqService.ACTION_REFRESH));
        }
    }

    private boolean hasDump() {
        return getPackageManager().checkPermission("android.permission.DUMP", getPackageName())
                == PackageManager.PERMISSION_GRANTED;
    }

    private void refreshStatus() {
        swMaster.setChecked(prefs.getBoolean("enabled", false));
        swLimiter.setChecked(prefs.getBoolean("limiter", true));
        swLowLat.setChecked(prefs.getBoolean("low_latency", false));
        swLegacy.setChecked(prefs.getBoolean("legacy", false));
        boolean psyOn = prefs.getBoolean("psy_on", false);
        swPsycho.setChecked(psyOn);
        sbPsycho.setEnabled(psyOn);
        int pct = prefs.getInt("psy_pct", 50);
        if (!touchingPsycho && sbPsycho.getProgress() != pct) sbPsycho.setProgress(pct);
        tvPsycho.setText(psychoLabel(pct));
        String s = "DUMP: " + (hasDump() ? "✓" : "✗") + " · Сессий: " + EqService.sessionCount
                + "\n" + prefs.getString("fit_stats", "пресет не загружен");
        if (!EqService.lastError.isEmpty()) s += "\n⚠ " + EqService.lastError;
        status.setText(s);
        presetInfo.setText("Пресет: " + prefs.getString("preset_name", "встроенный (из файла)"));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        h.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(refresher);
    }

    private void importPreset() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "application/octet-stream"});
        startActivityForResult(i, REQ_IMPORT);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_IMPORT || res != RESULT_OK || data == null || data.getData() == null) return;
        try {
            InputStream in = getContentResolver().openInputStream(data.getData());
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 2 * 1024 * 1024) throw new Exception("file too big");
            }
            in.close();
            String json = bos.toString("UTF-8");
            JSONObject check = new JSONObject(Native.fit(json, 48000f, 8192, 96, false, 0f));
            if (check.has("error")) {
                toast("Не похоже на пресет Poweramp: " + check.getString("error"));
                return;
            }
            FileOutputStream out = new FileOutputStream(new File(getFilesDir(), "preset.json"));
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.close();
            toast("Пресет загружен");
            refreshService();
            h.postDelayed(this::refreshStatus, 500);
        } catch (Exception e) {
            toast("Ошибка импорта: " + e);
        }
    }

    private void resetPreset() {
        new File(getFilesDir(), "preset.json").delete();
        toast("Встроенный пресет восстановлен");
        refreshService();
        h.postDelayed(this::refreshStatus, 500);
    }

    private void showDumpDialog() {
        String msg = "Один раз с компьютера (ADB):\n\n" + DUMP_CMD + "\n\n"
                + "Без ПК: в Chrome открой app.webadb.com, подключи телефон "
                + "(USB-отладка или беспроводная отладка) и выполни в shell:\n\n"
                + "pm grant dev.eqmini android.permission.DUMP\n\n"
                + "Разрешение сохраняется после перезагрузки, но слетает при обновлении/переустановке приложения. "
                + "Без DUMP приложение тоже работает, но видит только плееры, которые сами шлют broadcast.";
        new AlertDialog.Builder(this)
                .setTitle("Разрешение DUMP")
                .setMessage(msg)
                .setPositiveButton("Скопировать команду", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("MiniEQ DUMP", DUMP_CMD));
                    toast("Скопировано");
                })
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private void showVolumeWarningDialog() {
        new AlertDialog.Builder(this)
                .setTitle("Внимание: очень громко в басу")
                .setMessage("Ваш пресет содержит усиление до +30 дБ около 76 Гц. "
                        + "Перед включением обязательно снизьте громкость медиа в системе (регулятор громкости). "
                        + "Лимитер включён по умолчанию, но он обрезает пики — он не сделает музыку тише. "
                        + "Включить обработку?")
                .setPositiveButton("Понял, включить", (d, w) -> {
                    prefs.edit().putBoolean("eq_warned_volume", true).apply();
                    prefs.edit().putBoolean("enabled", true).apply();
                    if (Build.VERSION.SDK_INT >= 33
                            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 11);
                    }
                    startForegroundService(new Intent(this, EqService.class));
                    h.postDelayed(this::refreshStatus, 400);
                })
                .setNegativeButton("Отмена", (d, w) -> {
                    swMaster.setChecked(false);
                    refreshStatus();
                })
                .setCancelable(false)
                .show();
    }

    private void requestBattery() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}