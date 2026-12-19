package dev.eqmini;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps one DynamicsProcessing effect per active foreign playback session.
 * The DSP itself runs inside audioserver; this process only manages effects.
 *
 * Session discovery:
 *  - with DUMP (adb pm grant): parse `dumpsys audio` playback configurations
 *    (public toString format contains u/pid, state, usage, sessionId);
 *  - without DUMP: players that broadcast ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION;
 *  - optional legacy attach to session 0 (output mix).
 */
public class EqService extends Service {
    public static final String TAG = "MiniEQ";
    public static final String ACTION_STOP = "dev.eqmini.STOP";
    public static final String ACTION_REFRESH = "dev.eqmini.REFRESH";

    static volatile int sessionCount = 0;
    static volatile String lastError = "";

    private static final int NOTIF_ID = 1;
    private static final String CH_ID = "eq_status";
    private static final Pattern CFG = Pattern.compile(
            "AudioPlaybackConfiguration.*?u/pid:(\\d+)/(\\d+)\\s+state:(\\w+)\\s+attr:.*?usage=(\\w+).*?sessionId:(\\d+)");

    private SharedPreferences prefs;
    private AudioManager am;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Map<Integer, DynamicsProcessing> effects = new HashMap<>();
    private final Set<Integer> broadcastSessions = new HashSet<>();

