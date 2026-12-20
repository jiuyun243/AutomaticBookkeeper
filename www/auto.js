/*
 * AutoBill 自动记账前端桥接脚本。
 *
 * 注意：这里刻意不写 `import ... from '@capacitor/core'`。
 * 本页面没有打包器，WebView 也不认识裸模块名，直接 import 会让整个脚本加载失败。
 * Capacitor 原生层会注入 window.Capacitor，并把注册好的自定义插件挂到
 * window.Capacitor.Plugins.BillListener 上，这里直接使用即可。
 */
(function () {
  'use strict';

  const cap = window.Capacitor;
  const isNative = !!(cap && typeof cap.isNativePlatform === 'function' && cap.isNativePlatform());
  const BillListener = cap && cap.Plugins ? cap.Plugins.BillListener : null;

  let lastKnownEnabled = null;
  let pulling = false;
  let pullAgain = false;

  /** 统一的轻提示，原生和浏览器里都能用。 */
  window.showToast = function (msg) {
    let div = document.createElement('div');
    div.textContent = msg;
    Object.assign(div.style, {
      position: 'fixed',
      bottom: '360px',
      left: '50%',
      transform: 'translateX(-50%)',
      background: 'rgba(0,0,0,0.82)',
      color: '#fff',
      padding: '12px 22px',
      borderRadius: '25px',
      fontSize: '14px',
      zIndex: 99999,
      maxWidth: '85vw',
      textAlign: 'center',
      boxSizing: 'border-box'
    });
    document.body.appendChild(div);
    setTimeout(function () { div.remove(); }, 3000);
  };

  /**
   * 从原生层取出“待入账账单”。原生 Service 会把账单存进 SharedPreferences，
   * 所以即使 App 在后台被回收，下次打开也能补记，不会丢单。
   */
  async function pullBills() {
    if (!BillListener || typeof BillListener.getPendingBills !== 'function') {
      return;
    }
    if (pulling) {
      pullAgain = true;
      return;
    }
    pulling = true;
    try {
      const result = await BillListener.getPendingBills();
      const bills = result && Array.isArray(result.bills) ? result.bills : [];
      const idsToAck = [];
      for (const bill of bills) {
        try {
          if (typeof window.addAutoBill === 'function') {
            window.addAutoBill(bill);
          }
          if (bill && bill.id != null) {
            idsToAck.push(String(bill.id));
          }
        } catch (err) {
          console.warn('写入账单失败，稍后重试', bill && bill.id, err);
        }
      }
      if (idsToAck.length > 0 && typeof BillListener.ackBills === 'function') {
        await BillListener.ackBills({ ids: idsToAck });
      }
    } catch (err) {
      console.warn('读取待入账账单失败', err);
    } finally {
      pulling = false;
      if (pullAgain) {
        pullAgain = false;
        pullBills();
      }
    }
  }

  /**
   * 逐个请求通知权限、电池优化白名单。都是系统弹窗，由用户确认，不会静默提权。
   * 这些权限只影响后台存活和保活通知显示，不会影响账本数据本身。
   */
  async function requestBackgroundReliability() {
    if (!isNative || !BillListener) {
      return;
    }

    try {
      if (typeof BillListener.requestNotificationPermission === 'function') {
        await BillListener.requestNotificationPermission();
      }
    } catch (err) {
      console.warn('请求通知权限失败', err);
    }

    try {
      if (typeof BillListener.requestIgnoreBatteryOptimizations === 'function') {
        const result = await BillListener.requestIgnoreBatteryOptimizations();
        if (result && result.ignoring) {
          window.showToast('已加入电池优化白名单');
        } else {
          window.showToast('如弹出电池优化提示，请允许 AutoBill 后台运行');
        }
      }
    } catch (err) {
      console.warn('请求电池优化白名单失败', err);
    }
  }

  /** 查询通知使用权；开启后让系统重新绑定监听服务，并同步账单。 */
  async function refreshListenerState() {
    if (!isNative || !BillListener) {
      return;
    }
    try {
      const result = await BillListener.isEnabled();
      const enabled = !!(result && result.enabled);
      const justEnabled = enabled && lastKnownEnabled === false;
      lastKnownEnabled = enabled;

      if (enabled) {
        // 启动前台保活服务并请求系统重新绑定通知监听
        await BillListener.start();
        await pullBills();
        if (justEnabled) {
          window.showToast('自动记账已开启，后台保活中');
        }

        // 升级/首次启动时自动申请一次后台保活相关权限；之后可用专用按钮重试
        if (justEnabled || !localStorage.getItem('backgroundPermissionsAsked')) {
          localStorage.setItem('backgroundPermissionsAsked', '1');
          requestBackgroundReliability();
        }
      } else {
        // 通知使用权被关闭时，顺便停掉保活前台服务
        try {
          if (typeof BillListener.stop === 'function') {
            await BillListener.stop();
          }
        } catch (err) {
          console.warn('停止保活服务失败', err);
        }
      }
    } catch (err) {
      console.warn('检查通知使用权失败', err);
    }
  }

  /** “后台保活设置”按钮：重新请求通知权限、电池优化白名单并确保保活服务启动。 */
  window.setupKeepAlive = async function () {
    if (!isNative || !BillListener) {
      alert('后台保活设置需要在安卓手机上使用哦！');
      return;
    }
    try {
      const current = await BillListener.isEnabled();
      if (!current || !current.enabled) {
        alert('请先点击“开启自动记账”并授予通知使用权，再设置后台保活。');
        return;
      }
      await BillListener.start();
    } catch (err) {
      console.warn('启动保活服务失败', err);
    }
    await requestBackgroundReliability();
    window.showToast('请在弹出的系统窗口中允许后台运行；如仍被清理，请在应用信息中开启自启动');
  };

  /** 打开应用信息页，方便在国产 ROM 中开启自启动/后台运行。 */
  window.openAutoBillAppSettings = async function () {
    if (!isNative || !BillListener) {
      alert('请在系统设置 → 应用 → AutoBill 中开启自启动/后台运行');
      return;
    }
    try {
      if (typeof BillListener.openAppSettings === 'function') {
        await BillListener.openAppSettings();
      } else {
        alert('请手动打开 系统设置 → 应用 → AutoBill');
      }
    } catch (err) {
      alert('请手动打开 系统设置 → 应用 → AutoBill');
    }
  };

  /** “开启自动记账”按钮：未授权时跳到系统设置，已授权时立即开始监听。 */
  window.setupAutoBill = async function () {
    if (!isNative || !BillListener) {
      alert('自动记账功能需要在安卓手机上运行哦！');
      return;
    }
    try {
      const result = await BillListener.isEnabled();
      if (result && result.enabled) {
        lastKnownEnabled = true;
        const started = await BillListener.start();
        if (started && started.enabled === false) {
          return;
        }
        await pullBills();
        window.showToast('自动记账已开启，后台保活中');
        localStorage.setItem('backgroundPermissionsAsked', '1');
        requestBackgroundReliability();
      } else {
        lastKnownEnabled = false;
        await BillListener.openNotificationSettings();
        window.showToast('请在列表中找到 AutoBill 并开启通知使用权');
      }
    } catch (err) {
      console.error('开启自动记账失败', err);
      alert('操作失败，请手动前往：系统设置 → 应用 → 特殊应用权限 → 通知使用权 → AutoBill');
    }
  };

  // 兼容旧页面里的调用名
  window.enableAutoBill = async function () {
    if (!isNative || !BillListener) {
      alert('自动记账功能需要在安卓手机上运行哦！');
      return;
    }
    try {
      await BillListener.openNotificationSettings();
    } catch (err) {
      alert('请手动去 系统设置 → 应用 → 特殊应用权限 → 通知使用权，找到 AutoBill 并开启');
    }
  };
  window.startAutoBillService = async function () {
    if (!isNative || !BillListener) {
      alert('自动记账功能需要在安卓手机上运行哦！');
      return;
    }
    await refreshListenerState();
  };

  // ---------- 主题色 ----------
  function adjustColor(color, amount) {
    return '#' + color.replace(/^#/, '').replace(/../g, function (part) {
      return ('0' + Math.min(255, Math.max(0, parseInt(part, 16) + amount)).toString(16)).substr(-2);
    });
  }

  function applyThemeColor(color) {
    const btn = document.getElementById('autoBillBtn');
    if (!btn || !/^#[0-9a-fA-F]{6}$/.test(color)) {
      return;
    }
    // 直接设置内联样式即可覆盖 CSS；不能在 JS 的 style 值里写 !important
    btn.style.setProperty('background', 'linear-gradient(135deg, ' + color + ', ' + adjustColor(color, -20) + ')');
    btn.style.setProperty('box-shadow', '0 4px 15px ' + color + '66');
  }

  function initTheme() {
    const settingsBtn = document.getElementById('settingsBtn');
    const colorPicker = document.getElementById('colorPicker');
    if (!settingsBtn || !colorPicker) {
      return;
    }

    const savedColor = localStorage.getItem('userThemeColor');
    if (savedColor && /^#[0-9a-fA-F]{6}$/.test(savedColor)) {
      applyThemeColor(savedColor);
      colorPicker.value = savedColor;
    }

    settingsBtn.addEventListener('click', function () {
      colorPicker.click();
    });

    colorPicker.addEventListener('input', function (e) {
      applyThemeColor(e.target.value);
      localStorage.setItem('userThemeColor', e.target.value);
    });
  }

  function init() {
    initTheme();

    if (!BillListener) {
      return;
    }

    try {
      BillListener.addListener('bill', function () {
        pullBills();
      });
    } catch (err) {
      console.warn('注册账单监听失败', err);
    }

    // 启动时同步一次；从系统设置页返回时再同步一次
    refreshListenerState();
    document.addEventListener('visibilitychange', function () {
      if (!document.hidden) {
        refreshListenerState();
      }
    });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
