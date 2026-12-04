package com.desk.monitorx;

/** 设置页的一行控件模型（由 SettingsActivity 机械拆出，只搬代码不改行为）。 */
public final class SettingsItem {
    int kind, col, id;
    String label = "";
    String value = "";
    String[] opts;
    int[] optIds;
    int sel = -1;
    boolean action;        // SEG：true=瞬时按钮（电源/音量/工具），false=选择器
    boolean pwd;           // FIELD
    float lo, hi, step, v; // SLIDER
    float l, t, r, b;      // layout() 写入
    float[] edges;         // SEG 每个按钮的左右边界
    float boxL, boxT, boxW, boxH;
    An tw;                 // 开关补间 / 段控药丸滑动（transition .18s）
}