    private DynamicsProcessing.Config config;
    private DynamicsProcessing.EqBand[] bands;
    private float inputGain;
    private boolean limiterOn;
    private boolean legacy;
    private String lastNotifText = "";
    private boolean listenersRegistered;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            sync();
            h.postDelayed(this, 3000);
        }
    };
    private final Runnable syncDebounced = new Runnable() {
        @Override
        public void run() {
            sync();
        }
    };

    private final AudioManager.AudioPlaybackCallback playbackCallback =
            new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    h.removeCallbacks(syncDebounced);
                    h.postDelayed(syncDebounced, 250);
                }
            };

    private final BroadcastReceiver sessionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int sid = i.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0);
            if (sid <= 0) return;
            String a = i.getAction();
            if (AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION.equals(a)) {
                broadcastSessions.add(sid);
                attach(sid);
                updateNotif();
            } else if (AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION.equals(a)) {
                broadcastSessions.remove(sid);
                release(sid);
                updateNotif();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("eq", MODE_PRIVATE);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        NotificationChannel ch = new NotificationChannel(CH_ID, "MiniEQ status",
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIF_ID, buildNotif("запуск…"));
        if (ACTION_REFRESH.equals(action) && listenersRegistered) {
            loadConfig();
            releaseAll();
            sync();
            return START_STICKY;
        }
        loadConfig();
        registerListeners();
        h.removeCallbacks(poll);
        h.post(poll);
        return START_STICKY;
    }

    private void registerListeners() {
        if (listenersRegistered) return;
        am.registerAudioPlaybackCallback(playbackCallback, h);
        IntentFilter f = new IntentFilter();
        f.addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
        f.addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(sessionReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(sessionReceiver, f);
        }
        listenersRegistered = true;
    }

    // ---------------- preset / config ----------------

    private String readPreset() {
        try {
            File f = new File(getFilesDir(), "preset.json");
            InputStream in = f.exists() ? new FileInputStream(f) : getAssets().open("preset.json");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
            return sb.toString();
        } catch (Exception e) {
            lastError = "preset read: " + e;
            return "{\"bands\":[]}";
        }
    }

    private void loadConfig() {
        String json = readPreset();
        int fft = prefs.getBoolean("low_latency", false) ? 4096 : 8192;
        limiterOn = prefs.getBoolean("limiter", true);
        legacy = prefs.getBoolean("legacy", false);
        float psy = prefs.getBoolean("psy_on", false)
                ? Math.min(1f, Math.max(0f, prefs.getInt("psy_pct", 50) / 100f))
                : 0f;
        float ig = 0f;
        DynamicsProcessing.EqBand[] bs;
        try {
            String fit = Native.fit(json, 48000f, fft, 96, false, psy);
            JSONObject o = new JSONObject(fit);
            if (o.has("error")) throw new Exception(o.getString("error"));
            ig = (float) o.getDouble("input_gain_db");
            JSONArray arr = o.getJSONArray("bands");
            bs = new DynamicsProcessing.EqBand[arr.length()];
            for (int i = 0; i < arr.length(); i++) {
                JSONObject b = arr.getJSONObject(i);
                bs[i] = new DynamicsProcessing.EqBand(true,
                        (float) b.getDouble("cutoff_hz"), (float) b.getDouble("gain_db"));
            }
            String stats = String.format(java.util.Locale.ROOT,
                    "полос: %d · ошибка ≤ %.2f дБ ·(bin %.1f Гц)%s",
                    arr.length(), o.getDouble("max_error_db"), o.getDouble("bin_width_hz"),
                    psy > 0f ? String.format(java.util.Locale.ROOT, " · психо-бас %.0f%%", psy * 100f) : "");
            prefs.edit()
                    .putString("preset_name", o.optString("preset_name", "preset"))
                    .putString("fit_stats", stats)
                    .apply();
            lastError = "";
        } catch (Exception e) {
            lastError = "fit: " + e;
            Log.e(TAG, "fit failed", e);
            bs = new DynamicsProcessing.EqBand[]{
                    new DynamicsProcessing.EqBand(true, 24000f, 0f)};
            prefs.edit().putString("fit_stats", "ошибка пресета — звук без EQ").apply();
        }
        inputGain = ig;
        bands = bs;
        config = new DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                true, bands.length, false, 0, false, 0, limiterOn)
                .setPreferredFrameDuration(fft * 1000f / 48000f)
                .build();
    }

    // ---------------- effect management ----------------

    private void attach(int sid) {
        if (effects.containsKey(sid) || sid < 0) return;
        try {
            DynamicsProcessing dp = new DynamicsProcessing(0, sid, config);
            dp.setInputGainAllChannelsTo(inputGain);
            for (int i = 0; i < bands.length; i++) {
                dp.setPreEqBandAllChannelsTo(i, bands[i]);
            }
            if (limiterOn) {
                dp.setLimiterAllChannelsTo(new DynamicsProcessing.Limiter(
                        true, true, 0, 2f, 120f, 12f, -1.5f, 0f));
            }
            dp.setEnabled(true);
            effects.put(sid, dp);
        } catch (Exception e) {
            lastError = "attach " + sid + ": " + e;
            Log.w(TAG, "attach failed for session " + sid, e);
        }
    }

    private void release(int sid) {
        DynamicsProcessing dp = effects.remove(sid);
        if (dp != null) {
            try {
                dp.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void releaseAll() {
        for (DynamicsProcessing dp : effects.values()) {
            try {
                dp.release();
            } catch (Exception ignored) {
            }
        }
        effects.clear();
        sessionCount = 0;
    }

    private boolean hasDump() {
        return getPackageManager().checkPermission("android.permission.DUMP", getPackageName())
                == PackageManager.PERMISSION_GRANTED;
    }

    private String dumpAudio() {
        java.lang.Process p = null;
        try {
            p = new ProcessBuilder("dumpsys", "audio").redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(65536);
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return sb.toString();
        } catch (Exception e) {
            Log.w(TAG, "dumpsys audio failed", e);
            if (p != null) p.destroyForcibly();
            return null;
        }
    }

    private void sync() {
        Set<Integer> wanted = new HashSet<>();
        boolean dump = hasDump();
        if (dump) {
            String d = dumpAudio();
            if (d != null) {
                int myUid = Process.myUid();
                Matcher m = CFG.matcher(d);
                while (m.find()) {
                    try {
                        int uid = Integer.parseInt(m.group(1));
                        String state = m.group(3);
                        String usage = m.group(4);
                        int sid = Integer.parseInt(m.group(5));
                        if (sid <= 0 || uid == myUid || !"started".equals(state)) continue;
                        if (!"USAGE_MEDIA".equals(usage) && !"USAGE_GAME".equals(usage)
                                && !"USAGE_UNKNOWN".equals(usage)) continue;
                        wanted.add(sid);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        for (int sid : wanted) attach(sid);
        if (legacy) attach(0);

        Iterator<Map.Entry<Integer, DynamicsProcessing>> it = effects.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, DynamicsProcessing> e = it.next();
            int sid = e.getKey();
            boolean keep = wanted.contains(sid)
                    || (sid == 0 && legacy)
                    || (!dump && broadcastSessions.contains(sid));
            if (!keep) {
                try {
                    e.getValue().release();
                } catch (Exception ignored) {
                }
                it.remove();
            }
        }
        if (dump) broadcastSessions.retainAll(wanted);
        sessionCount = effects.size();
        updateNotif();
    }

    // ---------------- notification ----------------

    private Notification buildNotif(String text) {
        PendingIntent content = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, EqService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH_ID)
                .setSmallIcon(R.drawable.ic_eq)
                .setContentTitle("MiniEQ")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(content)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stop)
                .build();
    }

    private void updateNotif() {
        String text = "Сессий: " + sessionCount + (hasDump() ? " · DUMP ✓" : " · DUMP ✗ (нужен ADB)");
        if (text.equals(lastNotifText)) return;
        lastNotifText = text;
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF_ID, buildNotif(text));
    }

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (listenersRegistered) {
            am.unregisterAudioPlaybackCallback(playbackCallback);
            try {
                unregisterReceiver(sessionReceiver);
            } catch (Exception ignored) {
            }
            listenersRegistered = false;
        }
        releaseAll();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}