package com.desk.monitorx;

/**
 * 后台线程的统一入口（由 MainActivity 散落的 new Thread 收拢而来）：
 * 全应用的短命后台任务都从这里起，命名一致、daemon 化，
 * 排查时 logcat/线程列表里一眼能认出来源。只管创建，不改各任务自己的循环逻辑。
 */
public final class Bg {
    private Bg() {}

    public static Thread run(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        return t;
    }
}
