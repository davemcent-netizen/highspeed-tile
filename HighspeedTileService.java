package dev.s22.highspeed;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

public final class HighspeedTileService extends TileService {

    private static final String PREFS      = "highspeed_prefs";
    private static final String KEY_ACTIVE = "n78_only";
    private static final String LOG_FILE   = "/data/local/tmp/highspeed.log";
    private static final int    DATA_SLOT  = 1; // Active Jio SIM 2 (slot 1 / QMI sub 1)

    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    @Override
    public void onStartListening() {
        super.onStartListening();
        if (BUSY.get()) {
            renderTile(Tile.STATE_UNAVAILABLE, "Switching...");
            return;
        }
        boolean saved = getPrefs().getBoolean(KEY_ACTIVE, false);
        renderTile(saved ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE,
                saved ? "n78 SA only" : "B5 + n28");

        new Thread(() -> {
            String bin = getQmiBinaryPath();
            if (bin == null) return;
            String out = su("\"" + bin + "\" status " + DATA_SLOT);
            Boolean live = parseState(out);
            if (live != null && !BUSY.get()) {
                getPrefs().edit().putBoolean(KEY_ACTIVE, live).apply();
                postMain(() -> renderTile(live ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE,
                        live ? "n78 SA only" : "B5 + n28"));
            }
        }, "HighspeedStatus").start();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (BUSY.get()) return;
        if (isLocked()) {
            unlockAndRun(this::toggleSilent);
        } else {
            toggleSilent();
        }
    }

    private void toggleSilent() {
        if (!BUSY.compareAndSet(false, true)) return;

        final boolean targetN78 = !getPrefs().getBoolean(KEY_ACTIVE, false);
        renderTile(Tile.STATE_UNAVAILABLE,
                targetN78 ? "Locking n78..." : "Restoring B5+n28...");

        new Thread(() -> {
            boolean ok = false;
            String err = "";
            StringBuilder trace = new StringBuilder();
            try {
                String bin = getQmiBinaryPath();
                if (bin == null) {
                    err = "Missing native QMI helper";
                } else {
                    trace.append("target=").append(targetN78 ? "n78" : "b5n28").append('\n');

                    if (!targetN78) {
                        // Restore LTE+NR in Android telephony before unlocking B5+n28 in modem
                        su("cmd phone set-allowed-network-types-for-users -s " + DATA_SLOT + " \"LTE|LTE_CA|NR\"");
                    }

                    String out = su("\"" + bin + "\" " + (targetN78 ? "n78 " : "b5n28 ") + DATA_SLOT);
                    trace.append(out).append('\n');

                    Boolean verified = parseState(out);
                    ok = (verified != null && verified == targetN78)
                            || (targetN78 && out.contains("SET_N78 ok"))
                            || (!targetN78 && out.contains("SET_B5N28 ok"));

                    if (ok) {
                        if (targetN78) {
                            su("cmd phone set-allowed-network-types-for-users -s " + DATA_SLOT + " NR");
                        } else {
                            su("cmd phone set-allowed-network-types-for-users -s " + DATA_SLOT + " \"LTE|LTE_CA|NR\"");
                        }
                        getPrefs().edit().putBoolean(KEY_ACTIVE, targetN78).apply();
                    } else if (out.contains("Permission denied") || out.trim().isEmpty()) {
                        err = "Grant root to Highspeed in KernelSU";
                    } else {
                        err = "Modem rejected switch (see " + LOG_FILE + ")";
                    }
                }
            } catch (Throwable t) {
                trace.append("ERR: ").append(t).append('\n');
                err = "Error: " + t.getMessage();
            } finally {
                writeLog(trace.toString());
                final boolean finalState = getPrefs().getBoolean(KEY_ACTIVE, false);
                final boolean finalOk = ok;
                final String finalErr = err;
                BUSY.set(false);
                postMain(() -> {
                    renderTile(finalState ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE,
                            finalState ? "n78 SA only" : "B5 + n28");
                    if (finalOk) {
                        showToast(targetN78 ? "Highspeed: n78 SA only" : "Highspeed OFF: B5 + n28");
                    } else if (!finalErr.isEmpty()) {
                        showToast(finalErr);
                    }
                });
            }
        }, "HighspeedQmi").start();
    }

    private String getQmiBinaryPath() {
        String dir = getApplicationInfo().nativeLibraryDir;
        if (dir == null) return null;
        File f = new File(dir, "libhighspeed_qmi.so");
        return f.exists() ? f.getAbsolutePath() : null;
    }

    private static Boolean parseState(String out) {
        if (out == null) return null;
        if (out.contains("STATE=N78")) return Boolean.TRUE;
        if (out.contains("STATE=B5N28")) return Boolean.FALSE;
        return null;
    }

    private String su(String cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (p != null) p.destroy();
        }
    }

    private void writeLog(String content) {
        if (content == null || content.isEmpty()) return;
        String safe = content.replace("'", "'\\''");
        su("printf '%s' '" + safe + "' > " + LOG_FILE);
    }

    private SharedPreferences getPrefs() {
        return getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void renderTile(int state, String subtitle) {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setLabel("Highspeed");
        tile.setSubtitle(subtitle);
        tile.setState(state);
        tile.updateTile();
    }

    private void postMain(Runnable r) {
        new Handler(Looper.getMainLooper()).post(r);
    }

    private void showToast(String msg) {
        postMain(() -> {
            try {
                Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
        });
    }
}

