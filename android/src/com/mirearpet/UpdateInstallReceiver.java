package com.mirearpet;

import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.view.Display;
import android.widget.Toast;

/**
 * Receives Android PackageInstaller session callbacks for 1-tap in-app OTA updates.
 */
public class UpdateInstallReceiver extends BroadcastReceiver {
    public static final String ACTION_INSTALL_RESULT = "com.mirearpet.INSTALL_UPDATE_RESULT";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_INSTALL_RESULT.equals(intent.getAction())
                || !intent.hasExtra(PackageInstaller.EXTRA_STATUS)) return;
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (sessionId < 0) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            try {
                if (confirm == null) throw new IllegalStateException("缺少系统确认 Intent");
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ActivityOptions opts = ActivityOptions.makeBasic();
                    opts.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
                    context.startActivity(confirm, opts.toBundle());
                } else {
                    context.startActivity(confirm);
                }
                AppUpdater.reportInstallProgress(sessionId, "请在系统弹窗中点击「安装/更新」");
            } catch (Throwable t) {
                DiagLog.log("Update", "打开系统安装确认界面失败: " + t.getMessage());
                String detail = "无法打开系统安装弹窗，请回到 App 前台重试";
                boolean handled = AppUpdater.finishInstall(sessionId, false, detail);
                try {
                    context.getPackageManager().getPackageInstaller().abandonSession(sessionId);
                } catch (Throwable ignored) {}
                if (!handled) Toast.makeText(context, detail, Toast.LENGTH_LONG).show();
            }
            return;
        }

        boolean ok = status == PackageInstaller.STATUS_SUCCESS;
        String detail = ok ? "安装成功" : "安装未完成 (status=" + status
                + (msg != null ? ", " + msg : "") + ")";
        DiagLog.log("Update", detail);
        if (!AppUpdater.finishInstall(sessionId, ok, detail)) {
            Toast.makeText(context, detail, ok ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
        }
    }
}
