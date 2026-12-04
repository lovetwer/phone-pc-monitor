package com.desk.monitorx;

/** 纯 JVM 测试（无 Android 依赖）：javac 后直接 java 运行，失败抛 AssertionError。 */
public final class PowerActionsTest {
    public static void main(String[] args) {
        eq("{\"action\":\"lock\",\"token\":\"abc\",\"confirm\":true}",
                PowerActions.body("lock", "abc"));
        // 口令带引号/反斜杠必须转义，否则拼出来的 JSON 是坏的
        eq("{\"action\":\"shutdown\",\"token\":\"a\\\"b\\\\c\",\"confirm\":true}",
                PowerActions.body("shutdown", "a\"b\\c"));
        eq("{\"pid\":1234,\"confirm\":true}", PowerActions.killBody(1234));
        System.out.println("PowerActionsTest: all passed");
    }

    private static void eq(String want, String got) {
        if (!want.equals(got)) throw new AssertionError("want " + want + " got " + got);
    }
}
