package com.example.autobill;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@CapacitorPlugin(
        name = "BillListener",
        permissions = {
                @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS })
        }
)
public class BillListenerPlugin extends Plugin {

    private static final String WECHAT_PACKAGE = "com.tencent.mm";
    private static final String ALIPAY_PACKAGE = "com.eg.android.AlipayGphone";

    private static WeakReference<BillListenerPlugin> instanceRef;

    @Override
    public void load() {
        instanceRef = new WeakReference<>(this);
    }

    /** 打开系统“通知使用权”设置页（由 JS 调用，取代不存在的 Capacitor.openUri）。 */
    @PluginMethod
    public void openNotificationSettings(PluginCall call) {
        try {
            openNotificationListenerSettings(getContext());
            JSObject ret = new JSObject();
            ret.put("opened", true);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("无法打开通知使用权设置页: " + e.getMessage());
        }
    }

    /** JS 查询通知使用权是否已开启。 */
    @PluginMethod
    public void isEnabled(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("enabled", isNotificationListenerEnabled(getContext()));
        call.resolve(ret);
    }

    /** 请求 Android 13+ 的通知权限，让保活前台服务的通知能正常显示。 */
    @PluginMethod
    public void requestNotificationPermission(PluginCall call) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            JSObject ret = new JSObject();
            ret.put("granted", true);
            call.resolve(ret);
            return;
        }

        Activity activity = getActivity();
        if (activity == null) {
            JSObject ret = new JSObject();
            ret.put("granted", false);
            call.resolve(ret);
            return;
        }

        if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            JSObject ret = new JSObject();
            ret.put("granted", true);
            call.resolve(ret);
            return;
        }

        requestPermissionForAlias("notifications", call, "notificationPermissionCallback");
    }

    @PermissionCallback
    private void notificationPermissionCallback(PluginCall call) {
        Activity activity = getActivity();
        JSObject ret = new JSObject();
        ret.put("granted", activity != null
                && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED);
        call.resolve(ret);
    }

    /** 请求把 App 加入电池优化白名单，减少国产系统杀后台。 */
    @PluginMethod
    public void requestIgnoreBatteryOptimizations(PluginCall call) {
        Context context = getContext();
        PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        boolean ignoring = powerManager != null
                && powerManager.isIgnoringBatteryOptimizations(context.getPackageName());

        JSObject ret = new JSObject();
        ret.put("ignoring", ignoring);
        if (ignoring) {
            call.resolve(ret);
            return;
        }

        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + context.getPackageName()));
            launchActivity(intent);
            ret.put("requested", true);
            call.resolve(ret);
        } catch (Exception e) {
            try {
                launchActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                ret.put("requested", true);
                ret.put("fallback", true);
                call.resolve(ret);
            } catch (Exception fallbackError) {
                call.reject("无法打开电池优化设置: " + fallbackError.getMessage());
            }
        }
    }

    /** 打开应用信息页，方便在国产 ROM 中开启自启动/后台运行。 */
    @PluginMethod
    public void openAppSettings(PluginCall call) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getContext().getPackageName()));
            launchActivity(intent);
            JSObject ret = new JSObject();
            ret.put("opened", true);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("无法打开应用信息页: " + e.getMessage());
        }
    }

    /**
     * JS 调用这个方法开启自动记账。
     * 通知监听服务本身由系统绑定，不能用 startService 启动；
     * 这里额外启动一个前台保活服务，防止 App 被划掉后台后监听进程被系统杀掉。
     */
    @PluginMethod
    public void start(PluginCall call) {
        Context context = getContext();

        if (!isNotificationListenerEnabled(context)) {
            try {
                openNotificationListenerSettings(context);
            } catch (Exception ignored) {
                // JS 会提示用户手动打开设置
            }
            JSObject ret = new JSObject();
            ret.put("enabled", false);
            ret.put("settingsOpened", true);
            call.resolve(ret);
            return;
        }

        try {
            KeepAliveService.start(context.getApplicationContext());
        } catch (Exception ignored) {
            // 保活失败不影响通知监听本身，至少还能请求系统重新绑定
        }

        try {
            NotificationListenerService.requestRebind(new ComponentName(context, BillService.class));
            JSObject ret = new JSObject();
            ret.put("enabled", true);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("启动监听失败: " + e.getMessage());
        }
    }

    /** 关闭自动记账时停止保活服务。 */
    @PluginMethod
    public void stop(PluginCall call) {
        try {
            KeepAliveService.stop(getContext().getApplicationContext());
        } catch (Exception ignored) {
            // ignore
        }
        JSObject ret = new JSObject();
        ret.put("stopped", true);
        call.resolve(ret);
    }

    /** 读取服务在后台缓存的账单（不会立即清空，等 JS 保存成功后 ackBills）。 */
    @PluginMethod
    public void getPendingBills(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("bills", BillService.getPendingBills(getContext()));
        call.resolve(ret);
    }

    /** JS 把账单写入账本后，按 id 确认，原生侧再删除，避免 WebView 被杀导致整批丢失。 */
    @PluginMethod
    public void ackBills(PluginCall call) {
        JSONArray ids = call.getArray("ids");
        if (ids == null) {
            call.reject("缺少 ids");
            return;
        }
        JSObject ret = new JSObject();
        ret.put("remaining", BillService.ackBills(getContext(), ids));
        call.resolve(ret);
    }

    static boolean isNotificationListenerEnabled(Context context) {
        String enabledListeners = Settings.Secure.getString(
                context.getContentResolver(),
                "enabled_notification_listeners"
        );
        if (enabledListeners == null || enabledListeners.isEmpty()) {
            return false;
        }
        for (String entry : enabledListeners.split(":")) {
            ComponentName component = ComponentName.unflattenFromString(entry);
            if (component != null && context.getPackageName().equals(component.getPackageName())) {
                return true;
            }
        }
        return false;
    }

    private static void openNotificationListenerSettings(Context context) {
        Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    private void launchActivity(Intent intent) {
        Activity activity = getActivity();
        if (activity != null) {
            activity.startActivity(intent);
        } else {
            Context context = getContext();
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        }
    }

    /** 真正的后台监听服务。 */
    public static class BillService extends NotificationListenerService {

        private static final String PREFS_NAME = "autobill_native";
        private static final String KEY_PENDING_BILLS = "pending_bills";
        private static final String KEY_RECENT_SIGNATURES = "recent_signatures";
        private static final String KEY_LAST_CONNECTED_AT = "last_connected_at";
        private static final int MAX_PENDING_BILLS = 200;
        private static final int MAX_RECENT_SIGNATURES = 2000;
        private static final long DEDUPE_WINDOW_MS = 365L * 24 * 60 * 60 * 1000L;
        private static final long CONNECT_TOLERANCE_MS = 5 * 1000L;
        private static final Object STORE_LOCK = new Object();
        private static volatile boolean connected = false;

        // 末尾的“支付(?!宝)”保留单独的“支付”写法，但排除“支付宝”标题里的“支付”，
        // 避免把“支付宝 余额提醒”之类的通知误判成付款。
        private static final String PAYMENT_KEYWORDS =
                "已支付|支付成功|支付金额|微信支付|付款成功|成功付款|已付款|付款|支出|扣款|扣费|消费"
                        + "|收款到账|成功收款|收款|到账|收入|退款|转入|转出|转账|支付(?!宝)";
        // 支持 1234.56 和 1,234.56 两种金额写法
        private static final String AMOUNT_NUMBER_REGEX =
                "(?:[0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]{1,2})?|[0-9]+(?:\\.[0-9]{1,2})?)";
        // 识别“已支付¥25.00”“支出：¥25.00”“收款到账 25.00 元”等写法
        private static final Pattern AMOUNT_PATTERN = Pattern.compile(
                "(?:" + PAYMENT_KEYWORDS + ")"
                        + "[^0-9¥￥]{0,12}"
                        + "(?:[¥￥]\\s*" + AMOUNT_NUMBER_REGEX
                        + "|" + AMOUNT_NUMBER_REGEX + "\\s*元)"
        );
        private static final Pattern NUMBER_PATTERN = Pattern.compile(AMOUNT_NUMBER_REGEX);
        // 关键词和金额距离较远、或金额写在关键词前面时的兜底匹配
        private static final Pattern FALLBACK_KEYWORD_PATTERN = Pattern.compile(PAYMENT_KEYWORDS);
        private static final Pattern CURRENCY_AMOUNT_PATTERN = Pattern.compile("[¥￥]\\s*(" + AMOUNT_NUMBER_REGEX + ")");
        private static final Pattern YUAN_AMOUNT_PATTERN = Pattern.compile("(" + AMOUNT_NUMBER_REGEX + ")\\s*元");

        @Override
        public void onNotificationPosted(StatusBarNotification sbn) {
            try {
                handleNotification(sbn);
            } catch (Exception ignored) {
                // 任何一条异常通知都不能让监听服务崩溃
            }
        }

        /**
         * 监听服务重新连接时，补扫最近仍然停留在通知栏里的付款通知。
         * 这样即使 App 进程在付款瞬间被国产系统杀掉，重新绑定后也能补记。
         */
        static boolean isConnected() {
            return connected;
        }

        @Override
        public void onListenerConnected() {
            super.onListenerConnected();
            connected = true;

            Context appContext = getApplicationContext();
            SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            long previousConnectedAt = prefs.getLong(KEY_LAST_CONNECTED_AT, 0L);

            try {
                if (previousConnectedAt > 0) {
                    // 不再只扫最近 30 分钟：只要通知还留在通知栏里，就从上次连接时刻开始补扫。
                    long cutoff = previousConnectedAt - CONNECT_TOLERANCE_MS;
                    StatusBarNotification[] active = getActiveNotifications();
                    if (active != null) {
                        for (StatusBarNotification sbn : active) {
                            if (sbn == null) {
                                continue;
                            }
                            long postTime = sbn.getPostTime();
                            if (postTime > 0 && postTime >= cutoff) {
                                handleNotification(sbn);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // 权限被关闭或部分 ROM 限制时可能抛异常，忽略即可
            } finally {
                prefs.edit().putLong(KEY_LAST_CONNECTED_AT, now).apply();
            }
        }

        @Override
        public void onListenerDisconnected() {
            connected = false;
            super.onListenerDisconnected();
        }

        @Override
        public void onDestroy() {
            connected = false;
            super.onDestroy();
        }

        private void handleNotification(StatusBarNotification sbn) {
            if (sbn == null) {
                return;
            }

            String packageName = sbn.getPackageName();
            if (!WECHAT_PACKAGE.equals(packageName) && !ALIPAY_PACKAGE.equals(packageName)) {
                return;
            }

            Notification notification = sbn.getNotification();
            if (notification == null || notification.extras == null) {
                return;
            }

            CharSequence titleChars = notification.extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence textChars = notification.extras.getCharSequence(Notification.EXTRA_TEXT);
            String title = titleChars == null ? "" : titleChars.toString();
            String text = textChars == null ? "" : textChars.toString();

            // 先看标题和正文；匹配不到时再把 BigText / 多行文本等也纳入
            String content = buildContent(notification, false);
            double amount = parseAmount(content);
            if (amount <= 0) {
                String extendedContent = buildContent(notification, true);
                double extendedAmount = parseAmount(extendedContent);
                if (extendedAmount > 0) {
                    amount = extendedAmount;
                    content = extendedContent;
                }
            }
            if (amount <= 0) {
                return;
            }

            long now = System.currentTimeMillis();
            long billTime = sbn.getPostTime() > 0 ? sbn.getPostTime() : now;
            // key + postTime 唯一定位一条通知；用它同时做持久化去重和 JS 侧幂等 id。
            String notificationId = sbn.getKey() + "@" + billTime;

            JSObject bill = new JSObject();
            bill.put("id", notificationId);
            bill.put("amount", amount);
            bill.put("pkg", packageName);
            bill.put("title", title);
            bill.put("text", content);
            bill.put("timestamp", billTime);

            // 去重记录和待入账队列在一次 commit 中写入，避免进程中途被杀导致“记了签名却没入队”
            if (!storeBillIfNew(getApplicationContext(), notificationId, bill, now)) {
                return;
            }

            // App 在前台时顺便通知 JS，立即更新界面
            BillListenerPlugin plugin = instanceRef != null ? instanceRef.get() : null;
            if (plugin != null) {
                plugin.notifyListeners("bill", bill);
            }
        }

        private static String buildContent(Notification notification, boolean extended) {
            Bundle extras = notification.extras;
            StringBuilder builder = new StringBuilder();
            appendContent(builder, extras.getCharSequence(Notification.EXTRA_TITLE));
            appendContent(builder, extras.getCharSequence(Notification.EXTRA_TEXT));
            if (extended) {
                appendContent(builder, extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
                appendContent(builder, extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
                appendContent(builder, extras.getCharSequence(Notification.EXTRA_INFO_TEXT));
                appendContent(builder, extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT));
                CharSequence[] lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
                if (lines != null) {
                    for (CharSequence line : lines) {
                        appendContent(builder, line);
                    }
                }
            }
            return builder.toString().trim();
        }

        private static void appendContent(StringBuilder builder, CharSequence value) {
            if (value == null) {
                return;
            }
            String text = value.toString().trim();
            if (text.isEmpty()) {
                return;
            }
            if (builder.length() > 0) {
                builder.append(' ');
            }
            builder.append(text);
        }

        private static double parseAmount(String content) {
            if (content == null || content.isEmpty()) {
                return -1;
            }

            Matcher matcher = AMOUNT_PATTERN.matcher(content);
            if (matcher.find()) {
                Matcher numberMatcher = NUMBER_PATTERN.matcher(matcher.group());
                if (numberMatcher.find()) {
                    double value = parseNumber(numberMatcher.group());
                    if (value > 0 && value <= 1000000) {
                        return value;
                    }
                }
            }

            // “支付宝 余额提醒：余额¥100.00”这类通知里，“支付宝”含“支付”二字，
            // 所以兜底只认更明确的付款关键词，避免把余额当成付款。
            if (FALLBACK_KEYWORD_PATTERN.matcher(content).find()) {
                Matcher currencyMatcher = CURRENCY_AMOUNT_PATTERN.matcher(content);
                if (currencyMatcher.find()) {
                    double value = parseNumber(currencyMatcher.group(1));
                    if (value > 0 && value <= 1000000) {
                        return value;
                    }
                }
                Matcher yuanMatcher = YUAN_AMOUNT_PATTERN.matcher(content);
                if (yuanMatcher.find()) {
                    double value = parseNumber(yuanMatcher.group(1));
                    if (value > 0 && value <= 1000000) {
                        return value;
                    }
                }
            }

            return -1;
        }

        private static double parseNumber(String raw) {
            try {
                return Double.parseDouble(raw.replace(",", ""));
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        private static boolean storeBillIfNew(Context context, String id, JSObject bill, long now) {
            synchronized (STORE_LOCK) {
                SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray recent = readRecentSignatures(prefs);
                JSONArray keptRecent = new JSONArray();
                for (int i = 0; i < recent.length(); i++) {
                    JSONObject item = recent.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    long time = item.optLong("time", 0L);
                    if (now - time > DEDUPE_WINDOW_MS) {
                        continue;
                    }
                    String oldId = item.optString("id", "");
                    if (oldId.isEmpty()) {
                        continue; // 旧版存的是 sig 字段，直接淘汰
                    }
                    if (id.equals(oldId)) {
                        return false;
                    }
                    keptRecent.put(item);
                }

                JSONArray pending = readPending(prefs);
                ensureBillIds(pending);
                pending.put(bill);
                while (pending.length() > MAX_PENDING_BILLS) {
                    pending.remove(0);
                }

                try {
                    JSONObject entry = new JSONObject();
                    entry.put("id", id);
                    entry.put("time", now);
                    keptRecent.put(entry);
                } catch (JSONException e) {
                    return false;
                }
                while (keptRecent.length() > MAX_RECENT_SIGNATURES) {
                    keptRecent.remove(0);
                }

                // 去重记录和待入账队列必须一起原子落盘
                return prefs.edit()
                        .putString(KEY_PENDING_BILLS, pending.toString())
                        .putString(KEY_RECENT_SIGNATURES, keptRecent.toString())
                        .commit();
            }
        }

        static JSONArray getPendingBills(Context context) {
            synchronized (STORE_LOCK) {
                SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray pending = readPending(prefs);
                if (ensureBillIds(pending)) {
                    prefs.edit().putString(KEY_PENDING_BILLS, pending.toString()).commit();
                }
                return pending;
            }
        }

        static int ackBills(Context context, JSONArray ids) {
            synchronized (STORE_LOCK) {
                SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray pending = readPending(prefs);
                JSONArray remaining = new JSONArray();
                for (int i = 0; i < pending.length(); i++) {
                    JSONObject bill = pending.optJSONObject(i);
                    if (bill == null) {
                        continue;
                    }
                    String billId = bill.optString("id", "");
                    if (!containsId(ids, billId)) {
                        remaining.put(bill);
                    }
                }
                prefs.edit().putString(KEY_PENDING_BILLS, remaining.toString()).commit();
                return remaining.length();
            }
        }

        private static boolean containsId(JSONArray ids, String id) {
            if (id == null || id.isEmpty()) {
                return false;
            }
            for (int i = 0; i < ids.length(); i++) {
                if (id.equals(ids.optString(i, ""))) {
                    return true;
                }
            }
            return false;
        }

        private static boolean ensureBillIds(JSONArray pending) {
            boolean changed = false;
            for (int i = 0; i < pending.length(); i++) {
                JSONObject bill = pending.optJSONObject(i);
                if (bill == null || !bill.optString("id", "").isEmpty()) {
                    continue;
                }
                long time = bill.optLong("timestamp", System.currentTimeMillis());
                String content = bill.optString("pkg", "") + "|" + bill.optString("title", "")
                        + "|" + bill.optString("text", "") + "|" + time;
                String generatedId = "legacy-" + time + "-" + Integer.toHexString(content.hashCode());
                try {
                    bill.put("id", generatedId);
                    changed = true;
                } catch (JSONException ignored) {
                    // 损坏的旧数据跳过
                }
            }
            return changed;
        }

        private static JSONArray readPending(SharedPreferences prefs) {
            return readJsonArray(prefs.getString(KEY_PENDING_BILLS, "[]"));
        }

        private static JSONArray readRecentSignatures(SharedPreferences prefs) {
            return readJsonArray(prefs.getString(KEY_RECENT_SIGNATURES, "[]"));
        }

        private static JSONArray readJsonArray(String raw) {
            try {
                JSONArray parsed = new JSONArray(raw);
                return parsed == null ? new JSONArray() : parsed;
            } catch (JSONException e) {
                return new JSONArray();
            }
        }
    }
}
