package com.batteryx;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manual-only in-app updater backed by GitHub Releases. Never runs in the background: network requests happen
 * strictly when the user taps "Check for updates" in Settings. Disabled automatically in builds that omit
 * {@code INTERNET} / {@code REQUEST_INSTALL_PACKAGES} (such as F-Droid builds).
 */
final class Updater {
    static final String RELEASES_API = "https://api.github.com/repos/falseimagery/BatteryX/releases/latest";
    static final String ACTION_INSTALL_RESULT = "com.batteryx.action.INSTALL_RESULT";

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_JSON_BYTES = 256 * 1024;
    private static final long MAX_APK_BYTES = 10L * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;

    private static WeakReference<Activity> fgActivity = new WeakReference<>(null);
    private static final AtomicReference<Intent> PENDING_CONFIRM = new AtomicReference<>(null);

    static final class Release {
        final String version;
        final String tag;
        final String downloadUrl;
        final long sizeBytes;
        final String sha256;
        final String notes;

        Release(String version, String tag, String downloadUrl, long sizeBytes, String sha256, String notes) {
            this.version = version;
            this.tag = tag;
            this.downloadUrl = downloadUrl;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
            this.notes = notes;
        }

        Bundle toBundle() {
            Bundle b = new Bundle();
            b.putString("v", version);
            b.putString("t", tag);
            b.putString("u", downloadUrl);
            b.putLong("s", sizeBytes);
            if (sha256 != null) {
                b.putString("h", sha256);
            }
            b.putString("n", notes);
            return b;
        }

        static Release fromBundle(Bundle b) {
            if (b == null) {
                return null;
            }
            String v = b.getString("v", "");
            String u = b.getString("u", "");
            if (v.isEmpty() || u.isEmpty()) {
                return null;
            }
            return new Release(v, b.getString("t", ""), u, b.getLong("s", -1L),
                    b.getString("h", null), b.getString("n", ""));
        }
    }

    private Updater() {
    }

    static synchronized void setForegroundActivity(Activity a) {
        fgActivity = new WeakReference<>(a);
    }

    static synchronized void clearForegroundActivity(Activity a) {
        if (fgActivity.get() == a) {
            fgActivity = new WeakReference<>(null);
        }
    }

    static synchronized Activity foregroundActivity() {
        Activity a = fgActivity.get();
        return (a != null && !a.isFinishing() && !a.isDestroyed()) ? a : null;
    }

    static void setPendingConfirm(Intent i) {
        PENDING_CONFIRM.set(i);
    }

    static Intent takePendingConfirm() {
        return PENDING_CONFIRM.getAndSet(null);
    }

    static void clearPendingConfirm() {
        PENDING_CONFIRM.set(null);
    }

