package com.mirearpet;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.Display;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import moe.shizuku.api.BinderContainer;
import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuApplication;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.ShizukuProvider;

/**
 * Zero-dependency Shizuku IPC bridge & Xiaomi Rear Display projection controller.
 */
public final class ShizukuBridge {
    public interface Listener {
        void onShizukuStateChanged();
    }

    public static final int REQ_PERMISSION = 1001;
    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    private static final String KEY_ATTACH_API_VERSION = "shizuku:attach-api-version";
    private static final String KEY_ATTACH_PACKAGE_NAME = "shizuku:attach-package-name";
    private static final String KEY_REPLY_UID = "shizuku:attach-reply-uid";
    private static final String KEY_REPLY_VERSION = "shizuku:attach-reply-version";
    private static final String KEY_REPLY_GRANTED = "shizuku:attach-reply-permission-granted";
    private static final String KEY_PERM_ALLOWED = "shizuku:request-permission-reply-allowed";

    private static volatile Context appContext;
    private static final Object BINDER_LOCK = new Object();
    private static volatile BinderConnection connection;
    private static long binderGeneration;
    private static volatile String lastError = "";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static final ExecutorService SHELL_IO = Executors.newCachedThreadPool(r -> daemonThread(r, "ShizukuShellIO"));
    private static final ScheduledExecutorService DAEMON_EXEC = Executors.newSingleThreadScheduledExecutor();
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    // KeepAlive state is owned exclusively by DAEMON_EXEC.
    private static KeepAliveHandle keepAlive;
    private static ScheduledFuture<?> keepAliveRestart;
    private static long keepAliveGeneration;
    private static long lastKeepAliveStartAt = -3000L;
    private static volatile boolean projectionInFlight = false;

    public static boolean isProjectionInFlight() {
        return projectionInFlight;
    }

    private static final class BinderConnection {
        final long gen;
        final IBinder binder;
        final IShizukuService service;
        final IBinder.DeathRecipient deathRecipient;
        volatile boolean permissionGranted;
        volatile int serverVersion = -1;
        volatile int serverUid = -1;
        private long permissionRevision;

        BinderConnection(long gen, IBinder binder) {
            this.gen = gen;
            this.binder = binder;
            this.service = IShizukuService.Stub.asInterface(binder);
            this.deathRecipient = () -> onBinderDied(this);
        }

        final IShizukuApplication.Stub callback = new IShizukuApplication.Stub() {
            @Override
            public void bindApplication(Bundle data) {
                synchronized (BINDER_LOCK) {
                    if (!isCurrent(BinderConnection.this) || data == null) return;
                    serverUid = data.getInt(KEY_REPLY_UID, serverUid);
                    serverVersion = data.getInt(KEY_REPLY_VERSION, serverVersion);
                    if (data.containsKey(KEY_REPLY_GRANTED)) {
                        permissionGranted = data.getBoolean(KEY_REPLY_GRANTED);
                        permissionRevision++;
                    }
                }
                notifyConnectionChanged(BinderConnection.this);
            }

            @Override
            public void dispatchRequestPermissionResult(int requestCode, Bundle data) {
                synchronized (BINDER_LOCK) {
                    if (!isCurrent(BinderConnection.this) || requestCode != REQ_PERMISSION || data == null) return;
                    permissionGranted = data.getBoolean(KEY_PERM_ALLOWED, false);
                    permissionRevision++;
                }
                notifyConnectionChanged(BinderConnection.this);
            }

            @Override
            public void showPermissionConfirmation(int requestUid, int requestPid, String requestPackageName, int requestCode) {
                // Only used by Shizuku manager itself.
            }
        };
    }

    private ShizukuBridge() {}

    public static void initContext(Context ctx) {
        if (ctx != null) {
            appContext = ctx.getApplicationContext();
        }
    }

