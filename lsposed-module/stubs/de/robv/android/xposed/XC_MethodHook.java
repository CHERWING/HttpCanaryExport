package de.robv.android.xposed;

import java.lang.reflect.Member;

/** 编译期桩，见 IXposedHookLoadPackage 说明。 */
public abstract class XC_MethodHook {
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    public static class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;

        public Object getResult() {
            return null;
        }

        public void setResult(Object result) {
        }
    }

    public class Unhook {
        public void unhook() {
        }
    }
}
