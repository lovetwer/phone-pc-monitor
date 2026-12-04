package com.desk.monitorx;

/** 设置页的文本小工具（由 SettingsActivity 机械拆出，只搬代码不改行为）。 */
public final class SettingsText {

public static boolean empty(String s) {
    return s == null || s.isEmpty();
}

public static String shortTok(String t) {
    return t.length() <= 6 ? t : t.substring(0, 6) + "…";
}

public static String dots(int n) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < Math.min(n, 12); i++) sb.append('•');
    return sb.toString();
}

public static String textOf(SettingsItem it, int noteId) {
    return it.id == noteId ? it.value : it.label;
}
}
