package com.mirearpet;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dual-source OTA updater (LAN PC + GitHub Releases with China mirror fallbacks):
 * 1) Checks local PC server GET <pc_url>/api/info (instant LAN updates)
 * 2) Checks GitHub Releases API for nzz0991999-ai/xiaomi-rear-ai-pet (strictly matching online MiRearPet APK)
 * 3) Verifies the APK identity and update metadata before committing a PackageInstaller session.
 */
public final class AppUpdater {
    private static final String GITHUB_LATEST_RELEASE_API =
            "https://api.github.com/repos/nzz0991999-ai/xiaomi-rear-ai-pet/releases/latest";
    private static final String[] DOWNLOAD_MIRROR_PREFIXES = new String[]{
            "",
            "https://ghfast.top/",
            "https://gh-proxy.com/"
    };
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_CERT_SHA256 =
            "268b5590e868fb08bae7e0ac413564cd1ff88f5ccff74af9dbd0dc918e30db30";
    private static final int MAX_DOWNLOAD_BYTES = 32 * 1024 * 1024; // 32 MiB cap prevents OOM on bad responses

    public static final class UpdateInfo {
        public final boolean hasUpdate;
        public final long localVersionCode;
        public final String localVersionName;
        public final long remoteVersionCode;
        public final String remoteVersionName;
        public final String remoteSha256;
        public final String apkUrl;
        public final String source; // "lan" or "github"
        public final String error;

        public UpdateInfo(boolean hasUpdate, long localVersionCode, String localVersionName,
                          long remoteVersionCode, String remoteVersionName, String remoteSha256, String apkUrl,
                          String source, String error) {
            this.hasUpdate = hasUpdate;
            this.localVersionCode = localVersionCode;
            this.localVersionName = localVersionName;
            this.remoteVersionCode = remoteVersionCode;
            this.remoteVersionName = remoteVersionName;
            this.remoteSha256 = remoteSha256 != null ? remoteSha256 : "";
            this.apkUrl = apkUrl;
            this.source = source;
            this.error = error;
        }
    }

    public interface CheckCallback {
        void onResult(UpdateInfo info);
    }

    public interface InstallCallback {
        void onProgress(String statusText);
        void onDone(boolean ok, String detail);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    private static final ConcurrentHashMap<Integer, InstallCallback> INSTALL_CALLBACKS = new ConcurrentHashMap<>();
    private static final Set<String> INSTALLING_PACKAGES = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> PENDING_CONFIRMATIONS = ConcurrentHashMap.newKeySet();

    static void reportInstallProgress(int sessionId, String text) {
        InstallCallback callback = INSTALL_CALLBACKS.get(sessionId);
        if (callback == null) return;
        PENDING_CONFIRMATIONS.add(sessionId);
        callback.onProgress(text);
    }

