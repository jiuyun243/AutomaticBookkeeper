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
}
