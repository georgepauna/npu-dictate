package io.github.georgepauna.dictate;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInstaller;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/** Looks at the app's page for a newer version, downloads it, checks its SHA-256 and hands it to Android's installer. */
final class Updater {
    static final String BASE = "https://georgepauna.github.io/npu-dictate/";

    interface Ui { void status(String text); }

    static void check(final Activity a, final Ui ui) {
        new Thread(() -> {
            try {
                long mine = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).getLongVersionCode();
                JSONObject j = new JSONObject(new String(read(BASE + "version.json?t=" + System.currentTimeMillis()), "UTF-8"));
                if (j.getLong("versionCode") <= mine) { say(a, ui, "Up to date"); return; }
                String name = j.getString("versionName");
                say(a, ui, "Downloading update " + name + "…");
                File f = new File(a.getCacheDir(), "update.apk");
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                HttpURLConnection c = open(BASE + j.getString("apk"));
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(f)) {
                    byte[] b = new byte[65536];
                    for (int n; (n = in.read(b)) > 0; ) { out.write(b, 0, n); md.update(b, 0, n); }
                }
                StringBuilder hex = new StringBuilder();
                for (byte x : md.digest()) hex.append(String.format("%02x", x));
                if (!hex.toString().equalsIgnoreCase(j.getString("sha256"))) { say(a, ui, "Update refused: checksum mismatch"); return; }
                install(a, f);
                say(a, ui, "Installing update " + name + "…");
            } catch (Exception e) {
                say(a, ui, "Update check failed: " + e.getMessage());
            }
        }, "updater").start();
    }

    private static void install(Activity a, File f) throws Exception {
        PackageInstaller pi = a.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(a.getPackageName());
        p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);   // silent once this app is its own installer
        int id = pi.createSession(p);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (OutputStream out = s.openWrite("base.apk", 0, f.length()); InputStream in = new FileInputStream(f)) {
                byte[] b = new byte[65536];
                for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
                s.fsync(out);
            }
            Intent i = new Intent(a, InstallReceiver.class);
            PendingIntent done = PendingIntent.getBroadcast(a, id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(done.getIntentSender());
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setUseCaches(false);
        if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
        return c;
    }

    private static byte[] read(String url) throws Exception {
        try (InputStream in = open(url).getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
            return o.toByteArray();
        }
    }

    private static void say(Activity a, Ui ui, String text) { a.runOnUiThread(() -> ui.status(text)); }
}
