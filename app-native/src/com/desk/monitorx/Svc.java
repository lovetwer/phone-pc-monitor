package com.desk.monitorx;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * 前台服务：国产 ROM（Flyme/MIUI/ColorOS）不挂常驻通知就会被杀后台，
 * 而这块屏是当副屏一直亮着的（规格 §3.5）。
 */
public class Svc extends Service {
    private static final String CH = "monitorx";

    public static void start(Context c) {
        Intent i = new Intent(c, Svc.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            NotificationChannel c = new NotificationChannel(CH, "MonitorX 运行中", NotificationManager.IMPORTANCE_MIN);
            c.setShowBadge(false);
            nm.createNotificationChannel(c);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        startForeground(1, build(this, pi, "副屏监控运行中"));
        return START_STICKY;
    }

    private static Notification build(Context c, PendingIntent pi, String text) {
        Notification n = (Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(c, CH)
                : new Notification.Builder(c))
                .setContentTitle("MonitorX")
                .setContentText(text)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
        return n;
    }

    /**
     * 链路异常写进常驻通知。面板画布必须和基线 dashboard.html 逐像素对齐，
     * 错误原因不能往上糊；顶栏那颗胶囊只有"在线/离线"两档，说不清是断网还是掉令牌。
     */
    private static volatile String lastNote = null;

    public static void note(Context c, String text) {
        if (text == null) text = "";
        // 轮询兜底每秒都会报一次"运行中"，重复 notify 会让通知栏一直闪
        if (text.equals(lastNote)) return;
        lastNote = text;
        NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        PendingIntent pi = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class),
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        try {
            nm.notify(1, build(c, pi, text));
        } catch (Exception ignored) { }
    }

    @Override
    public IBinder onBind(Intent i) { return null; }
}
