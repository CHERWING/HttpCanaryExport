package de.robv.android.xposed;

/** 编译期桩，见 IXposedHookLoadPackage 说明。 */
public final class XposedBridge {
    private XposedBridge() {
    }

    public static void log(String text) {
    }

    public static void log(Throwable t) {
    }
}
