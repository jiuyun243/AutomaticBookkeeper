package com.example.autobill;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONException;

import java.lang.ref.WeakReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@CapacitorPlugin(name = "BillListener")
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

    /**
     * JS 调用这个方法开启自动记账。
     * NotificationListenerService 由系统绑定，不需要也不能用 startService/startForegroundService 启动；
     * 这里只检查权限并请求系统重新绑定服务。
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
            NotificationListenerService.requestRebind(new ComponentName(context, BillService.class));
            JSObject ret = new JSObject();
            ret.put("enabled", true);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("启动监听失败: " + e.getMessage());
        }
    }

    /** 取出服务在后台缓存的所有账单，并清空缓存。 */
    @PluginMethod
    public void drainBills(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("bills", BillService.drainBills(getContext()));
        call.resolve(ret);
    }

    private static boolean isNotificationListenerEnabled(Context context) {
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

    /** 真正的后台监听服务。 */
    public static class BillService extends NotificationListenerService {

        private static final String PREFS_NAME = "autobill_native";
        private static final String KEY_PENDING_BILLS = "pending_bills";
        private static final int MAX_PENDING_BILLS = 200;
        private static final Object STORE_LOCK = new Object();

        // 识别“支付25.00元”“已支付¥25.00”“支出：25.00”“收款到账 25.00 元”等写法
        private static final Pattern AMOUNT_PATTERN = Pattern.compile(
                "(?:支付|付款|消费|支出|扣款|扣费|收款|到账|收入|退款|转入|转出|转账)"
                        + "[^0-9¥￥]{0,12}"
                        + "(?:[¥￥]\\s*[0-9]+(?:\\.[0-9]{1,2})?|[0-9]+(?:\\.[0-9]{1,2})?\\s*元)"
        );
        private static final Pattern NUMBER_PATTERN = Pattern.compile("[0-9]+(?:\\.[0-9]{1,2})?");

        private static String lastSignature;
        private static long lastSignatureTime = 0L;

        @Override
        public void onNotificationPosted(StatusBarNotification sbn) {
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
            String content = (title + " " + text).trim();
            if (content.isEmpty()) {
                return;
            }

            // 有些通知会带“已支付¥25.00”，必须同时包含金额
            Matcher amountMatcher = AMOUNT_PATTERN.matcher(content);
            if (!amountMatcher.find()) {
                return;
            }

            Matcher numberMatcher = NUMBER_PATTERN.matcher(amountMatcher.group());
            if (!numberMatcher.find()) {
                return;
            }

            double amount;
            try {
                amount = Double.parseDouble(numberMatcher.group());
            } catch (NumberFormatException e) {
                return;
            }
            if (amount <= 0 || amount > 1000000) {
                return;
            }

            // 同一条通知常会更新多次，短时间内内容完全相同则忽略
            String signature = sbn.getKey() + "|" + title + "|" + text;
            long now = System.currentTimeMillis();
            if (signature.equals(lastSignature) && now - lastSignatureTime < 60_000) {
                return;
            }
            lastSignature = signature;
            lastSignatureTime = now;

            JSObject bill = new JSObject();
            bill.put("amount", amount);
            bill.put("pkg", packageName);
            bill.put("title", title);
            bill.put("text", content);
            bill.put("timestamp", now);

            // 先持久化，即使 Activity/WebView 已被销毁，下次打开 App 也能补记
            enqueueBill(getApplicationContext(), bill);

            // App 在前台时顺便通知 JS，立即更新界面
            BillListenerPlugin plugin = instanceRef != null ? instanceRef.get() : null;
            if (plugin != null) {
                plugin.notifyListeners("bill", bill);
            }
        }

        private static void enqueueBill(Context context, JSObject bill) {
            synchronized (STORE_LOCK) {
                SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray pending = readPending(prefs);
                pending.put(bill);
                while (pending.length() > MAX_PENDING_BILLS) {
                    pending.remove(0);
                }
                prefs.edit().putString(KEY_PENDING_BILLS, pending.toString()).apply();
            }
        }

        static JSONArray drainBills(Context context) {
            synchronized (STORE_LOCK) {
                SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray pending = readPending(prefs);
                if (pending.length() > 0) {
                    prefs.edit().remove(KEY_PENDING_BILLS).apply();
                }
                return pending;
            }
        }

        private static JSONArray readPending(SharedPreferences prefs) {
            String raw = prefs.getString(KEY_PENDING_BILLS, "[]");
            try {
                JSONArray parsed = new JSONArray(raw);
                return parsed == null ? new JSONArray() : parsed;
            } catch (JSONException e) {
                return new JSONArray();
            }
        }
    }
}
