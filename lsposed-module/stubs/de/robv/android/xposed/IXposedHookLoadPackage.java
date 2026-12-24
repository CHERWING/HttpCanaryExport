package de.robv.android.xposed;

import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 编译期桩（compileOnly）：只声明本模块用到的签名，运行时由 LSPosed 提供真实实现，
 * 桩类不会打进 APK 的 dex。签名与 Xposed API 82 保持一致。
 */
public interface IXposedHookLoadPackage {
    void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable;
}
