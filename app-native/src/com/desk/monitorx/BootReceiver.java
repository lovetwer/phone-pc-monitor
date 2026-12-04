package com.desk.monitorx;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自启（规格 §3.5：靠前台服务常驻，Flyme 还需在设置页开自启动权限）。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (i == null || i.getAction() == null) return;
        String a = i.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            Cfg.get().load(c);
            if (Cfg.get().hasServer()) Svc.start(c);
            // 直接进副屏界面（专机专用：开机即用）
            Intent ui = new Intent(c, MainActivity.class);
            ui.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(ui);
        }
    }
}
