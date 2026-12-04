package dev.s22.highspeed;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class HighspeedTileService extends TileService {

    private static final String PREFS        = "highspeed_prefs";
    private static final String KEY_ACTIVE   = "n78_only";
    private static final String PKG_SM       = "com.sec.android.RilServiceModeApp";
    private static final String DUMP_XML     = "/data/local/tmp/highspeed_ui.xml";
    private static final String LOG_FILE     = "/data/local/tmp/highspeed.log";
    private static final int    DATA_SLOT    = 1; // Active Jio eSIM/SIM2 (slot 1)

    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    private static final Pattern NODE_PAT    = Pattern.compile("<node\\b([^>]*)>");
    private static final Pattern TEXT_PAT    = Pattern.compile("\\btext=\"([^\"]*)\"");
    private static final Pattern BOUNDS_PAT  = Pattern.compile("\\bbounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"");
    private static final Pattern MENU_PREFIX = Pattern.compile("^\\s*\\[[0-9A-Za-z]+\\]");
    private static final Pattern LTE_B5_PAT  = Pattern.compile("\\bLTE[\\s_]*(?:BAND[\\s_]*)?B?5\\b");
    private static final Pattern NR_B78_SA   = Pattern.compile("\\bB?78\\b.*\\bSA\\b");
    private static final Pattern NR_B28_SA   = Pattern.compile("\\bB?28\\b.*\\bSA\\b");
    private static final Pattern NR_B28_NSA  = Pattern.compile("\\bB?28\\b.*\\bNSA\\b");

    private static final class UiNode {
        final String text;
        final String upper;
        final int cx;
        final int cy;
        final boolean isMenu;

        UiNode(String text, int cx, int cy) {
            this.text = text;
            this.upper = text.toUpperCase(Locale.US);
            this.cx = cx;
            this.cy = cy;
            this.isMenu = MENU_PREFIX.matcher(text).find();
        }
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        if (BUSY.get()) {
            renderTile(Tile.STATE_UNAVAILABLE, "Switching...");
            return;
        }
        // Fast initial render from saved state, then verify live modem state off-thread
        boolean saved = getPrefs().getBoolean(KEY_ACTIVE, false);
        renderTile(saved ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE,
                saved ? "n78 SA only" : "B5 + n28");

        new Thread(() -> {
            Boolean live = detectLiveState();
            if (live != null && !BUSY.get()) {
                getPrefs().edit().putBoolean(KEY_ACTIVE, live).apply();
                postMain(() -> renderTile(live ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE,
                        live ? "n78 SA only" : "B5 + n28"));
            }
        }, "HighspeedProbe").start();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (BUSY.get()) {
            showToast("Highspeed is already switching...");
            return;
        }
        if (isLocked()) {
            unlockAndRun(this::startToggle);
        } else {
            startToggle();
        }
    }

    private void startToggle() {
        if (!BUSY.compareAndSet(false, true)) return;

        final boolean targetHighspeed = !getPrefs().getBoolean(KEY_ACTIVE, false);
        renderTile(Tile.STATE_UNAVAILABLE,
                targetHighspeed ? "Locking n78..." : "Restoring B5+n28...");

        new Thread(() -> {
            StringBuilder trace = new StringBuilder();
            boolean ok = false;
            String err = "";
            try {
                if (!hasRoot()) {
                    err = "Grant root to Highspeed in KernelSU";
                } else {
                    ok = executeBandSwitch(targetHighspeed, trace);
                    if (!ok) {
                        err = "Switch failed (see " + LOG_FILE + ")";
                    }
                }
            } catch (Throwable t) {
                trace.append("EXCEPTION: ").append(t).append('\n');
                err = "Error: " + t.getMessage();
            } finally {
                su("rm -f " + DUMP_XML + "; am force-stop " + PKG_SM + " >/dev/null 2>&1");
                writeLog(trace.toString());
                if (ok) {
                    getPrefs().edit().putBoolean(KEY_ACTIVE, targetHighspeed).apply();
                } else if (!targetHighspeed) {
                    // Safety fallback: ensure Android RAT never stays stuck on NR-only if restore fails
                    su("cmd phone set-allowed-network-types-for-users -s " + DATA_SLOT + " \"LTE|LTE_CA|NR\" >/dev/null 2>&1");
                }
                final boolean finalState = getPrefs().getBoolean(KEY_ACTIVE, false);
                final boolean finalOk = ok;
                final String finalErr = err;
                BUSY.set(false);
                postMain(() -> {
                    renderTile(finalState ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE,
                            finalState ? "n78 SA only" : "B5 + n28");
                    if (finalOk) {
                        showToast(targetHighspeed
                                ? "Highspeed ON: n78 SA only"
                                : "Highspeed OFF: B5 + n28 restored");
                    } else if (!finalErr.isEmpty()) {
                        showToast(finalErr);
                    }
                });
            }
        }, "HighspeedWorker").start();
    }

    // --- Desync-Proof Live XML State Machine ---

    private boolean executeBandSwitch(boolean toN78Only, StringBuilder log) {
        log.append("=== Highspeed switch -> ").append(toN78Only ? "n78 SA ONLY" : "B5 + n28").append(" ===\n");

        // Restore RAT first when turning OFF so modem can re-attach LTE immediately after apply
        if (!toN78Only) {
            su("cmd phone set-allowed-network-types-for-users -s " + DATA_SLOT + " \"LTE|LTE_CA|NR\" >/dev/null 2>&1");
        }

        // Collapse QS shade and open a clean *#73# ServiceMode instance
        su("cmd statusbar collapse >/dev/null 2>&1");
        su("am force-stop " + PKG_SM + " >/dev/null 2>&1");
        sleepMs(350);
        su("am broadcast -a com.samsung.android.action.SECRET_CODE -d android_secret_code://73 " + PKG_SM + " >/dev/null 2>&1");

        // 1. Wait for RF TEST -> tap [1] BAND SELECTION
        List<UiNode> nodes = waitForMenuMatch(log, n -> n.upper.contains("BAND SELECTION"), 5000);
        UiNode bandSel = findMenu(nodes, n -> n.upper.contains("BAND SELECTION"));
        if (bandSel == null) {
            log.append("FAIL: BAND SELECTION not found\n");
            return false;
        }
        nodes = tapAndWaitChange(bandSel, nodes, log);

        // 2. If Dual-SIM selector screen appears, tap SIM 2
        if (!hasHeader(nodes, "SIM 2") && !hasHeader(nodes, "SIM2")) {
            UiNode sim2 = findMenu(nodes, n -> n.upper.contains("SIM 2") || n.upper.contains("SIM2"));
            if (sim2 != null) {
                nodes = tapAndWaitChange(sim2, nodes, log);
            }
        }

        // 3. Ensure we are on Band Selection root menu and tap Clear all bands
        UiNode clearAll = findMenu(nodes, n -> n.upper.contains("CLEAR ALL"));
        if (clearAll == null) {
            nodes = waitForMenuMatch(log, n -> n.upper.contains("CLEAR ALL"), 3000);
            clearAll = findMenu(nodes, n -> n.upper.contains("CLEAR ALL"));
        }
        if (clearAll == null) {
            log.append("FAIL: CLEAR ALL BANDS not found\n");
            return false;
        }
        tap(clearAll, log);
        nodes = waitForFooterCondition(log,
                (lte, nr) -> !containsDigit(lte) && !containsDigit(nr), 3500);
        if (containsDigit(footerVal(nodes, "-LTE:")) || containsDigit(footerVal(nodes, "-NR5G:"))) {
            // Retry tap once in case first tap was absorbed during transition
            tap(clearAll, log);
            nodes = waitForFooterCondition(log,
                    (lte, nr) -> !containsDigit(lte) && !containsDigit(nr), 3000);
        }
        log.append("After CLEAR -> LTE=[").append(footerVal(nodes, "-LTE:"))
                .append("] NR5G=[").append(footerVal(nodes, "-NR5G:")).append("]\n");

        // 4. Select target bands
        if (toN78Only) {
            // Open NR5G menu -> select NR B78 SA only (never NSA)
            if (!openSubMenuAndSelect(nodes, log,
                    n -> n.upper.contains("NR5G") || n.upper.contains("NR BAND"),
                    n -> !n.upper.contains("NSA") && NR_B78_SA.matcher(n.upper).find(),
                    (lte, nr) -> nr.contains("78"))) {
                log.append("FAIL: Could not select NR B78 SA\n");
                return false;
            }
            nodes = dumpUi();
            String lteAfter = footerVal(nodes, "-LTE:");
            String nrAfter = footerVal(nodes, "-NR5G:");
            log.append("Verify n78 -> LTE=[").append(lteAfter).append("] NR5G=[").append(nrAfter).append("]\n");
            if (containsDigit(lteAfter) || !nrAfter.contains("78")) {
                log.append("FAIL: Band verification mismatch for n78-only\n");
                return false;
            }
        } else {
            // Open LTE menu -> select LTE B5
            if (!openSubMenuAndSelect(nodes, log,
                    n -> n.upper.contains("LTE") && !n.upper.contains("CLEAR") && !n.upper.contains("APPLY"),
                    n -> LTE_B5_PAT.matcher(n.upper).find(),
                    (lte, nr) -> lte.matches(".*\\b5\\b.*"))) {
                log.append("FAIL: Could not select LTE B5\n");
                return false;
            }
            nodes = dumpUi();

            // Open NR5G menu -> select NR B28 SA (and NSA if present on the same page)
            if (!openNrAndSelectB28(nodes, log)) {
                log.append("FAIL: Could not select NR B28\n");
                return false;
            }
            nodes = dumpUi();
            String lteAfter = footerVal(nodes, "-LTE:");
            String nrAfter = footerVal(nodes, "-NR5G:");
            log.append("Verify B5+n28 -> LTE=[").append(lteAfter).append("] NR5G=[").append(nrAfter).append("]\n");
            if (!lteAfter.matches(".*\\b5\\b.*") || !nrAfter.contains("28")) {
                log.append("FAIL: Band verification mismatch for B5+n28\n");
                return false;
            }
        }

        // 5. Apply band configuration
        UiNode apply = findMenu(nodes, n -> n.upper.contains("APPLY"));
        if (apply == null) {
            nodes = waitForMenuMatch(log, n -> n.upper.contains("APPLY"), 3000);
            apply = findMenu(nodes, n -> n.upper.contains("APPLY"));
        }
        if (apply == null) {
            log.append("FAIL: APPLY BAND CONFIGURATION not found\n");
            return false;
        }
        tap(apply, log);
        sleepMs(1600);

        // 6. Enforce NR-only RAT policy when Highspeed is ON (no LTE fallback)
        if (toN78Only) {
            su("cmd phone set-allowed-network-types-for-users -s " + DATA_SLOT + " NR >/dev/null 2>&1");
        } else {
            su("cmd phone set-allowed-network-types-for-users -s " + DATA_SLOT + " \"LTE|LTE_CA|NR\" >/dev/null 2>&1");
        }
        log.append("SUCCESS\n");
        return true;
    }

    private interface NodePred {
        boolean test(UiNode n);
    }

    private interface FooterPred {
        boolean test(String lte, String nr);
    }

    private boolean openSubMenuAndSelect(List<UiNode> rootNodes, StringBuilder log,
                                         NodePred categoryPred, NodePred bandPred,
                                         FooterPred verifyPred) {
        UiNode cat = findMenu(rootNodes, categoryPred);
        if (cat == null) {
            log.append("FAIL: Category menu not found\n");
            return false;
        }
        List<UiNode> page = tapAndWaitChange(cat, rootNodes, log);

        boolean selected = false;
        for (int p = 0; p < 6; p++) {
            UiNode band = findMenu(page, bandPred);
            if (band != null) {
                tap(band, log);
                page = waitForFooterCondition(log, verifyPred, 3000);
                selected = verifyPred.test(footerVal(page, "-LTE:"), footerVal(page, "-NR5G:"));
                break;
            }
            UiNode next = findMenu(page, n -> n.upper.contains("NEXT"));
            if (next == null) break;
            page = tapAndWaitChange(next, page, log);
        }

        return goMain(page, log) && selected;
    }

    private boolean openNrAndSelectB28(List<UiNode> rootNodes, StringBuilder log) {
        UiNode cat = findMenu(rootNodes, n -> n.upper.contains("NR5G") || n.upper.contains("NR BAND"));
        if (cat == null) {
            log.append("FAIL: NR5G category not found\n");
            return false;
        }
        List<UiNode> page = tapAndWaitChange(cat, rootNodes, log);

        boolean gotSa = false;
        boolean gotNsa = false;
        for (int p = 0; p < 6; p++) {
            UiNode b28Sa = findMenu(page, n -> !n.upper.contains("NSA") && NR_B28_SA.matcher(n.upper).find());
            if (b28Sa != null && !gotSa) {
                tap(b28Sa, log);
                page = waitForFooterCondition(log, (lte, nr) -> nr.contains("28"), 3000);
                gotSa = footerVal(page, "-NR5G:").contains("28");
            }
            UiNode b28Nsa = findMenu(page, n -> NR_B28_NSA.matcher(n.upper).find());
            if (b28Nsa != null && !gotNsa) {
                tap(b28Nsa, log);
                page = waitForFooterCondition(log, (lte, nr) -> nr.contains("NSA"), 2500);
                gotNsa = footerVal(page, "-NR5G:").contains("NSA");
            }
            if (gotSa) break;
            UiNode next = findMenu(page, n -> n.upper.contains("NEXT"));
            if (next == null) break;
            page = tapAndWaitChange(next, page, log);
        }

        return goMain(page, log) && gotSa;
    }

    private boolean goMain(List<UiNode> page, StringBuilder log) {
        if (findMenu(page, n -> n.upper.contains("APPLY")) != null) return true;
        UiNode mainBtn = findMenu(page, n -> n.upper.contains("GO MAIN") || n.upper.contains("MAIN"));
        if (mainBtn != null) {
            List<UiNode> after = tapAndWaitChange(mainBtn, page, log);
            if (findMenu(after, n -> n.upper.contains("APPLY")) != null) return true;
        }
        // Fallback: wait briefly for APPLY in case page was still transitioning
        List<UiNode> retry = waitForMenuMatch(log, n -> n.upper.contains("APPLY"), 2500);
        return findMenu(retry, n -> n.upper.contains("APPLY")) != null;
    }

    // --- UI Automator Dump & Matching Helpers ---

    private List<UiNode> dumpUi() {
        String xml = su("uiautomator dump " + DUMP_XML + " >/dev/null 2>&1 && cat " + DUMP_XML);
        List<UiNode> out = new ArrayList<>(24);
        if (xml == null || xml.isEmpty()) return out;

        Matcher nm = NODE_PAT.matcher(xml);
        while (nm.find()) {
            String attrs = nm.group(1);
            Matcher tm = TEXT_PAT.matcher(attrs);
            if (!tm.find()) continue;
            String raw = tm.group(1);
            if (raw == null || raw.trim().isEmpty()) continue;

            Matcher bm = BOUNDS_PAT.matcher(attrs);
            if (!bm.find()) continue;
            int x1 = Integer.parseInt(bm.group(1));
            int y1 = Integer.parseInt(bm.group(2));
            int x2 = Integer.parseInt(bm.group(3));
            int y2 = Integer.parseInt(bm.group(4));
            if (x2 <= x1 || y2 <= y1) continue;

            String clean = raw.replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .trim();
            out.add(new UiNode(clean, (x1 + x2) / 2, (y1 + y2) / 2));
        }
        return out;
    }

    private List<UiNode> waitForMenuMatch(StringBuilder log, NodePred pred, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        List<UiNode> last = new ArrayList<>();
        while (System.currentTimeMillis() < deadline) {
            last = dumpUi();
            if (findMenu(last, pred) != null) return last;
            sleepMs(250);
        }
        dumpSummaryToLog("TIMEOUT_MENU", last, log);
        return last;
    }

    private List<UiNode> waitForFooterCondition(StringBuilder log, FooterPred pred, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        List<UiNode> last = new ArrayList<>();
        while (System.currentTimeMillis() < deadline) {
            last = dumpUi();
            if (pred.test(footerVal(last, "-LTE:"), footerVal(last, "-NR5G:"))) return last;
            sleepMs(250);
        }
        dumpSummaryToLog("TIMEOUT_FOOTER", last, log);
        return last;
    }

    private List<UiNode> tapAndWaitChange(UiNode target, List<UiNode> prev, StringBuilder log) {
        String prevSig = screenSig(prev);
        tap(target, log);
        long deadline = System.currentTimeMillis() + 3500;
        List<UiNode> cur = prev;
        while (System.currentTimeMillis() < deadline) {
            sleepMs(250);
            cur = dumpUi();
            if (!cur.isEmpty() && !screenSig(cur).equals(prevSig)) {
                return cur;
            }
        }
        return cur;
    }

    private void tap(UiNode node, StringBuilder log) {
        log.append("TAP \"").append(node.text).append("\" @(")
                .append(node.cx).append(',').append(node.cy).append(")\n");
        su("input tap " + node.cx + " " + node.cy);
    }

    private static UiNode findMenu(List<UiNode> nodes, NodePred pred) {
        for (UiNode n : nodes) {
            if (n.isMenu && pred.test(n)) return n;
        }
        return null;
    }

    private static boolean hasHeader(List<UiNode> nodes, String sub) {
        String u = sub.toUpperCase(Locale.US);
        for (UiNode n : nodes) {
            if (!n.isMenu && n.upper.contains(u)) return true;
        }
        return false;
    }

    private static String footerVal(List<UiNode> nodes, String prefix) {
        String p = prefix.toUpperCase(Locale.US);
        for (UiNode n : nodes) {
            if (n.upper.startsWith(p)) {
                return n.upper.substring(p.length()).trim();
            }
        }
        return "";
    }

    private static boolean containsDigit(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') return true;
        }
        return false;
    }

    private static String screenSig(List<UiNode> nodes) {
        StringBuilder sb = new StringBuilder();
        for (UiNode n : nodes) {
            if (n.isMenu) sb.append(n.text).append('|');
        }
        return sb.toString();
    }

    private static void dumpSummaryToLog(String tag, List<UiNode> nodes, StringBuilder log) {
        log.append(tag).append(" screen: ");
        for (int i = 0; i < nodes.size() && i < 16; i++) {
            log.append('[').append(nodes.get(i).text).append("] ");
        }
        log.append('\n');
    }

    // --- Live Modem State Detection & Shell Helpers ---

    private Boolean detectLiveState() {
        String out = su("cmd phone get-allowed-network-types-for-users -s " + DATA_SLOT + " 2>/dev/null");
        if (out == null || out.trim().isEmpty()) return null;
        String mode = out.trim().toUpperCase(Locale.US);
        if ("NR".equals(mode)) return Boolean.TRUE;
        if (mode.contains("LTE")) {
            // Check if live band is 78 (e.g. after reboot where master.sh reset RAT but NV stayed on n78)
            String cell = su("dumpsys telephony.registry 2>/dev/null | grep -m 1 'mBands = \\['");
            if (cell != null && cell.contains("[78]")) return Boolean.TRUE;
            if (cell != null && cell.contains("[28]")) return Boolean.FALSE;
            return null;
        }
        return null;
    }

    private boolean hasRoot() {
        String id = su("id");
        return id != null && id.contains("uid=0");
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

    private static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}

