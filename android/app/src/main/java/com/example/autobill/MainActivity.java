package com.example.autobill;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

  @Override
  public void onCreate(Bundle savedInstanceState) {
    // 自定义插件必须在 super.onCreate() 之前注册，Capacitor 会在父类里创建 Bridge
    registerPlugin(BillListenerPlugin.class);
    super.onCreate(savedInstanceState);
  }

  @Override
  public void onResume() {
    super.onResume();
    // App 回到前台时顺手启动/关闭前台保活服务，避免完全依赖 JS 的时机
    if (BillListenerPlugin.isNotificationListenerEnabled(this)) {
      try {
        KeepAliveService.start(getApplicationContext());
      } catch (Exception ignored) {
        // 某些系统会限制后台启动前台服务，下次回到前台再试
      }
    } else {
      KeepAliveService.stop(getApplicationContext());
    }
  }
}
