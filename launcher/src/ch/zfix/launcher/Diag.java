package ch.zfix.launcher;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Settings;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Absturz-Protokoll (3.9): the Ducato radio froze and rebooted without any message. There is no adb on it,
 * so the launcher keeps its own log: launcher crashes (stack trace), every radio restart with the time of the
 * last sign of life before it, and free memory. ZFix menu > Absturz-Protokoll shows it and copies it to
 * Download/ZFix-Log for a USB stick.
 */
final class Diag {
    private static final long MAX = 64 * 1024;
    private static boolean installed;

    static File file(Context c) {
        File d = c.getExternalFilesDir(null);
        if (d == null) d = c.getFilesDir();
        return new File(d, "zfix-protokoll.txt");
    }

    static String now() { return new SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMAN).format(new Date()); }

    static synchronized void log(Context c, String line) {
        try {
            File f = file(c);
            if (f.length() > MAX) {   // keep the newer half
                byte[] b = read(f);
                int cut = b.length / 2;
                while (cut < b.length && b[cut] != '\n') cut++;
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(b, Math.min(cut + 1, b.length), Math.max(0, b.length - cut - 1)); }
            }
            try (FileOutputStream o = new FileOutputStream(f, true)) { o.write((now() + "  " + line + "\n").getBytes("UTF-8")); }
        } catch (Throwable ignored) { }
    }

    /** Copies the log to Download/ZFix-Log (MediaStore, no storage permission needed). Returns the file name or null. */
    static String copyToDownload(Context c) {
        try {
            byte[] data = read(file(c));
            String name = "zfix-protokoll-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date()) + ".txt";
            java.io.OutputStream os;
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues v = new android.content.ContentValues();
                v.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
                v.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/ZFix-Log");
                v.put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain");
                android.net.Uri u = c.getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (u == null) return null;
                os = c.getContentResolver().openOutputStream(u);
            } else {
                File d = new File(android.os.Environment.getExternalStoragePublicDirectory("Download"), "ZFix-Log");
                d.mkdirs();
                os = new FileOutputStream(new File(d, name));
            }
            try (java.io.OutputStream o = os) { o.write(data); }
            return "Download/ZFix-Log/" + name;
        } catch (Throwable e) { return null; }
    }

    static String read(Context c) {
        try { return new String(read(file(c)), "UTF-8"); } catch (Throwable e) { return ""; }
    }

    private static byte[] read(File f) throws Exception {
        if (!f.exists()) return new byte[0];
        byte[] b = new byte[(int) Math.min(f.length(), MAX * 2)];
        int n = 0, r;
        try (FileInputStream in = new FileInputStream(f)) { while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r; }
        if (n == b.length) return b;
        byte[] t = new byte[n];
        System.arraycopy(b, 0, t, 0, n);
        return t;
    }

    /** Writes uncaught launcher exceptions to the log, then lets Android handle them as before. */
    static synchronized void install(final Context ctx) {
        if (installed) return;
        installed = true;
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    StringWriter sw = new StringWriter();
                    e.printStackTrace(new PrintWriter(sw));
                    String s = sw.toString();
                    if (s.length() > 3000) s = s.substring(0, 3000);
                    log(app, "LAUNCHER-FEHLER im Thread " + t.getName() + ":\n" + s);
                } catch (Throwable ignored) { }
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    /**
     * Called once a minute by GpsService (runs from boot to shutdown). Detects a radio restart: the uptime is
     * smaller than at the last heartbeat. If the last heartbeat was shortly before the new boot, the radio did
     * not sleep normally (ignition off) but froze or rebooted while running.
     */
    static void heartbeat(Context c) {
        SharedPreferences sp = c.getSharedPreferences("zfix_diag", Context.MODE_PRIVATE);
        long up = SystemClock.elapsedRealtime(), wall = System.currentTimeMillis();
        long lastUp = sp.getLong("hb_up", -1), lastWall = sp.getLong("hb_wall", -1);
        if (lastUp >= 0 && up < lastUp) {
            long bootAt = wall - up;
            long gap = bootAt - lastWall;
            String when = new SimpleDateFormat("dd.MM. HH:mm", Locale.GERMAN).format(new Date(lastWall));
            String kind = gap >= 0 && gap < 3 * 60 * 1000
                    ? "UNERWARTETER NEUSTART (lief bis " + when + ", danach sofort neu gestartet)"
                    : "Radio neu gestartet (zuletzt aktiv " + when + ")";
            int boots = -1;
            try { boots = Settings.Global.getInt(c.getContentResolver(), "boot_count"); } catch (Throwable ignored) { }
            log(c, kind + ", lief vorher " + (lastUp / 60000) + " Min., freier Speicher damals "
                    + sp.getInt("hb_mem", -1) + " MB" + (boots > 0 ? ", Start Nr. " + boots : ""));
        }
        int mem = -1;
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            mem = (int) (mi.availMem / (1024 * 1024));
            if (mi.lowMemory && !sp.getBoolean("hb_low", false)) log(c, "Speicher knapp: nur noch " + mem + " MB frei");
            sp.edit().putBoolean("hb_low", mi.lowMemory).apply();
        } catch (Throwable ignored) { }
        sp.edit().putLong("hb_up", up).putLong("hb_wall", wall).putInt("hb_mem", mem).apply();
    }
}
