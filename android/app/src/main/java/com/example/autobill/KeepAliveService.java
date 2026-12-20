package com.example.autobill;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.service.notification.NotificationListenerService;

/**
 * 前台保活服务。
 *
 * 通知监听服务（NotificationListenerService）由系统绑定，但国产 ROM 在用户从最近任务
 * 划掉 App 后，经常会把整个进程杀掉，导致付款通知到达时没人处理。
 * 这个前台服务只负责把进程“撑住”，真正的通知解析仍然由 BillService 完成。
 */
public class KeepAliveService extends Service {

    private static final String CHANNEL_ID = "autobill_keepalive";
    private static final int NOTIFICATION_ID = 1001;
    private static final long CONNECTION_CHECK_INTERVAL_MS = 2 * 60 * 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable connectionCheck = new Runnable() {
        @Override
        public void run() {
            if (!BillListenerPlugin.isNotificationListenerEnabled(KeepAliveService.this)) {
                stopSelf();
                return;
            }

            // 进程虽然被前台服务保住了，但监听服务偶尔会被系统解绑；这里做自愈。
            if (!BillListenerPlugin.BillService.isConnected()) {
                try {
                    NotificationListenerService.requestRebind(
                            new ComponentName(KeepAliveService.this, BillListenerPlugin.BillService.class)
                    );
                } catch (Exception ignored) {
                    // 下次心跳再试
                }
            }
            handler.postDelayed(this, CONNECTION_CHECK_INTERVAL_MS);
        }
    };

    static void start(Context context) {
        Intent intent = new Intent(context, KeepAliveService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, KeepAliveService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForegroundCompat();
        } catch (Exception e) {
            // 某些 ROM 会在后台启动前台服务时抛异常；放弃保活，但通知监听仍由系统管理
            stopSelf();
            return START_NOT_STICKY;
        }
        handler.removeCallbacks(connectionCheck);
        handler.postDelayed(connectionCheck, CONNECTION_CHECK_INTERVAL_MS);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(connectionCheck);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.keepalive_channel_name),
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription(getString(R.string.keepalive_channel_description));
            channel.setShowBadge(false);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification() {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setContentTitle(getString(R.string.keepalive_title))
                .setContentText(getString(R.string.keepalive_text))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(Notification.PRIORITY_LOW)
                .build();
    }

    private void startForegroundCompat() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }
}
