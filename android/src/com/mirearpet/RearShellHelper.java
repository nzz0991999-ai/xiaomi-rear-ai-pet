package com.mirearpet;

import android.content.ComponentName;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * Privileged shell-process helper executed via Shizuku's newProcess + app_process.
 * Emits detailed step-by-step LOG lines to stdout for real-device debugging.
 */
public final class RearShellHelper {

    private static final class TaskInfo {
        final int rootId;
        final int displayId;
        final boolean visible;
        final String topComponent;
        final int childCount;

        TaskInfo(int rootId, int displayId, boolean visible, String topComponent, int childCount) {
            this.rootId = rootId;
            this.displayId = displayId;
            this.visible = visible;
            this.topComponent = topComponent;
            this.childCount = childCount;
        }
    }

    public static void main(String[] args) {
        try {
            try {
                Looper.prepareMainLooper();
            } catch (Throwable ignored) {}

            if (args == null || args.length < 2) {
                System.out.println("FAIL:invalid_args");
                System.exit(2);
            }

            String mode = args[0];
            String pkg = args[1];
            System.out.println("LOG:start mode=" + mode + " pkg=" + pkg + " uid=" + android.os.Process.myUid());

            Class<?> atmClass = Class.forName("android.app.IActivityTaskManager");
            IBinder atmBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity_task");
            Object atm = Class.forName("android.app.IActivityTaskManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, atmBinder);
            if (atm == null) {
                System.out.println("FAIL:atm_null");
                System.exit(1);
            }

            Method getRoots = atmClass.getMethod("getAllRootTaskInfos");
            Method moveRoot = atmClass.getMethod("moveRootTaskToDisplay", int.class, int.class);

            if ("diag".equals(mode)) {
                dumpEnvironment(atm, getRoots, pkg);
                System.out.println("OK:diag");
                System.exit(0);
            }

            if ("withdraw".equals(mode)) {
                handleWithdraw(atm, atmClass, getRoots, moveRoot, pkg);
                return;
            }

            if ("wake".equals(mode)) {
                int targetDisp = args.length >= 3 ? Integer.parseInt(args[2]) : 1;
                wakeDisplay(targetDisp);
                System.out.println("OK:woke:display=" + targetDisp);
                System.exit(0);
            }

            if ("keepalive".equals(mode)) {
                int targetDisp = args.length >= 3 ? Integer.parseInt(args[2]) : 1;
                handleKeepAlive(atm, atmClass, getRoots, moveRoot, pkg, targetDisp);
                return;
            }

            if ("guard_repin".equals(mode)) {
                if (args.length < 4) {
                    System.out.println("FAIL:invalid_args");
                    System.exit(2);
                }
                int displayId = Integer.parseInt(args[2]);
                String url = args[3];
                handleGuardRepin(atm, atmClass, getRoots, moveRoot, pkg, displayId, url);
                return;
            }

            if (!"project".equals(mode) || args.length < 4) {
                System.out.println("FAIL:invalid_args");
                System.exit(2);
            }

            int displayId = Integer.parseInt(args[2]);
            String url = args[3];
            handleProject(atm, atmClass, getRoots, moveRoot, pkg, displayId, url);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("FAIL:exception:" + cause.getClass().getSimpleName() + ":" + oneLine(String.valueOf(cause.getMessage())));
            System.exit(1);
        }
    }

    private static void dumpEnvironment(Object atm, Method getRoots, String pkg) throws Exception {
        dumpRoots("snapshot", atm, getRoots, pkg);
        String disp = runCmd("sh", "-c",
                "dumpsys display | grep -E 'mState=|DisplayDeviceInfo\\{|DisplayViewport\\{' | head -n 20");
        System.out.println("LOG:displays=" + oneLine(disp, 500));
        String win = runCmd("sh", "-c",
                "dumpsys window displays | grep -E 'Display: mDisplayId=|mCurrentFocus=|mFocusedApp=|Window\\{.*(" + pkg + "|subscreen)' | head -n 25");
        System.out.println("LOG:windows=" + oneLine(win, 600));
    }

    private static void dumpRoots(String label, Object atm, Method getRoots, String pkg) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) {
            System.out.println("LOG:roots_" + label + "=null");
            return;
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int rootId = type.getField("taskId").getInt(root);
            int dId = type.getField("displayId").getInt(root);
            boolean vis = type.getField("visible").getBoolean(root);
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String topStr = top != null ? top.flattenToShortString() : "null";
            String[] names = (String[]) type.getField("childTaskNames").get(root);
            int nChildren = names != null ? names.length : 0;
            boolean relevant = vis || dId != 0 || topStr.contains(pkg) || topStr.contains("subscreen");
            if (relevant && count < 12) {
                sb.append("{id=").append(rootId)
                        .append(",d=").append(dId)
                        .append(",vis=").append(vis)
                        .append(",ch=").append(nChildren)
                        .append(",top=").append(topStr)
                        .append("} ");
                count++;
            }
        }
        System.out.println("LOG:roots_" + label + "(total=" + roots.size() + ")=" + sb.toString().trim());
    }

    /**
     * Persistent shell daemon held while Guard Mode is enabled:
     * 1) Acquires a rear-display-only SCREEN_BRIGHT_WAKE_LOCK on displayId=1
     *    so locking Display 0 does NOT automatically blank Display 1.
     * 2) Listens on stdin for "refront" / "wake" / "pause_lock" / "resume_lock" / "quit" commands with 0% idle CPU.
     */
    private static void handleKeepAlive(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                        String pkg, int displayId) {
        Object power = null;
        Method acquireMethod = null;
        Method releaseMethod = null;
        android.os.Binder wakeToken = new android.os.Binder();
        boolean lockHeld = false;
        boolean cameraPaused = false;
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder powerBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "power");
            Class<?> powerApi = Class.forName("android.os.IPowerManager");
            power = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, powerBinder);
            releaseMethod = powerApi.getMethod("releaseWakeLock", IBinder.class, int.class);

            // Find acquireWakeLock matching Android 14/15/16/17 signature with displayId parameter
            for (Method m : powerApi.getMethods()) {
                if ("acquireWakeLock".equals(m.getName())) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length == 8 && pts[0] == IBinder.class && pts[1] == int.class && pts[6] == int.class) {
                        acquireMethod = m;
                        break;
                    }
                }
            }
            if (acquireMethod != null) {
                acquireMethod.invoke(power, wakeToken,
                        android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                        "MiRearPet::rear-screen-on",
                        "com.android.shell",
                        null, null, displayId, null);
                lockHeld = true;
                System.out.println("LOG:rear_wakelock=ACQUIRED displayId=" + displayId);
            } else {
                StringBuilder sigs = new StringBuilder();
                for (Method m : powerApi.getMethods()) {
                    if ("acquireWakeLock".equals(m.getName())) {
                        sigs.append(m.getParameterCount()).append("args ");
                    }
                }
                System.out.println("LOG:rear_wakelock=NO_MATCH sigs=" + sigs.toString().trim());
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("LOG:rear_wakelock=ERR:" + c.getClass().getSimpleName() + ":" + oneLine(String.valueOf(c.getMessage()), 160));
        }
        System.out.flush();

        try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in))) {
            String line;
            while ((line = br.readLine()) != null) {
                String cmd = line.trim();
                if ("quit".equals(cmd)) break;
                if ("pause_lock".equals(cmd)) {
                    cameraPaused = true;
                    if (lockHeld && power != null && releaseMethod != null) {
                        try {
                            releaseMethod.invoke(power, wakeToken, 0);
                            lockHeld = false;
                            System.out.println("LOG:rear_wakelock=PAUSED_FOR_CAMERA");
                        } catch (Throwable t) {
                            System.out.println("LOG:rear_wakelock_pause_err=" + oneLine(String.valueOf(t.getMessage()), 120));
                        }
                    }
                    System.out.flush();
                } else if ("resume_lock".equals(cmd)) {
                    cameraPaused = false;
                    if (!lockHeld && power != null && acquireMethod != null) {
                        try {
                            acquireMethod.invoke(power, wakeToken,
                                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                                    "MiRearPet::rear-screen-on",
                                    "com.android.shell",
                                    null, null, displayId, null);
                            lockHeld = true;
                            System.out.println("LOG:rear_wakelock=RESUMED displayId=" + displayId);
                        } catch (Throwable t) {
                            System.out.println("LOG:rear_wakelock_resume_err=" + oneLine(String.valueOf(t.getMessage()), 120));
                        }
                    }
                    System.out.flush();
                } else if ("wake".equals(cmd)) {
                    try {
                        if (cameraPaused) {
                            System.out.println("LOG:wake_skip=camera_paused");
                        } else {
                            String blocker = findYieldBlocker(atm, getRoots, pkg, displayId);
                            if (blocker != null) {
                                System.out.println("LOG:wake_skip=" + blocker);
                            } else {
                                wakeDisplay(displayId);
                            }
                        }
                    } catch (Throwable ignored) {}
                    System.out.flush();
                } else if ("refront".equals(cmd)) {
                    try {
                        if (cameraPaused) {
                            System.out.println("LOG:lock_refront_skip=camera_paused");
                            System.out.flush();
                            continue;
                        }
                        String blocker = findYieldBlocker(atm, getRoots, pkg, displayId);
                        if (blocker != null) {
                            System.out.println("LOG:lock_refront_skip=" + blocker);
                            System.out.flush();
                            continue;
                        }
                        TaskInfo rearTask = findTask(atm, getRoots, pkg, "RearPetActivity");
                        if (rearTask != null && rearTask.displayId == displayId && !rearTask.visible) {
                            System.out.println("LOG:lock_refront bringing root=" + rearTask.rootId + " back on top of d=" + displayId);
                            wakeDisplay(displayId);
                            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                            tryMoveTaskToFront(rearTask.rootId);
                            try {
                                moveRoot.invoke(atm, rearTask.rootId, displayId);
                            } catch (Throwable ignored) {}
                            trySetFocusedRootTask(atm, atmClass, rearTask.rootId);
                            try { Thread.sleep(120); } catch (InterruptedException ignored) {}
                            wakeDisplay(displayId);
                        } else if (rearTask != null && rearTask.displayId == displayId && rearTask.visible) {
                            wakeDisplay(displayId);
                        }
                    } catch (Throwable t) {
                        System.out.println("LOG:lock_refront_err=" + oneLine(String.valueOf(t.getMessage()), 140));
                    }
                    System.out.flush();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (lockHeld && power != null && releaseMethod != null) {
                try {
                    releaseMethod.invoke(power, wakeToken, 0);
                    System.out.println("LOG:rear_wakelock=RELEASED");
                } catch (Throwable ignored) {}
            }
            System.out.flush();
        }
    }

    /**
     * Strictly Display-1-ONLY background guard restore:
     * 1) Yields immediately if Camera or a protected system UI is active on Display 0 or Display 1.
     * 2) ONLY performs in-place Display-1 refront (`wakeDisplay` + `moveTaskToFront` + `setFocusedRootTask`).
     * 3) NEVER moves RearPetActivity back to Display 0 and NEVER launches `am start --display 0` in background,
     *    making it 100% impossible for Guard Mode to pop or freeze the pet onto the user's main screen!
     */
    private static void handleGuardRepin(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                         String pkg, int displayId, String url) throws Exception {
        String blocker = findYieldBlocker(atm, getRoots, pkg, displayId);
        if (blocker != null) {
            System.out.println("OK:yield:" + blocker);
            System.exit(0);
        }

        TaskInfo existing = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (existing == null) {
            System.out.println("OK:no_rear_task");
            System.exit(0);
        }
        if (existing.displayId != displayId) {
            // Never allow a stray RearPetActivity task to linger on Display 0
            if (existing.displayId == 0) {
                tryRemoveTask(atm, atmClass, existing.rootId);
            }
            System.out.println("OK:cleaned_non_rear:d=" + existing.displayId);
            System.exit(0);
        }
        if (existing.visible) {
            System.out.println("OK:already_on_rear:root=" + existing.rootId + ":display=" + displayId);
            System.exit(0);
        }

        // Strict in-place Display-1 refront (NEVER touches Display 0!)
        System.out.println("LOG:guard_refront_inplace root=" + existing.rootId + " d=" + displayId);
        wakeDisplay(displayId);
        try { Thread.sleep(80); } catch (InterruptedException ignored) {}
        tryMoveTaskToFront(existing.rootId);
        try {
            moveRoot.invoke(atm, existing.rootId, displayId);
        } catch (Throwable ignored) {}
        trySetFocusedRootTask(atm, atmClass, existing.rootId);
        try { Thread.sleep(220); } catch (InterruptedException ignored) {}

        TaskInfo afterInPlace = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (afterInPlace != null && afterInPlace.displayId == displayId && !afterInPlace.visible) {
            tryMoveTaskToFront(afterInPlace.rootId);
            trySetFocusedRootTask(atm, atmClass, afterInPlace.rootId);
            try { Thread.sleep(160); } catch (InterruptedException ignored) {}
            afterInPlace = findTask(atm, getRoots, pkg, "RearPetActivity");
        }
        if (afterInPlace != null && afterInPlace.displayId == displayId && afterInPlace.visible) {
            wakeDisplay(displayId);
            System.out.println("OK:refront_silent:root=" + afterInPlace.rootId + ":display=" + displayId);
            System.exit(0);
        }

        System.out.println("OK:refront_pending:root=" + existing.rootId);
        System.exit(0);
    }

    private static void handleWithdraw(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot, String pkg) throws Exception {
        TaskInfo existing = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (existing == null) {
            System.out.println("OK:none");
            System.exit(0);
        }
        System.out.println("LOG:withdraw_target root=" + existing.rootId + " disp=" + existing.displayId + " vis=" + existing.visible);
        // Remove the task directly in place; NEVER bounce an active rear task back to Display 0!
        tryRemoveTask(atm, atmClass, existing.rootId);
        long deadline = SystemClock.uptimeMillis() + 1200L;
        boolean retriedRemove = false;
        while (SystemClock.uptimeMillis() < deadline) {
            try { Thread.sleep(120); } catch (InterruptedException ignored) { break; }
            TaskInfo check = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (check == null) {
                System.out.println("OK:withdrawn:root=" + existing.rootId);
                System.exit(0);
            }
            if (!retriedRemove && SystemClock.uptimeMillis() + 500L >= deadline) {
                retriedRemove = true;
                tryRemoveTask(atm, atmClass, check.rootId);
            }
        }
        TaskInfo stuck = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (stuck == null) {
            System.out.println("OK:withdrawn:root=" + existing.rootId);
            System.exit(0);
        }
        System.out.println("FAIL:withdraw_stuck:root=" + stuck.rootId + ":d=" + stuck.displayId + ":vis=" + stuck.visible);
        System.exit(1);
    }

    private static void handleProject(Object atm, Class<?> atmClass, Method getRoots, Method moveRoot,
                                      String pkg, int displayId, String url) throws Exception {
        String targetActivity = pkg + "/.RearPetActivity";
        dumpRoots("before", atm, getRoots, pkg);

        TaskInfo existing = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (existing != null) {
            if (existing.displayId == displayId && existing.visible) {
                wakeDisplay(displayId);
                System.out.println("OK:already_on_rear:root=" + existing.rootId + ":display=" + displayId);
                System.exit(0);
            }
            // Any stale task (invisible on rear OR stuck on Display 0) must be cleanly removed
            // before staging a fresh Display-0 -> Display-1 launch so HyperOS never leaks a frozen Surface!
            System.out.println("LOG:cleanup_stale_task root=" + existing.rootId + " d=" + existing.displayId + " vis=" + existing.visible);
            if (existing.displayId != 0) {
                try { moveRoot.invoke(atm, existing.rootId, 0); } catch (Throwable ignored) {}
                try { Thread.sleep(220); } catch (InterruptedException ignored) {}
            }
            tryRemoveTask(atm, atmClass, existing.rootId);
            try { Thread.sleep(360); } catch (InterruptedException ignored) {}
            existing = findTask(atm, getRoots, pkg, "RearPetActivity");
        }

        if (existing == null) {
            String startOut = runCmd("am", "start", "-W",
                    "--display", "0",
                    "-n", targetActivity,
                    "--es", "url", url,
                    "--ez", "rear_mode", "true",
                    "--ei", "target_display", String.valueOf(displayId));
            System.out.println("LOG:am_start_pet=" + oneLine(startOut, 160));
            existing = waitForTask(atm, getRoots, pkg, "RearPetActivity", 2400);
            if (existing == null) {
                System.out.println("FAIL:task_not_found:" + oneLine(startOut, 160));
                System.exit(1);
            }
            if (existing.displayId != 0) {
                moveRoot.invoke(atm, existing.rootId, 0);
                try { Thread.sleep(280); } catch (InterruptedException ignored) {}
            }
            try { Thread.sleep(220); } catch (InterruptedException ignored) {}
        }

        // CRITICAL HYPEROS INVARIANT:
        // NEVER invoke moveRootTaskToDisplay(rootId, 1) while RearPetActivity is still visible=true on Display 0!
        // Otherwise HyperOS SurfaceFlinger skips detaching its Display-0 surface and freezes a 976x596 window
        // on the top-left of the front screen. Actively cover Display 0 AND poll until visible==false!
        bringFrontCoverToDisplay0(atm, atmClass, getRoots, pkg, true);
        boolean hiddenOnFront = waitForTaskHiddenOnDisplay0(atm, getRoots, pkg, "RearPetActivity", 2800, true, atmClass);
        if (!hiddenOnFront) {
            dumpRoots("fail_still_vis", atm, getRoots, pkg);
            tryRemoveTask(atm, atmClass, existing.rootId);
            System.out.println("FAIL:still_visible_on_front:root=" + existing.rootId);
            System.exit(1);
        }

        // Wait 820ms AFTER ActivityTaskManager confirms visible==false so HyperOS onStop(d=0) (~600ms) + SurfaceFlinger detach finish
        try { Thread.sleep(820); } catch (InterruptedException ignored) {}

        // Refresh rootId right before move in case task changed
        TaskInfo readyToMove = findTask(atm, getRoots, pkg, "RearPetActivity");
        if (readyToMove == null) {
            System.out.println("FAIL:task_vanished_before_move");
            System.exit(1);
        }
        if (readyToMove.displayId == 0 && readyToMove.visible) {
            tryRemoveTask(atm, atmClass, readyToMove.rootId);
            System.out.println("FAIL:task_regained_front_before_move:root=" + readyToMove.rootId);
            System.exit(1);
        }

        TaskInfo afterMove;
        try {
            moveRoot.invoke(atm, readyToMove.rootId, displayId);
            afterMove = confirmVisibleRearTask(atm, atmClass, getRoots, pkg, displayId);
            if (afterMove == null || afterMove.displayId != displayId || !afterMove.visible) {
                // Stay clear of a second move if the task has regained visibility on Display 0.
                if (afterMove != null && afterMove.displayId != displayId && !afterMove.visible) {
                    moveRoot.invoke(atm, afterMove.rootId, displayId);
                    afterMove = confirmVisibleRearTask(atm, atmClass, getRoots, pkg, displayId);
                }
            }
        } catch (Exception e) {
            tryRemoveTask(atm, atmClass, readyToMove.rootId);
            throw e;
        }
        if (afterMove != null && afterMove.displayId == displayId && afterMove.visible) {
            System.out.println("OK:moved:root=" + afterMove.rootId + ":display=" + displayId + ":vis=true");
            System.exit(0);
        }

        tryRemoveTask(atm, atmClass, afterMove != null ? afterMove.rootId : readyToMove.rootId);
        System.out.println("FAIL:move_not_confirmed:root=" + readyToMove.rootId + ":actualDisplay="
                + (afterMove != null ? afterMove.displayId : -1) + ":target=" + displayId);
        System.exit(1);
    }

    private static TaskInfo confirmVisibleRearTask(Object atm, Class<?> atmClass, Method getRoots,
                                                   String pkg, int displayId) throws Exception {
        wakeDisplay(displayId);
        long deadline = SystemClock.elapsedRealtime() + 1200L;
        int focusedRoot = -1;
        TaskInfo task;
        do {
            task = findTask(atm, getRoots, pkg, "RearPetActivity");
            if (task != null && task.displayId == displayId) {
                if (task.visible) return task;
                if (task.rootId != focusedRoot) {
                    focusedRoot = task.rootId;
                    trySetFocusedRootTask(atm, atmClass, focusedRoot);
                    tryMoveTaskToFront(focusedRoot);
                }
            }
            SystemClock.sleep(80L);
        } while (SystemClock.elapsedRealtime() < deadline);
        return findTask(atm, getRoots, pkg, "RearPetActivity");
    }

    private static void bringFrontCoverToDisplay0(Object atm, Class<?> atmClass, Method getRoots,
                                                  String pkg, boolean preferMainActivity) {
        if (preferMainActivity) {
            try {
                TaskInfo mainTask = findTask(atm, getRoots, pkg, "MainActivity");
                if (mainTask != null && mainTask.displayId == 0) {
                    trySetFocusedRootTask(atm, atmClass, mainTask.rootId);
                }
            } catch (Throwable ignored) {}
            String out = runCmd("am", "start", "-W",
                    "--display", "0",
                    "-n", pkg + "/.MainActivity",
                    "--activity-single-top");
            System.out.println("LOG:bring_main=" + oneLine(out, 140));
        } else {
            String out = runCmd("am", "start", "-W",
                    "--display", "0",
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.HOME");
            System.out.println("LOG:bring_home=" + oneLine(out, 140));
        }
    }

    private static boolean waitForTaskHiddenOnDisplay0(Object atm, Method getRoots, String pkg,
                                                       String activityShort, long timeoutMs,
                                                       boolean triedMainFirst, Class<?> atmClass) throws Exception {
        long start = SystemClock.uptimeMillis();
        long deadline = start + timeoutMs;
        boolean homeFallbackSent = false;
        while (true) {
            TaskInfo t = findTask(atm, getRoots, pkg, activityShort);
            if (t == null) {
                System.out.println("LOG:wait_hidden task_gone elapsed=" + (SystemClock.uptimeMillis() - start) + "ms");
                return false;
            }
            if (t.displayId == 0 && !t.visible) {
                System.out.println("LOG:wait_hidden CONFIRMED root=" + t.rootId + " elapsed=" + (SystemClock.uptimeMillis() - start) + "ms");
                return true;
            }
            long elapsed = SystemClock.uptimeMillis() - start;
            if (triedMainFirst && !homeFallbackSent && elapsed > 1100) {
                // If HyperOS throttled MainActivity re-fronting, cover Display 0 with Home Launcher to force onStop()!
                homeFallbackSent = true;
                System.out.println("LOG:wait_hidden fallback_home after " + elapsed + "ms");
                bringFrontCoverToDisplay0(atm, atmClass, getRoots, pkg, false);
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                System.out.println("LOG:wait_hidden TIMEOUT root=" + t.rootId + " d=" + t.displayId + " vis=" + t.visible);
                return false;
            }
            try { Thread.sleep(80); } catch (InterruptedException ignored) { return false; }
        }
    }

    private static void trySetFocusedRootTask(Object atm, Class<?> atmClass, int rootId) {
        try {
            Method setFocused = atmClass.getMethod("setFocusedRootTask", int.class);
            setFocused.invoke(atm, rootId);
        } catch (Throwable ignored) {}
    }

    private static void tryMoveTaskToFront(int taskId) {
        try {
            IBinder amBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity");
            Object am = Class.forName("android.app.IActivityManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, amBinder);
            if (am != null) {
                Method m = am.getClass().getMethod("moveTaskToFront",
                        Class.forName("android.app.IApplicationThread"), String.class, int.class, int.class, android.os.Bundle.class);
                m.invoke(am, null, "com.android.shell", taskId, 0, null);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            IBinder atmBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "activity_task");
            Object atm = Class.forName("android.app.IActivityTaskManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, atmBinder);
            if (atm != null) {
                Method m = atm.getClass().getMethod("moveTaskToFront",
                        Class.forName("android.app.IApplicationThread"), String.class, int.class, int.class, android.os.Bundle.class);
                m.invoke(atm, null, "com.android.shell", taskId, 0, null);
            }
        } catch (Throwable ignored) {}
    }

    private static void tryRemoveTask(Object atm, Class<?> atmClass, int taskId) {
        try {
            Method removeTask = atmClass.getMethod("removeTask", int.class);
            Object res = removeTask.invoke(atm, taskId);
            System.out.println("LOG:removeTask(" + taskId + ")=" + res);
        } catch (Throwable t) {
            System.out.println("LOG:removeTask_err=" + oneLine(String.valueOf(t.getMessage()), 100));
        }
    }

    private static TaskInfo waitForTask(Object atm, Method getRoots, String pkg, String activityShort, long timeoutMs) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (true) {
            TaskInfo found = findTask(atm, getRoots, pkg, activityShort);
            if (found != null) return found;
            if (SystemClock.uptimeMillis() >= deadline) return null;
            try { Thread.sleep(100); } catch (InterruptedException ignored) { return null; }
        }
    }

    /**
     * Returns a non-null blocker reason if Camera or a high-priority system UI currently owns
     * Display 0 or the target rear display, so Guard Mode yields cleanly without conflict.
     */
    private static String findYieldBlocker(Object atm, Method getRoots, String pkg, int targetDisplayId) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) return null;
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int dId = type.getField("displayId").getInt(root);
            boolean vis = type.getField("visible").getBoolean(root);
            if (!vis) continue;
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String topStr = top != null ? top.flattenToShortString() : "";
            String[] names = (String[]) type.getField("childTaskNames").get(root);

            if (dId == 0) {
                if (isCameraComponent(topStr)) {
                    return "front_camera:" + topStr;
                }
                if (names != null) {
                    for (String n : names) {
                        if (isCameraComponent(n)) {
                            return "front_camera:" + n;
                        }
                    }
                }
            } else if (dId == targetDisplayId) {
                if (topStr.startsWith(pkg + "/")) continue;
                if (isCameraComponent(topStr)) {
                    return "rear_camera:" + topStr;
                }
                if (isProtectedRearComponent(topStr)) {
                    return "rear_system:" + topStr;
                }
                if (names != null) {
                    for (String n : names) {
                        if (n == null || n.contains(pkg)) continue;
                        if (isCameraComponent(n)) return "rear_camera:" + n;
                        if (isProtectedRearComponent(n)) return "rear_system:" + n;
                    }
                }
            }
        }
        return null;
    }

    private static boolean isCameraComponent(String comp) {
        if (comp == null || comp.isEmpty()) return false;
        String s = comp.toLowerCase(Locale.US);
        return s.contains("com.android.camera")
                || s.contains("com.miui.camera")
                || s.contains("com.xiaomi.camera")
                || s.contains("googlecamera")
                || s.contains("camera")
                || s.contains("camcorder")
                || s.contains("qrcode")
                || s.contains("scanner")
                || s.contains("scanui")
                || s.contains("sightcapture");
    }

    private static boolean isProtectedRearComponent(String comp) {
        if (comp == null || comp.isEmpty()) return false;
        String s = comp.toLowerCase(Locale.US);
        return s.contains("incallui")
                || s.contains("telecom")
                || s.contains("dialer")
                || s.contains("voip")
                || s.contains("deskclock")
                || s.contains("alarm")
                || s.contains("selfie")
                || s.contains("subcamera");
    }

    private static TaskInfo findTask(Object atm, Method getRoots, String pkg, String activityShort) throws Exception {
        List<?> roots = (List<?>) getRoots.invoke(atm);
        if (roots == null) return null;
        for (Object root : roots) {
            Class<?> type = root.getClass();
            int rootId = type.getField("taskId").getInt(root);
            int displayId = type.getField("displayId").getInt(root);
            boolean visible = type.getField("visible").getBoolean(root);
            ComponentName top = (ComponentName) type.getField("topActivity").get(root);
            String[] names = (String[]) type.getField("childTaskNames").get(root);
            int nChildren = names != null ? names.length : 0;
            if (top != null && pkg.equals(top.getPackageName()) && top.getClassName().contains(activityShort)) {
                return new TaskInfo(rootId, displayId, visible, top.flattenToShortString(), nChildren);
            }
            if (names != null) {
                for (String n : names) {
                    if (n != null && n.contains(pkg) && n.contains(activityShort)) {
                        return new TaskInfo(rootId, displayId, visible, n, nChildren);
                    }
                }
            }
        }
        return null;
    }

    private static void sleepDisplay(int displayId) {
        if (displayId <= 0) return; // Never put main display 0 to sleep!
        injectDisplayKey(displayId, KeyEvent.KEYCODE_SLEEP, "sleepDisplay");
    }

    private static void wakeDisplay(int displayId) {
        injectDisplayKey(displayId, KeyEvent.KEYCODE_WAKEUP, "wakeDisplay");
    }

    private static void injectDisplayKey(int displayId, int keyCode, String label) {
        String[] mgrClasses = new String[]{
                "android.hardware.input.InputManagerGlobal",
                "android.hardware.input.InputManager"
        };
        for (String clsName : mgrClasses) {
            try {
                Class<?> managerClass = Class.forName(clsName);
                Object manager = managerClass.getMethod("getInstance").invoke(null);
                if (manager == null) continue;
                Method inject = managerClass.getMethod("injectInputEvent", InputEvent.class, int.class);
                Method setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
                long now = SystemClock.uptimeMillis();
                KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0);
                KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0);
                setDisplay.invoke(down, displayId);
                setDisplay.invoke(up, displayId);
                boolean r1 = (Boolean) inject.invoke(manager, down, 2);
                boolean r2 = (Boolean) inject.invoke(manager, up, 2);
                System.out.println("LOG:" + label + "(" + displayId + ") via " + clsName + " ok=" + (r1 && r2));
                return;
            } catch (Throwable ignored) {}
        }
        String keyName = (keyCode == KeyEvent.KEYCODE_SLEEP) ? "KEYCODE_SLEEP" : "KEYCODE_WAKEUP";
        String out = runCmd("input", "-d", String.valueOf(displayId), "keyevent", keyName);
        System.out.println("LOG:" + label + "(" + displayId + ") via input-cmd out=" + oneLine(out, 120));
    }

    private static String runCmd(String... cmd) {
        Process process = null;
        InputStream input = null;
        try {
            long deadline = SystemClock.elapsedRealtime() + 5000L;
            process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            process.getOutputStream().close();
            input = process.getInputStream();
            InputStream pipe = input;
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try {
                    byte[] buffer = new byte[8192];
                    for (int n; (n = pipe.read(buffer)) != -1;) {
                        output.write(buffer, 0, Math.min(n, 256 * 1024 - output.size()));
                    }
                } catch (Exception ignored) {}
            }, "RearHelperOutput");
            reader.setDaemon(true);
            reader.start();
            long remaining = Math.max(0L, deadline - SystemClock.elapsedRealtime());
            if (!process.waitFor(remaining, TimeUnit.MILLISECONDS)) return "ERR:command timeout";
            remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining > 0L) reader.join(remaining);
            if (reader.isAlive()) return "ERR:command output timeout";
            return new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERR:command interrupted";
        } catch (Throwable t) {
            return "ERR:" + t.getMessage();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (input != null) {
                try { input.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static String oneLine(String s) {
        return oneLine(s, 240);
    }

    private static String oneLine(String s, int maxLen) {
        if (s == null) return "";
        String cleaned = s.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen) + "..." : cleaned;
    }
}