    /** True only when this APK declares both INTERNET and REQUEST_INSTALL_PACKAGES (GitHub release build). */
    static boolean isEnabled(Context context) {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(
                    context.getPackageName(), PackageManager.GET_PERMISSIONS);
            String[] perms = pi.requestedPermissions;
            if (perms == null) {
                return false;
            }
            boolean net = false;
            boolean inst = false;
            for (String p : perms) {
                if ("android.permission.INTERNET".equals(p)) {
                    net = true;
                } else if ("android.permission.REQUEST_INSTALL_PACKAGES".equals(p)) {
                    inst = true;
                }
            }
            return net && inst;
        } catch (Exception e) {
            return false;
        }
    }

    /** Queries GitHub's latest release API and returns the Release metadata, or throws IOException on failure. */
    static Release fetchLatest(String currentVersion) throws IOException, JSONException {
        HttpURLConnection conn = openAllowedHttps(RELEASES_API, "BatteryX/" + currentVersion,
                "application/vnd.github+json");
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("GitHub API HTTP " + code);
            }
            String body = readText(conn.getInputStream(), MAX_JSON_BYTES);
            return parseRelease(body);
        } finally {
            conn.disconnect();
        }
    }

    /** Parses a GitHub Releases API JSON payload into a Release, selecting the signed BatteryX APK asset. */
    static Release parseRelease(String json) throws JSONException, IOException {
        JSONObject root = new JSONObject(json);
        String tag = optStr(root, "tag_name").trim();
        String version = normalizeVersion(tag);
        if (version.isEmpty()) {
            throw new IOException("Release tag missing");
        }
        JSONArray assets = root.optJSONArray("assets");
        if (assets == null || assets.length() == 0) {
            throw new IOException("Release has no APK asset");
        }
        JSONObject chosen = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) {
                continue;
            }
            String name = optStr(a, "name");
            if ("BatteryX.apk".equalsIgnoreCase(name)) {
                chosen = a;
                break;
            }
            if (chosen == null && name.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                chosen = a;
            }
        }
        if (chosen == null) {
            throw new IOException("No APK found in latest release");
        }
        String url = optStr(chosen, "browser_download_url").trim();
        if (!isAllowedUrl(url)) {
            throw new IOException("Disallowed download URL");
        }
        long size = chosen.optLong("size", -1L);
        if (size > MAX_APK_BYTES) {
            throw new IOException("APK exceeds size limit");
        }
        String digest = optStr(chosen, "digest").trim();
        String sha256 = null;
        if (digest.toLowerCase(Locale.ROOT).startsWith("sha256:")) {
            String hex = digest.substring(7).trim().toLowerCase(Locale.ROOT);
            if (hex.length() != 64 || !isHex(hex)) {
                throw new IOException("Invalid SHA-256 digest");
            }
            sha256 = hex;
        }
        String notes = summarizeNotes(optStr(root, "body"));
        return new Release(version, tag, url, size, sha256, notes);
    }

    private static String optStr(JSONObject o, String key) {
        return o.isNull(key) ? "" : o.optString(key, "");
    }

    /** Downloads the APK into app cache, verifies SHA-256 and package name, and commits a PackageInstaller session. */
    static void downloadAndInstall(Context app, Release release, String currentVersion) throws IOException {
        File dir = updateDir(app);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Cannot create cache directory");
        }
        cleanupCache(app);
        File apk = new File(dir, "BatteryX-update.apk");
        try {
            String computedSha = downloadVerified(release.downloadUrl, apk, currentVersion);
            if (release.sha256 != null && !release.sha256.equals(computedSha)) {
                throw new IOException("SHA-256 verification failed");
            }
            verifyApkPackage(app, apk);
            commitInstallSession(app, apk);
        } finally {
            deleteQuietly(apk);
        }
    }

    /** Removes any temporary downloaded update APKs from app-private cache. */
    static void cleanupCache(Context app) {
        File dir = updateDir(app);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                deleteQuietly(f);
            }
        }
    }

    /** Strips a leading 'v'/'V' from a tag name (e.g. "v4.3" -> "4.3"). */
    static String normalizeVersion(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1).trim();
        }
        return s;
    }

    /**
     * Compares dotted numeric version strings (e.g. "4.10" > "4.2.2" > "4.2", "4.4" > "4.4-beta1").
     * Returns positive if {@code a > b}, 0 if equal, negative if {@code a < b}.
     */
    static int compareVersions(String a, String b) {
        String na = stripBuild(normalizeVersion(a));
        String nb = stripBuild(normalizeVersion(b));
        int da = na.indexOf('-');
        int db = nb.indexOf('-');
        String coreA = da >= 0 ? na.substring(0, da) : na;
        String coreB = db >= 0 ? nb.substring(0, db) : nb;
        int[] pa = parseParts(coreA);
        int[] pb = parseParts(coreB);
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        String preA = da >= 0 ? na.substring(da + 1) : "";
        String preB = db >= 0 ? nb.substring(db + 1) : "";
        if (preA.isEmpty() && preB.isEmpty()) {
            return 0;
        }
        if (preA.isEmpty()) {
            return 1;
        }
        if (preB.isEmpty()) {
            return -1;
        }
        return preA.compareToIgnoreCase(preB);
    }

    /** Allows only HTTPS URLs hosted on GitHub or GitHub's release asset domains. */
    static boolean isAllowedUrl(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getRawUserInfo() != null) {
                return false;
            }
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                return false;
            }
            String host = uri.getHost();
            if (host == null) {
                return false;
            }
            URL parsed = new URL(url);
            if (!host.equalsIgnoreCase(parsed.getHost())) {
                return false;
            }
            String h = host.toLowerCase(Locale.ROOT);
            return "api.github.com".equals(h)
                    || "github.com".equals(h)
                    || h.endsWith(".github.com")
                    || h.endsWith(".githubusercontent.com");
        } catch (IllegalArgumentException | MalformedURLException e) {
            return false;
        }
    }

    /** Cleans Markdown release notes into a concise, readable dialog summary (<= 480 chars). */
    static String summarizeNotes(String body) {
        if (body == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        String[] lines = body.replace("\r\n", "\n").split("\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("```") || line.startsWith("A2:B5:")) {
                continue;
            }
            if (line.startsWith("### Install") || line.startsWith("**APK Signing")) {
                break;
            }
            if (line.startsWith("## ")) {
                continue;
            }
            if (line.startsWith("### ")) {
                line = line.substring(4).trim();
            } else if (line.startsWith("- ")) {
                line = "• " + line.substring(2).trim();
            }
            line = line.replace("**", "").replace("`", "");
            if (sb.length() > 0) {
                sb.append('\n');
            }
            if (sb.length() + line.length() > 460) {
                int remain = Math.max(0, 457 - sb.length());
                if (remain > 12) {
                    sb.append(line, 0, remain).append("…");
                }
                break;
            }
            sb.append(line);
        }
        return sb.toString().trim();
    }

    private static File updateDir(Context app) {
        return new File(app.getCacheDir(), "updates");
    }

    private static void verifyApkPackage(Context app, File apk) throws IOException {
        PackageInfo info = app.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        if (info == null || !app.getPackageName().equals(info.packageName)) {
            throw new IOException("Downloaded file is not a valid BatteryX APK");
        }
    }

    private static void commitInstallSession(Context app, File apk) throws IOException {
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        params.setSize(apk.length());
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = null;
        try {
            session = installer.openSession(sessionId);
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("BatteryX.apk", 0, apk.length())) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) {
                        out.write(buf, 0, n);
                    }
                }
                session.fsync(out);
            }
            Intent callback = new Intent(app, UpdateReceiver.class);
            callback.setAction(ACTION_INSTALL_RESULT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(app, sessionId, callback, flags);
            session.commit(pi.getIntentSender());
        } catch (IOException | RuntimeException e) {
            try {
                if (session != null) {
                    session.abandon();
                } else {
                    installer.abandonSession(sessionId);
                }
            } catch (Exception ignored) {
                // Best-effort cleanup of abandoned staging session.
            }
            throw e;
        } finally {
            if (session != null) {
                session.close();
            }
        }
    }

    private static String downloadVerified(String startUrl, File dest, String currentVersion) throws IOException {
        HttpURLConnection conn = openAllowedHttps(startUrl, "BatteryX/" + currentVersion, "application/octet-stream");
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("Download HTTP " + code);
            }
            MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            }
            long total = 0;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) {
                        continue;
                    }
                    total += n;
                    if (total > MAX_APK_BYTES) {
                        throw new IOException("APK exceeds size limit");
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            if (total < 1024) {
                throw new IOException("Downloaded file is too small");
            }
            return toHex(md.digest());
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openAllowedHttps(String startUrl, String userAgent, String accept)
            throws IOException {
        String current = startUrl;
        for (int hops = 0; hops <= MAX_REDIRECTS; hops++) {
            if (!isAllowedUrl(current)) {
                throw new IOException("Disallowed host: " + current);
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", userAgent);
                conn.setRequestProperty("Accept", accept);
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) {
                        throw new IOException("Empty redirect location");
                    }
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                return conn;
            } catch (IOException | RuntimeException e) {
                conn.disconnect();
                throw e;
            }
        }
        throw new IOException("Too many redirects");
    }

    private static String readText(InputStream in, int maxBytes) throws IOException {
        try (InputStream src = in) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = src.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("Response too large");
                }
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), UTF8);
        }
    }

    private static String stripBuild(String s) {
        if (s == null) {
            return "";
        }
        int plus = s.indexOf('+');
        return plus >= 0 ? s.substring(0, plus) : s;
    }

    private static int[] parseParts(String version) {
        if (version == null || version.isEmpty()) {
            return new int[0];
        }
        String core = stripBuild(version);
        int dash = core.indexOf('-');
        if (dash >= 0) {
            core = core.substring(0, dash);
        }
        String[] tokens = core.split("\\.");
        int[] out = new int[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            String t = tokens[i].trim();
            int val = 0;
            for (int j = 0; j < t.length(); j++) {
                char c = t.charAt(j);
                if (c < '0' || c > '9') {
                    break;
                }
                int d = c - '0';
                if (val > (Integer.MAX_VALUE - d) / 10) {
                    val = Integer.MAX_VALUE;
                    break;
                }
                val = val * 10 + d;
            }
            out[i] = val;
        }
        return out;
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
