package com.desk.monitorx;

/**
 * 电源控制请求体的拼装（由 SettingsActivity.power 抽出，纯逻辑、无 Android 依赖，
 * 可在 JVM 上单测 —— 见 app-native/tests/PowerActionsTest.java）。
 *
 * 服务端约定（HttpRouter.cs /api/power）：action 白名单 lock|sleep|restart|shutdown；
 * token 是电源口令；confirm:true 是服务端强制的二次确认标记，缺了直接 400。
 */
public final class PowerActions {
    private PowerActions() {}

    public static String body(String action, String token) {
        return "{\"action\":\"" + esc(action)
                + "\",\"token\":\"" + esc(token)
                + "\",\"confirm\":true}";
    }

    /** 杀进程请求体（/api/proc/kill，同样强制 confirm:true）。 */
    public static String killBody(int pid) {
        return "{\"pid\":" + pid + ",\"confirm\":true}";
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }
}