    public static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) {
            LISTENERS.add(l);
        }
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    private static void notifyListeners() {
        MAIN.post(() -> {
            for (Listener l : LISTENERS) {
                try {
                    l.onShizukuStateChanged();
                } catch (Throwable ignored) {}
            }
        });
    }

    public static boolean isShizukuInstalled(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static boolean isCurrent(BinderConnection c) {
        BinderConnection active = connection;
        return c != null && active != null && active.gen == c.gen;
    }

    public static boolean isBinderAlive() {
        BinderConnection c = connection;
        return c != null && c.binder.isBinderAlive() && isCurrent(c);
    }

    public static boolean isPermissionGranted() {
        BinderConnection c = connection;
        return c != null && c.binder.isBinderAlive() && (c.permissionGranted || checkPermission(c)) && isCurrent(c);
    }

    private static boolean checkPermission(BinderConnection c) {
        long revision;
        synchronized (BINDER_LOCK) {
            if (!isCurrent(c)) return false;
            revision = c.permissionRevision;
        }
        try {
            boolean granted = c.service.checkSelfPermission();
            synchronized (BINDER_LOCK) {
                if (!isCurrent(c)) return false;
                if (revision == c.permissionRevision) c.permissionGranted = granted;
                return c.permissionGranted;
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    public static int getServerVersion() {
        BinderConnection c = connection;
        return c != null ? c.serverVersion : -1;
    }

    public static int getServerUid() {
        BinderConnection c = connection;
        return c != null ? c.serverUid : -1;
    }

    public static String getLastError() {
        return lastError;
    }

    private static void notifyConnectionChanged(BinderConnection c) {
        if (!isCurrent(c)) return;
        notifyListeners();
        DAEMON_EXEC.execute(() -> {
            if (!isCurrent(c)) return;
            if (keepAlive != null && keepAlive.binderGen != c.gen) stopRearKeepAliveInternal();
            if (c.permissionGranted) scheduleKeepAliveRestart();
        });
    }

    private static void unlinkDeathRecipient(BinderConnection c) {
        try {
            c.binder.unlinkToDeath(c.deathRecipient, 0);
        } catch (java.util.NoSuchElementException ignored) {}
    }

    private static void onBinderDied(BinderConnection c) {
        synchronized (BINDER_LOCK) {
            if (!isCurrent(c)) return;
            unlinkDeathRecipient(c);
            connection = null;
        }
        DAEMON_EXEC.execute(() -> {
            if (keepAlive != null && keepAlive.binderGen == c.gen) stopRearKeepAliveInternal();
        });
        notifyListeners();
    }

    public static void onBinderReceived(Context ctx, IBinder binder) {
        initContext(ctx);
        if (binder == null || !binder.isBinderAlive()) return;
        BinderConnection c;
        synchronized (BINDER_LOCK) {
            BinderConnection old = connection;
            if (old != null && old.binder.equals(binder)) return;
            if (old != null) unlinkDeathRecipient(old);
            c = new BinderConnection(++binderGeneration, binder);
            connection = c;
            lastError = "";
            try {
                binder.linkToDeath(c.deathRecipient, 0);
            } catch (Exception e) {
                onBinderDied(c);
                return;
            }
        }

        String error = "";
        try {
            Bundle args = new Bundle();
            args.putInt(KEY_ATTACH_API_VERSION, 13);
            args.putString(KEY_ATTACH_PACKAGE_NAME, ctx.getPackageName());
            c.service.attachApplication(c.callback, args);
        } catch (Exception t13) {
            try {
                c.service.attachApplicationV11(c.callback, ctx.getPackageName());
            } catch (Exception t11) {
                error = "attach 失败: " + t11.getMessage();
            }
        }
        try {
            int version = c.service.getVersion();
            int uid = c.service.getUid();
            synchronized (BINDER_LOCK) {
                if (!isCurrent(c)) return;
                c.serverVersion = version;
                c.serverUid = uid;
            }
        } catch (Exception t) {
            if (error.isEmpty()) error = "读取 Shizuku 版本失败: " + t.getMessage();
        }
        checkPermission(c);
        synchronized (BINDER_LOCK) {
            if (!isCurrent(c)) return;
            lastError = error;
        }
        notifyConnectionChanged(c);
    }

    /**
     * Actively pull binder from Shizuku Manager ContentProvider if push hasn't arrived yet.
     */
    public static boolean requestBinderFromManager(Context ctx) {
        initContext(ctx);
        if (isBinderAlive()) {
            isPermissionGranted();
            notifyListeners();
            return true;
        }
        try {
            Uri uri = Uri.parse("content://" + ShizukuProvider.MANAGER_AUTHORITY);
            Bundle reply = ctx.getContentResolver().call(uri, ShizukuProvider.METHOD_GET_BINDER, null, null);
            if (reply != null) {
                reply.setClassLoader(BinderContainer.class.getClassLoader());
                BinderContainer container = reply.getParcelable(ShizukuProvider.EXTRA_BINDER);
                if (container != null && container.binder != null && container.binder.pingBinder()) {
                    onBinderReceived(ctx, container.binder);
                    return true;
                }
            }
        } catch (Throwable t) {
            lastError = String.valueOf(t.getMessage());
        }
        notifyListeners();
        return false;
    }

    public static String requestPermission(Context ctx) {
        if (!isBinderAlive()) {
            requestBinderFromManager(ctx);
        }
        BinderConnection c = connection;
        if (c == null) {
            return "未连接到 Shizuku 服务，请先打开 Shizuku 确认正在运行";
        }
        try {
            if (checkPermission(c)) {
                notifyConnectionChanged(c);
                return "granted";
            }
            if (!isCurrent(c)) return "Shizuku 连接已变更，请重试";
            c.service.requestPermission(REQ_PERMISSION);
            return "requested";
        } catch (Exception t) {
            String error = "授权请求失败: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            synchronized (BINDER_LOCK) {
                if (isCurrent(c)) lastError = error;
            }
            notifyListeners();
            return error;
        }
    }

    public static final class ShellResult {
        public final boolean ok;
        public final int exitCode;
        public final String output;

        public ShellResult(boolean ok, int exitCode, String output) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void closeQuietly(Closeable stream) {
        if (stream != null) {
            try { stream.close(); } catch (Exception ignored) {}
        }
    }

    private static void destroyQuietly(IRemoteProcess proc) {
        if (proc != null) {
            try { proc.destroy(); } catch (Exception ignored) {}
        }
    }

    private static final class ShellPipes {
        private IRemoteProcess process;
        private final List<Closeable> streams = new ArrayList<>();
        private boolean closed;

        synchronized boolean registerProcess(IRemoteProcess proc) {
            if (closed) {
                SHELL_IO.execute(() -> destroyQuietly(proc));
                return false;
            }
            process = proc;
            return true;
        }

        synchronized <T extends Closeable> T registerStream(T stream) {
            if (stream == null) return null;
            if (closed) {
                SHELL_IO.execute(() -> closeQuietly(stream));
                return null;
            }
            streams.add(stream);
            return stream;
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            for (Closeable stream : streams) SHELL_IO.execute(() -> closeQuietly(stream));
            streams.clear();
            IRemoteProcess proc = process;
            process = null;
            SHELL_IO.execute(() -> destroyQuietly(proc));
        }
    }

    private static String drainBounded(InputStream stream) throws Exception {
        if (stream == null) return "";
        final int cap = 128 * 1024;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = stream.read(buffer)) != -1;) {
            output.write(buffer, 0, Math.min(n, cap - output.size()));
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    public static ShellResult runShellSync(String[] cmd) {
        return runShellSync(cmd, 15000L);
    }

    public static ShellResult runShellSync(String[] cmd, long timeoutMs) {
        return runShellSync(cmd, timeoutMs, () -> true);
    }

    private static ShellResult runShellSync(String[] cmd, long timeoutMs, BooleanSupplier allowed) {
        BinderConnection c = connection;
        if (c == null || !c.binder.isBinderAlive()) {
            return new ShellResult(false, -1, "Shizuku 未连接");
        }
        ShellPipes pipes = new ShellPipes();
        Future<ShellResult> work = SHELL_IO.submit(() -> {
            if (!isCurrent(c)) return new ShellResult(false, -1, "Shizuku 连接已变更");
            if (!allowed.getAsBoolean()) return new ShellResult(false, -1, "守护状态已变更");
            IRemoteProcess proc = c.service.newProcess(cmd, null, null);
            if (proc == null) return new ShellResult(false, -1, "newProcess 返回空");
            if (!pipes.registerProcess(proc)) return new ShellResult(false, -1, "Shizuku 命令已取消");
            ParcelFileDescriptor inputFd = proc.getInputStream();
            InputStream stdout = pipes.registerStream(inputFd != null
                    ? new ParcelFileDescriptor.AutoCloseInputStream(inputFd) : null);
            Future<String> output = SHELL_IO.submit(() -> drainBounded(stdout));
            ParcelFileDescriptor errorFd = proc.getErrorStream();
            InputStream stderr = pipes.registerStream(errorFd != null
                    ? new ParcelFileDescriptor.AutoCloseInputStream(errorFd) : null);
            Future<String> errors = SHELL_IO.submit(() -> drainBounded(stderr));
            try {
                int code = proc.waitFor();
                return new ShellResult(code == 0, code, (output.get() + "\n" + errors.get()).trim());
            } finally {
                output.cancel(true);
                errors.cancel(true);
            }
        });
        try {
            return work.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return new ShellResult(false, -1, "Shizuku 命令超时 (" + timeoutMs + " ms)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ShellResult(false, -1, "Shizuku 命令已中断");
        } catch (Exception e) {
            return new ShellResult(false, -1, String.valueOf(e.getCause() != null ? e.getCause() : e));
        } finally {
            work.cancel(true);
            // Binder calls and pipe shutdown can block independently of the caller's deadline.
            pipes.close();
        }
    }

    public static List<Display> getSecondaryDisplays(Context ctx) {
        List<Display> list = new ArrayList<>();
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return list;
        for (Display d : dm.getDisplays()) {
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY) {
                list.add(d);
            }
        }
        return list;
    }

    public static int detectRearDisplayId(Context ctx) {
        List<Display> secs = getSecondaryDisplays(ctx);
        if (secs.isEmpty()) {
            return 1; // Xiaomi rear screen default displayId
        }
        // First pass: strongly prefer physical built-in rear screen (displayId == 1 with rear dimensions)
        for (Display d : secs) {
            if (d.getDisplayId() == 1) {
                Display.Mode mode = d.getMode();
                int w = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                int h = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                if (w >= 600 && w <= 1300 && h >= 350 && h <= 850) {
                    return 1;
                }
            }
        }
        // Second pass: any non-private display matching Xiaomi rear screen dimensions (~904x572 or 976x596)
        for (Display d : secs) {
            if ((d.getFlags() & Display.FLAG_PRIVATE) != 0) continue;
            Display.Mode mode = d.getMode();
            int w = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
            int h = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
            if (w >= 700 && w <= 1200 && h >= 400 && h <= 800) {
                return d.getDisplayId();
            }
        }
        return secs.get(0).getDisplayId();
    }

    public static int getDisplayState(Context ctx, int displayId) {
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return Display.STATE_UNKNOWN;
        Display d = dm.getDisplay(displayId);
        return d != null ? d.getState() : Display.STATE_UNKNOWN;
    }

    public static boolean isDisplayAwake(Context ctx, int displayId) {
        int state = getDisplayState(ctx, displayId);
        return state == Display.STATE_ON
                || state == Display.STATE_DOZE
                || state == Display.STATE_DOZE_SUSPEND
                || state == Display.STATE_ON_SUSPEND;
    }

    public static boolean isDisplayDefinitelyOff(Context ctx, int displayId) {
        return getDisplayState(ctx, displayId) == Display.STATE_OFF;
    }

    public static int getDisplayRotation(Context ctx, int displayId) {
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return -1;
        Display d = dm.getDisplay(displayId);
        return d != null ? d.getRotation() : -1;
    }

    public static boolean isDisplayNaturalPortrait(Context ctx, int displayId) {
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return true;
        Display d = dm.getDisplay(displayId);
        if (d == null) return true;
        Display.Mode mode = d.getMode();
        if (mode == null) return true;
        return mode.getPhysicalHeight() > mode.getPhysicalWidth();
    }

    public static boolean isLandscapeRotation(boolean naturalIsPortrait, int rot) {
        if (rot < 0 || rot > 3) return false;
        return naturalIsPortrait ? (rot == 1 || rot == 3) : (rot == 0 || rot == 2);
    }

    /**
     * Captures Xiaomi SubScreenLauncher's upright rotation on Display 1 BEFORE our pet occupies it,
     * and caches it in SharedPreferences so RearPetActivity can auto-align on every model & OS version.
     */
    public static int captureOfficialRearRotation(Context ctx, int displayId) {
        if (ctx == null || displayId <= 0) return -1;
        android.content.SharedPreferences sp = ctx.getSharedPreferences(RearPetActivity.PREFS_NAME, Context.MODE_PRIVATE);
        int cached = sp.getInt("official_rear_rot", -1);
        if (RearPetActivity.hasRearInstance() && RearPetActivity.activeDisplayId == displayId) {
            return cached;
        }
        int rot = getDisplayRotation(ctx, displayId);
        boolean natPort = isDisplayNaturalPortrait(ctx, displayId);
        if (isLandscapeRotation(natPort, rot)) {
            if (rot != cached) {
                sp.edit().putInt("official_rear_rot", rot).apply();
                DiagLog.log("Bridge", "记录官方背屏正方向 rot=" + rot + " natPort=" + natPort);
            }
            return rot;
        }
        return cached;
    }

    public interface LaunchCallback {
        void onComplete(boolean ok, String detail);
    }

    /**
     * Launches RearPetActivity onto Xiaomi's rear display (displayId) via Shizuku.
     */
    public static void launchOnRearDisplay(Context ctx, String url, int displayId, LaunchCallback cb) {
        synchronized (ShizukuBridge.class) {
            if (projectionInFlight) {
                postCallback(cb, false, "正在投射到背屏，请稍候...");
                return;
            }
            projectionInFlight = true;
        }
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            try {
                if (!isBinderAlive()) {
                    requestBinderFromManager(app);
                }
                if (isBinderAlive() && isPermissionGranted()) {
                    String apkPath = app.getApplicationInfo().sourceDir;
                    if (RearPetActivity.hasRearInstance()) {
                        DiagLog.log("Bridge", "检测到已有背屏实例，自动先安全撤回再重新投射");
                        String[] wdCmd = new String[]{
                                "sh", "-c",
                                "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.RearShellHelper withdraw \"$2\"",
                                "_",
                                apkPath,
                                app.getPackageName()
                        };
                        ShellResult wdRes = runShellSync(wdCmd, 10000L);
                        DiagLog.log("Helper", "auto-withdraw exit=" + wdRes.exitCode + "\n" + wdRes.output);
                        RearPetActivity.finishRearInstanceIfRunning();
                        try { Thread.sleep(550); } catch (InterruptedException ignored) {}
                    }
                    // Capture Xiaomi's native SubScreenLauncher upright rotation right before projecting!
                    captureOfficialRearRotation(app, displayId);

                    String[] helperCmd = new String[]{
                            "sh", "-c",
                            "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.RearShellHelper project \"$2\" \"$3\" \"$4\"",
                            "_",
                            apkPath,
                            app.getPackageName(),
                            String.valueOf(displayId),
                            url
                    };
                    DiagLog.log("Bridge", "launchOnRearDisplay start displayId=" + displayId + " url=" + url);
                    long previousReadySeq = RearPetActivity.getRearReadySeq();
                    ShellResult helperRes = runShellSync(helperCmd, 20000L);
                    DiagLog.log("Helper", "exit=" + helperRes.exitCode + "\n" + helperRes.output);
                    if (helperRes.ok && helperRes.output.contains("OK:")) {
                        if (!awaitRearReady(displayId, previousReadySeq)) {
                            RearPetActivity.finishRearInstanceIfRunning();
                            postCallback(cb, false, "系统已移动背屏任务，但桌宠未在目标屏就绪，请重试");
                            return;
                        }
                        RearGuardService.notifyFreshProjection();
                        postCallback(cb, true, "已成功投送到妙享背屏 (displayId=" + displayId + ")，翻到背面看看吧！");
                        return;
                    }
                    String diag = helperRes.output == null ? "" : helperRes.output.trim();
                    if (diag.contains("FAIL:still_visible_on_front")) {
                        postCallback(cb, false, "系统阻止了主屏切换，请重试一次或开启本应用「后台弹出界面」权限");
                    } else {
                        postCallback(cb, false, "背屏投射未成功（" + (diag.isEmpty() ? "请重试" : diag) + "）");
                    }
                    return;
                }

                postCallback(cb, false, "请先启动并授权 Shizuku，再点击「一键投到妙享背屏」");
            } finally {
                projectionInFlight = false;
            }
        });
    }

    private static boolean awaitRearReady(int displayId, long previousReadySeq) {
        long deadline = SystemClock.elapsedRealtime() + 1000L;
        do {
            if (RearPetActivity.getRearReadySeq() > previousReadySeq && RearPetActivity.hasRearInstance()
                    && RearPetActivity.activeDisplayId == displayId && RearPetActivity.isRearReady()) return true;
            SystemClock.sleep(50L);
        } while (SystemClock.elapsedRealtime() < deadline);
        return false;
    }

    /**
     * Silent background guard restore (strictly Display-1-only in-place refront).
     */
    public static void guardRepinOnRearDisplay(Context ctx, String url, int displayId, long guardGen,
                                              boolean force, LaunchCallback cb) {
        final Context app = ctx.getApplicationContext();
        BooleanSupplier allowed = () -> force || RearGuardService.canAutoGuardRun(guardGen);
        EXEC.execute(() -> {
            if (!allowed.getAsBoolean()) {
                postCallback(cb, false, "守护状态已变更");
                return;
            }
            if (!isBinderAlive()) {
                requestBinderFromManager(app);
            }
            if (!isBinderAlive() || !isPermissionGranted()) {
                postCallback(cb, false, "Shizuku 未授权或未连接");
                return;
            }
            String apkPath = app.getApplicationInfo().sourceDir;
            String[] helperCmd = new String[]{
                    "sh", "-c",
                    "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.RearShellHelper guard_repin \"$2\" \"$3\" \"$4\"",
                    "_",
                    apkPath,
                    app.getPackageName(),
                    String.valueOf(displayId),
                    url
            };
            ShellResult res = runShellSync(helperCmd, 12000L, allowed);
            String out = res.output == null ? "" : res.output.trim();
            if (!out.contains("OK:already_on_rear")) {
                DiagLog.log("Guard", "guard_repin exit=" + res.exitCode + " " + out);
            }
            postCallback(cb, res.ok && out.contains("OK:"), out);
        });
    }

    /**
     * Collects read-only display & WindowManager diagnostics without launching or moving any activity.
     */
    public static void collectDiagnostics(Context ctx, LaunchCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            if (!isBinderAlive()) {
                requestBinderFromManager(app);
            }
            if (!isBinderAlive() || !isPermissionGranted()) {
                DiagLog.log("Diag", "Shizuku 未授权或未连接");
                postCallback(cb, false, "Shizuku 未授权或未连接");
                return;
            }
            String apkPath = app.getApplicationInfo().sourceDir;
            String[] cmd = new String[]{
                    "sh", "-c",
                    "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.RearShellHelper diag \"$2\"",
                    "_",
                    apkPath,
                    app.getPackageName()
            };
            ShellResult res = runShellSync(cmd, 12000L);
            DiagLog.log("Diag", "exit=" + res.exitCode + "\n" + res.output);
            postCallback(cb, res.ok, res.ok ? "已采集系统屏幕与任务诊断日志" : "采集失败: " + res.output);
        });
    }

    /**
     * Starts a persistent privileged shell daemon that holds a Display-1-only SCREEN_BRIGHT_WAKE_LOCK
     * and responds instantly to "refront" / "wake" commands when the front screen locks.
     */
    public static void startRearKeepAlive(Context ctx, int displayId) {
        initContext(ctx);
        DAEMON_EXEC.execute(() -> {
            if (!RearGuardService.isRunning || RearGuardService.getGuardDisplayId() != displayId) return;
            cancelKeepAliveRestart();
            if (keepAlive != null && keepAlive.displayId == displayId) return;
            stopRearKeepAliveInternal();
            if (!isBinderAlive()) requestBinderFromManager(appContext);
            startRearKeepAliveInternal(appContext, displayId);
        });
    }

    private static final class KeepAliveHandle {
        final long gen;
        final long binderGen;
        final IRemoteProcess proc;
        final OutputStream stdinStream;
        final InputStream stdoutStream;
        final InputStream stderrStream;
        final int displayId;
        boolean lockPaused;

        KeepAliveHandle(long gen, long binderGen, IRemoteProcess proc, OutputStream stdinStream,
                        InputStream stdoutStream, InputStream stderrStream, int displayId) {
            this.gen = gen;
            this.binderGen = binderGen;
            this.proc = proc;
            this.stdinStream = stdinStream;
            this.stdoutStream = stdoutStream;
            this.stderrStream = stderrStream;
            this.displayId = displayId;
        }
    }

    private static InputStream openInputPipe(ParcelFileDescriptor fd) {
        return fd != null ? new ParcelFileDescriptor.AutoCloseInputStream(fd) : null;
    }

    private static void startRearKeepAliveInternal(Context app, int displayId) {
        BinderConnection c = connection;
        if (app == null || c == null || !c.binder.isBinderAlive() || !isPermissionGranted() || !isCurrent(c)) return;
        lastKeepAliveStartAt = SystemClock.elapsedRealtime();
        IRemoteProcess proc = null;
        OutputStream stdin = null;
        InputStream stdout = null;
        InputStream stderr = null;
        try {
            String[] cmd = new String[]{
                    "sh", "-c",
                    "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.RearShellHelper keepalive \"$2\" \"$3\"",
                    "_", app.getApplicationInfo().sourceDir, app.getPackageName(), String.valueOf(displayId)
            };
            proc = c.service.newProcess(cmd, null, null);
            if (proc == null) throw new IllegalStateException("newProcess 返回空");
            ParcelFileDescriptor fd = proc.getOutputStream();
            if (fd == null) throw new IllegalStateException("守护进程命令管道不可用");
            stdin = new ParcelFileDescriptor.AutoCloseOutputStream(fd);
            stdout = openInputPipe(proc.getInputStream());
            if (stdout == null) throw new IllegalStateException("守护进程输出管道不可用");
            stderr = openInputPipe(proc.getErrorStream());
            if (!isCurrent(c) || !RearGuardService.isRunning) throw new IllegalStateException("守护状态已变更");
            KeepAliveHandle handle = new KeepAliveHandle(++keepAliveGeneration, c.gen, proc, stdin, stdout, stderr, displayId);
            keepAlive = handle;
            daemonThread(() -> readKeepAlive(handle), "KeepAliveReader").start();
            if (stderr != null) {
                daemonThread(() -> {
                    try { drainBounded(handle.stderrStream); } catch (Exception ignored) {}
                }, "KeepAliveStderr").start();
            }
            syncKeepAliveCameraState(handle);
            DiagLog.log("KeepAlive", "已启动背屏常亮守护进程 (displayId=" + displayId + ")");
        } catch (Exception t) {
            if (keepAlive != null && keepAlive.proc == proc) {
                stopRearKeepAliveInternal();
            } else {
                closeQuietly(stdin);
                closeQuietly(stdout);
                closeQuietly(stderr);
                destroyQuietly(proc);
            }
            DiagLog.log("KeepAlive", "启动失败: " + t.getMessage());
            scheduleKeepAliveRestart();
        }
    }

    private static void readKeepAlive(KeepAliveHandle handle) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(handle.stdoutStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) DiagLog.log("KeepAlive", line);
        } catch (Exception ignored) {
        } finally {
            DAEMON_EXEC.execute(() -> {
                if (keepAlive == null || keepAlive.gen != handle.gen) return;
                DiagLog.log("KeepAlive", "背屏常亮守护进程已退出");
                closeKeepAlive(false);
                scheduleKeepAliveRestart();
            });
        }
    }

    private static void cancelKeepAliveRestart() {
        if (keepAliveRestart != null) {
            keepAliveRestart.cancel(false);
            keepAliveRestart = null;
        }
    }

    private static void scheduleKeepAliveRestart() {
        if (keepAlive != null || keepAliveRestart != null || !RearGuardService.isRunning
                || !isBinderAlive() || !isPermissionGranted()) return;
        long delayMs = Math.max(0L, lastKeepAliveStartAt + 3000L - SystemClock.elapsedRealtime());
        keepAliveRestart = DAEMON_EXEC.schedule(() -> {
            keepAliveRestart = null;
            if (keepAlive == null && RearGuardService.isRunning && isBinderAlive() && isPermissionGranted()) {
                startRearKeepAliveInternal(appContext, RearGuardService.getGuardDisplayId());
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static void writeKeepAliveCommand(KeepAliveHandle handle, String cmd) throws java.io.IOException {
        handle.stdinStream.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
        handle.stdinStream.flush();
    }

    private static void syncKeepAliveCameraState(KeepAliveHandle handle) throws java.io.IOException {
        boolean pause = RearGuardService.isCameraBusy();
        if (handle.lockPaused != pause) {
            writeKeepAliveCommand(handle, pause ? "pause_lock" : "resume_lock");
            handle.lockPaused = pause;
        }
    }

    public static void sendKeepAliveCommand(String cmd) {
        sendKeepAliveCommand(cmd, -1, false);
    }

    public static void sendKeepAliveCommand(String cmd, long guardGen, boolean force) {
        boolean refront = "refront".equals(cmd);
        BooleanSupplier allowed = () -> RearGuardService.isRunning
                && (!refront || force || RearGuardService.canAutoGuardRun(guardGen));
        DAEMON_EXEC.execute(() -> {
            if (!allowed.getAsBoolean()) return;
            if (keepAlive == null) {
                scheduleKeepAliveRestart();
                return;
            }
            try {
                if ("pause_lock".equals(cmd) || "resume_lock".equals(cmd)) {
                    syncKeepAliveCameraState(keepAlive);
                } else if (allowed.getAsBoolean()) {
                    writeKeepAliveCommand(keepAlive, cmd);
                }
            } catch (Exception t) {
                DiagLog.log("KeepAlive", "发送指令失败(" + cmd + "): " + t.getMessage());
                closeKeepAlive(false);
                scheduleKeepAliveRestart();
            }
        });
    }

    public static void stopRearKeepAlive() {
        DAEMON_EXEC.execute(() -> {
            cancelKeepAliveRestart();
            stopRearKeepAliveInternal();
        });
    }

    private static void stopRearKeepAliveInternal() {
        closeKeepAlive(true);
    }

    private static void closeKeepAlive(boolean sendQuit) {
        KeepAliveHandle handle = keepAlive;
        keepAlive = null;
        if (handle == null) return;
        try {
            if (sendQuit) writeKeepAliveCommand(handle, "quit");
        } catch (Exception ignored) {
        } finally {
            closeQuietly(handle.stdinStream);
            closeQuietly(handle.stdoutStream);
            closeQuietly(handle.stderrStream);
            destroyQuietly(handle.proc);
        }
    }

    /**
     * Wakes ONLY the target rear display (displayId=1) without waking or touching Display 0.
     */
    public static void wakeRearDisplayOnly(Context ctx, int displayId) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            if (!isBinderAlive()) {
                requestBinderFromManager(app);
            }
            if (!isBinderAlive() || !isPermissionGranted()) return;
            String apkPath = app.getApplicationInfo().sourceDir;
            String[] cmd = new String[]{
                    "sh", "-c",
                    "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.RearShellHelper wake \"$2\" \"$3\"",
                    "_",
                    apkPath,
                    app.getPackageName(),
                    String.valueOf(displayId)
            };
            ShellResult res = runShellSync(cmd, 10000L);
            DiagLog.log("Wake", "wakeDisplay(" + displayId + ") exit=" + res.exitCode + " " + res.output);
        });
    }

    /**
     * Safely removes RearPetActivity directly on Display 1 without bouncing/flashing it onto Display 0.
     */
    public static void withdrawFromRearDisplay(Context ctx, LaunchCallback cb) {
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            DiagLog.log("Bridge", "withdrawFromRearDisplay start");
            if (!isBinderAlive()) {
                requestBinderFromManager(app);
            }
            if (isBinderAlive() && isPermissionGranted()) {
                String apkPath = app.getApplicationInfo().sourceDir;
                String[] helperCmd = new String[]{
                        "sh", "-c",
                        "CLASSPATH=\"$1\" exec /system/bin/app_process /system/bin com.mirearpet.RearShellHelper withdraw \"$2\"",
                        "_",
                        apkPath,
                        app.getPackageName()
                };
                ShellResult res = runShellSync(helperCmd, 10000L);
                String out = res.output == null ? "" : res.output.trim();
                DiagLog.log("Helper", "withdraw exit=" + res.exitCode + "\n" + out);
                boolean helperOk = res.ok && out.contains("OK:");
                MAIN.post(() -> {
                    RearPetActivity.finishRearInstanceIfRunning();
                    if (cb != null) {
                        if (helperOk) {
                            cb.onComplete(true, "已安全撤回并关闭背屏桌宠");
                        } else {
                            cb.onComplete(false, "撤回背屏任务未确认完成，已尝试关闭本地实例（"
                                    + (out.isEmpty() ? ("exit=" + res.exitCode) : out) + "）");
                        }
                    }
                });
                return;
            }
            boolean hadLocal = RearPetActivity.hasRearInstance();
            MAIN.post(() -> {
                RearPetActivity.finishRearInstanceIfRunning();
                if (cb != null) {
                    cb.onComplete(true, hadLocal ? "已关闭本地背屏桌宠实例" : "当前未运行背屏桌宠");
                }
            });
        });
    }

    private static boolean tryStandardDisplayLaunch(Context ctx, String url, int displayId) {
        try {
            Intent intent = new Intent(ctx, RearPetActivity.class);
            intent.putExtra("url", url);
            intent.putExtra("rear_mode", true);
            intent.putExtra("target_display", displayId);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(displayId);
                ctx.startActivity(intent, opts.toBundle());
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void postCallback(LaunchCallback cb, boolean ok, String detail) {
        if (cb == null) return;
        MAIN.post(() -> cb.onComplete(ok, detail));
    }
}
