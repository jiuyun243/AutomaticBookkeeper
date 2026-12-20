package com.example.autobill;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机或 App 升级后，如果通知使用权仍然开启，就重新拉起前台保活服务。
 * 通知监听服务本身由系统绑定，这里只是让进程更不容易被 ROM 杀掉。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        if (!BillListenerPlugin.isNotificationListenerEnabled(context)) {
            return;
        }
        try {
            KeepAliveService.start(context.getApplicationContext());
        } catch (Exception ignored) {
            // Android 15+ 对部分开机启动前台服务有限制；忽略后监听服务仍会在打开 App 时恢复
        }
    }
}