    static boolean finishInstall(int sessionId, boolean ok, String detail) {
        PENDING_CONFIRMATIONS.remove(sessionId);
        InstallCallback callback = INSTALL_CALLBACKS.remove(sessionId);
        if (callback == null) return false;
        MAIN.post(() -> callback.onDone(ok, detail));
        return true;
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            hex.append(Character.forDigit((b & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(b & 0xf, 16));
        }
        return hex.toString();
    }

    private AppUpdater() {}

    public static long getLocalVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pi.getLongVersionCode();
            }
            //noinspection deprecation
            return pi.versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    public static String getLocalVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "0.0.0";
        } catch (Throwable t) {
            return "0.0.0";
        }
    }

    private static String normalizeBase(String baseUrl) {
        if (baseUrl == null) return "";
        String u = baseUrl.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static int compareSemver(String a, String b) {
        if (a == null) a = "0";
        if (b == null) b = "0";
        String ca = a.trim().replaceFirst("^[vV]", "");
        String cb = b.trim().replaceFirst("^[vV]", "");
        String[] pa = ca.split("\\.");
        String[] pb = cb.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int vb = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            String digits = s.replaceAll("[^0-9].*$", "");
            return digits.isEmpty() ? 0 : Integer.parseInt(digits);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isGitHubUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        return lower.startsWith("https://github.com/")
                || lower.startsWith("https://raw.githubusercontent.com/")
                || lower.startsWith("https://objects.githubusercontent.com/");
    }

    private static boolean isValidApkPayload(byte[] bytes) {
        return bytes != null && bytes.length >= 16384 && bytes[0] == 'P' && bytes[1] == 'K';
    }

    private static Signature[] extractSignatures(PackageInfo pi) {
        if (pi == null) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && pi.signingInfo != null) {
            SigningInfo si = pi.signingInfo;
            Signature[] sigs = si.hasMultipleSigners() ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
            if (sigs != null && sigs.length > 0) return sigs;
        }
        //noinspection deprecation
        return pi.signatures;
    }

    private static boolean signaturesOverlap(Signature[] a, Signature[] b) {
        if (a == null || b == null || a.length == 0 || b.length == 0) return false;
        for (Signature sa : a) {
            if (sa == null) continue;
            byte[] ba = sa.toByteArray();
            for (Signature sb : b) {
                if (sb != null && Arrays.equals(ba, sb.toByteArray())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Validates a downloaded APK payload using Android's own PackageManager archive parser:
     * - Verifies ZIP/PK header and full APK structure
     * - Verifies target package name matches
     * - Pins the official Shizuku signing certificate
     * - For self-updates, verifies the advertised hash, version and installed signer
     */
    private static String verifyApkCandidate(Context app, byte[] candidate, String targetPackage, UpdateInfo expected) {
        if (!isValidApkPayload(candidate)) {
            return "安装包头部校验异常（大小=" + (candidate != null ? candidate.length : 0) + "B）";
        }
        File tmp = null;
        try {
            if (expected != null && !expected.remoteSha256.isEmpty()
                    && !expected.remoteSha256.equals(sha256(candidate))) {
                return "APK SHA-256 校验失败，请重新检查更新";
            }
            tmp = File.createTempFile("ota_verify_", ".apk", app.getCacheDir());
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(candidate);
            }
            PackageManager pm = app.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo archive = pm.getPackageArchiveInfo(tmp.getAbsolutePath(), flags);
            if (archive == null || archive.packageName == null) {
                return "APK 解析失败（文件损坏或非有效安装包）";
            }
            if (targetPackage != null && !targetPackage.isEmpty() && !targetPackage.equals(archive.packageName)) {
                return "包名不匹配（期望=" + targetPackage + "，实际=" + archive.packageName + "）";
            }
            if (SHIZUKU_PACKAGE.equals(targetPackage)) {
                Signature[] archiveSignatures = extractSignatures(archive);
                if (archiveSignatures != null) {
                    for (Signature certificate : archiveSignatures) {
                        if (certificate != null && SHIZUKU_CERT_SHA256.equals(sha256(certificate.toByteArray()))) {
                            return null;
                        }
                    }
                }
                return "Shizuku 签名校验失败，安装包未通过官方 Rikka 证书验证";
            }
            if (app.getPackageName().equals(targetPackage)) {
                long localVc = getLocalVersionCode(app);
                long archiveVc = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                        ? archive.getLongVersionCode()
                        : archive.versionCode;
                long expectedVc = expected != null ? expected.remoteVersionCode : 0;
                String expectedVn = expected != null ? expected.remoteVersionName : "";
                if (expectedVc > 0) {
                    if (archiveVc != expectedVc || archiveVc <= localVc) {
                        return "安装包版本号不符（期望 code=" + expectedVc + "，实际=" + archiveVc
                                + "，当前=" + localVc + "）";
                    }
                } else {
                    if (archiveVc < localVc) {
                        return "安装包版本过旧（code=" + archiveVc + " < " + localVc + "）";
                    }
                    if (!expectedVn.isEmpty() && (archive.versionName == null
                            || compareSemver(archive.versionName, expectedVn) < 0)) {
                        return "版本号不符（期望>=" + expectedVn + "，实际=" + archive.versionName + "）";
                    }
                }
                PackageInfo installed = pm.getPackageInfo(app.getPackageName(), flags);
                Signature[] instSigs = extractSignatures(installed);
                Signature[] archSigs = extractSignatures(archive);
                if (!signaturesOverlap(instSigs, archSigs)) {
                    return "APK 签名证书与当前应用不一致，已拒绝";
                }
            }
            return null;
        } catch (Throwable t) {
            return "APK 校验异常: " + t.getMessage();
        } finally {
            if (tmp != null) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    public static void checkUpdateAsync(Context ctx, String baseUrl, CheckCallback cb) {
        final Context app = ctx.getApplicationContext();
        final String base = normalizeBase(baseUrl);
        final long localVc = getLocalVersionCode(app);
        final String localVn = getLocalVersionName(app);

        EXEC.execute(() -> {
            UpdateInfo best = null;
            String lastErr = "";

            // 1) Check local LAN PC server first (fastest, works offline)
            if (base.startsWith("http://") || base.startsWith("https://")) {
                try {
                    byte[] body = httpGetFollowRedirects(base + "/api/info", 2200, 2200, localVn);
                    JSONObject json = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    boolean apkAvailable = json.optBoolean("apk_available", false);
                    long remoteVc = json.optLong("apk_version_code", 0);
                    String remoteVn = json.optString("apk_version_name", "");
                    boolean hasUpdate = apkAvailable && (remoteVc > 0 ? remoteVc > localVc : compareSemver(remoteVn, localVn) > 0);
                    best = new UpdateInfo(hasUpdate, localVc, localVn, remoteVc, remoteVn, json.optString("apk_sha256", ""),
                            base + "/download/MiRearPet.apk", "lan", "");
                } catch (Throwable t) {
                    lastErr = String.valueOf(t.getMessage());
                }
            }

            // 2) Also check GitHub Releases so viewers always get author's latest release automatically!
            if (best == null || !best.hasUpdate) {
                try {
                    byte[] body = httpGetFollowRedirects(GITHUB_LATEST_RELEASE_API, 3500, 4500, localVn);
                    JSONObject rel = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    String tag = rel.optString("tag_name", "").replaceFirst("^[vV]", "");
                    String apkDownloadUrl = "";
                    JSONArray assets = rel.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.optJSONObject(i);
                            if (a == null) continue;
                            String name = a.optString("name", "");
                            String lower = name.toLowerCase(Locale.US);
                            if (lower.endsWith(".apk")
                                    && lower.contains("mirearpet")
                                    && !lower.contains("offline")) {
                                apkDownloadUrl = a.optString("browser_download_url", "");
                                break;
                            }
                        }
                    }
                    if (!tag.isEmpty() && !apkDownloadUrl.isEmpty() && compareSemver(tag, localVn) > 0) {
                        best = new UpdateInfo(true, localVc, localVn, 0, tag, "",
                                apkDownloadUrl, "github", "");
                    } else if (best == null && !tag.isEmpty()) {
                        best = new UpdateInfo(false, localVc, localVn, 0, tag, "", apkDownloadUrl, "github", "");
                    }
                } catch (Throwable t) {
                    if (lastErr.isEmpty()) lastErr = String.valueOf(t.getMessage());
                }
            }

            final UpdateInfo finalInfo = best != null
                    ? best
                    : new UpdateInfo(false, localVc, localVn, 0, "", "", "", "", lastErr);
            MAIN.post(() -> cb.onResult(finalInfo));
        });
    }

    public static void downloadAndInstallAsync(Activity activity, UpdateInfo info, InstallCallback cb) {
        installApkFromUrlAsync(activity, info.apkUrl, activity.getPackageName(), "v" + info.remoteVersionName, info, cb);
    }

    public static void installExternalApkAsync(Activity activity, String apkUrl, String targetPackage, String label, InstallCallback cb) {
        installApkFromUrlAsync(activity, apkUrl, targetPackage, label, null, cb);
    }

    private static void installApkFromUrlAsync(Activity activity, String apkUrl, String targetPackage, String label,
                                               UpdateInfo expected, InstallCallback cb) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!activity.getPackageManager().canRequestPackageInstalls()) {
                try {
                    Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(permIntent);
                } catch (Throwable ignored) {}
                cb.onDone(false, "请先开启「允许来自此来源的应用」，返回后再点一次即可安装");
                return;
            }
        }

        if (!INSTALLING_PACKAGES.add(targetPackage)) {
            cb.onDone(false, "此应用已有安装请求，请先完成系统安装确认");
            return;
        }
        InstallCallback trackedCallback = new InstallCallback() {
            @Override public void onProgress(String text) { cb.onProgress(text); }
            @Override public void onDone(boolean ok, String detail) {
                INSTALLING_PACKAGES.remove(targetPackage);
                cb.onDone(ok, detail);
            }
        };
        final Context app = activity.getApplicationContext();
        final String localVn = getLocalVersionName(app);
        cb.onProgress("正在下载 " + label + "...");
        DiagLog.log("Install", "下载安装包: " + apkUrl);

        EXEC.execute(() -> {
            PackageInstaller installer = null;
            PackageInstaller.Session session = null;
            int sessionId = -1;
            boolean committed = false;
            try {
                byte[] apkBytes = null;
                String lastErr = "";
                String[] prefixes = isGitHubUrl(apkUrl) ? DOWNLOAD_MIRROR_PREFIXES : new String[]{""};
                for (int i = 0; i < prefixes.length; i++) {
                    String prefix = prefixes[i];
                    String tryUrl = prefix.isEmpty() ? apkUrl : (prefix + apkUrl);
                    try {
                        if (i > 0) {
                            final int idx = i;
                            MAIN.post(() -> cb.onProgress("直连超时，切换加速镜像 " + idx + " 下载中..."));
                        }
                        byte[] candidate = httpGetFollowRedirects(tryUrl, 5000, 20000, localVn);
                        String verifyErr = verifyApkCandidate(app, candidate, targetPackage, expected);
                        if (verifyErr == null) {
                            apkBytes = candidate;
                            DiagLog.log("Install", "下载并校验成功 size=" + candidate.length
                                    + " via=" + (prefix.isEmpty() ? "direct" : prefix));
                            break;
                        }
                        DiagLog.log("Install", "候选镜像校验失败(" + (prefix.isEmpty() ? "direct" : prefix) + "): " + verifyErr);
                        lastErr = verifyErr;
                    } catch (Throwable t) {
                        lastErr = String.valueOf(t.getMessage());
                    }
                }
                if (apkBytes == null) {
                    throw new RuntimeException(lastErr.isEmpty() ? "下载失败，请检查网络" : lastErr);
                }

                final int kb = apkBytes.length / 1024;
                MAIN.post(() -> cb.onProgress("下载完成 (" + kb + " KB)，正在拉起安装..."));

                installer = app.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                if (targetPackage != null && !targetPackage.isEmpty()) {
                    params.setAppPackageName(targetPackage);
                }
                sessionId = installer.createSession(params);
                session = installer.openSession(sessionId);
                try (OutputStream out = session.openWrite("package.apk", 0, apkBytes.length)) {
                    out.write(apkBytes);
                    session.fsync(out);
                }

                Intent callbackIntent = new Intent(app, UpdateInstallReceiver.class);
                callbackIntent.setAction(UpdateInstallReceiver.ACTION_INSTALL_RESULT);
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    piFlags |= PendingIntent.FLAG_MUTABLE;
                }
                PendingIntent pi = PendingIntent.getBroadcast(app, sessionId, callbackIntent, piFlags);
                INSTALL_CALLBACKS.put(sessionId, trackedCallback);
                session.commit(pi.getIntentSender());
                committed = true;
                int callbackSessionId = sessionId;
                MAIN.post(() -> {
                    if (INSTALL_CALLBACKS.containsKey(callbackSessionId)
                            && !PENDING_CONFIRMATIONS.contains(callbackSessionId)) {
                        trackedCallback.onProgress("已提交安装请求，等待系统确认弹窗...");
                    }
                });
            } catch (Throwable t) {
                INSTALL_CALLBACKS.remove(sessionId);
                String err = "安装失败: " + t.getMessage();
                DiagLog.log("Install", err);
                MAIN.post(() -> trackedCallback.onDone(false, err));
            } finally {
                if (session != null) {
                    try { session.close(); } catch (Throwable ignored) {}
                }
                if (!committed && sessionId >= 0 && installer != null) {
                    try { installer.abandonSession(sessionId); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private static byte[] httpGetFollowRedirects(String targetUrl, int connectMs, int readMs, String localVn) throws Exception {
        URL url = new URL(targetUrl);
        HttpURLConnection conn = null;
        try {
            int redirects = 0;
            while (redirects < 6) {
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(connectMs);
                conn.setReadTimeout(readMs);
                conn.setRequestProperty("Accept", "application/vnd.github+json, */*");
                conn.setRequestProperty("User-Agent", "MiRearPet/" + localVn);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) throw new RuntimeException("重定向地址为空");
                    url = new URL(url, loc);
                    redirects++;
                    continue;
                }
                if (code != 200) {
                    throw new RuntimeException("HTTP " + code);
                }
                return readAll(conn.getInputStream());
            }
            throw new RuntimeException("重定向过多");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream is = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                total += n;
                if (total > MAX_DOWNLOAD_BYTES) {
                    throw new RuntimeException("响应体积超过上限(" + (MAX_DOWNLOAD_BYTES / (1024 * 1024)) + "MB)");
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }
}
