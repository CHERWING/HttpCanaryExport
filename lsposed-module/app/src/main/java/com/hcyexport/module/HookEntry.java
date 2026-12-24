package com.hcyexport.module;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.app.Dialog;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed 入口：只作用于 HttpCanary 主进程。
 *
 * 不猜历史记录页的混淆类名，而是 Hook Activity.onResume 后给页面装上
 * 滑动拦截（见 SwipeExportCallback）：在历史记录列表里左右滑动某一行，
 * 即可导出那一次抓包。没有悬浮按钮。
 *
 * 另外在进程启动时拉起内嵌 MCP Server（见 McpServer），
 * 并把模块设置面板注入 HttpCanary 的设置页面（见 SettingsPanel）。
 */
public class HookEntry implements IXposedHookLoadPackage {
    private static final String TAG = "HcyExport";
    private static final String[] TARGET_PACKAGES = {
            "com.guoshi.httpcanary",
            "com.guoshi.httpcanary.premium"
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        boolean target = false;
        for (String pkg : TARGET_PACKAGES) {
            if (pkg.equals(lpparam.packageName)) target = true;
        }
        if (!target) return;
        if (!lpparam.packageName.equals(lpparam.processName)) return; // 只挂主进程

        XposedBridge.log(TAG + ": hooking " + lpparam.packageName);
        // 进程启动即拉起 MCP 服务（设置里关掉则不启动）
        XposedHelpers.findAndHookMethod(Application.class, "attach",
                Context.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Context context = (Context) param.args[0];
                            McpServer.get(context).ensureStarted();
                        } catch (Throwable t) {
                            Log.w(TAG, "start MCP server failed", t);
                        }
                    }
                });
        XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Activity activity = (Activity) param.thisObject;
                try {
                    McpServer.get(activity).ensureStarted();
                } catch (Throwable t) {
                    Log.w(TAG, "ensure MCP server failed", t);
                }
                try {
                    SettingsPanel.install(activity);
                } catch (Throwable t) {
                    Log.w(TAG, "install settings panel failed", t);
                }
                try {
                    SwipeExportCallback.install(activity,
                            new SwipeExportCallback.Listener() {
                                @Override
                                public void onSwipeExport(Activity act,
                                                          String dateText,
                                                          int count,
                                                          String durationText) {
                                    confirmExportSession(act, dateText,
                                            count, durationText);
                                }
                            });
                } catch (Throwable t) {
                    Log.w(TAG, "install swipe export failed", t);
                }
                try {
                    FavoriteSelectCallback.install(activity,
                            new FavoriteSelectCallback.Listener() {
                                @Override
                                public void onExportFavorites(Activity act,
                                                              List<String> rowKeys) {
                                    confirmExportFavorites(act, rowKeys);
                                }
                            });
                } catch (Throwable t) {
                    Log.w(TAG, "install favorite select failed", t);
                }
            }
        });
    }

    /**
     * 滑动导出：设置里导出清洗开关开着时，先扫描这一条历史（不是全部
     * 历史）里出现的参数，弹窗勾选要清洗的，再导出；开关关着不扫描，
     * 直接原样确认导出。弹窗里有独立的「保存清洗参数到设置」按钮，
     * 点它就把当前勾选记到设置，不用先导出；导出本身不保存。
     */
    /** 清洗弹窗选完后执行导出：rules 为 null 表示原样导出。 */
    private interface RulesExport {
        void run(Redactor.Rules rules);
    }

    /**
     * 收藏多选导出：点操作栏「导出」后走和滑动导出同一套清洗流程——
     * 开关开着先扫描选中记录的参数弹窗勾选，关着直接原样确认。
     */
    private void confirmExportFavorites(final Activity activity,
                                        final List<String> rowKeys) {
        if (!new McpSettings(activity).isExportRedact()) {
            showConfirm(activity, "导出选中的收藏？",
                    "已选 " + rowKeys.size() + " 条\n"
                            + "将导出为 HAR + JSON 到 Download/HttpCanaryExport/",
                    new Runnable() {
                        @Override
                        public void run() {
                            runFavoritesExport(activity, rowKeys, null);
                        }
                    });
            return;
        }
        Toast.makeText(activity, "正在扫描选中的收藏…",
                Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                Exporter.SessionScan scan = null;
                try {
                    scan = Exporter.scanSelectedFavorites(
                            activity.getApplicationContext(), rowKeys);
                } catch (Throwable t) {
                    Log.w(TAG, "scan favorites failed", t);
                }
                final Exporter.SessionScan result = scan;
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (result == null || result.candidates.isEmpty()
                                || result.recordCount == 0) {
                            runFavoritesExport(activity, rowKeys, null);
                        } else {
                            showRedactPicker(activity, "导出选中的收藏",
                                    "收藏选中 " + result.recordCount + " 条",
                                    result, new RulesExport() {
                                        @Override
                                        public void run(Redactor.Rules rules) {
                                            runFavoritesExport(activity,
                                                    rowKeys, rules);
                                        }
                                    });
                        }
                    }
                });
            }
        }, "hcy-scan-favorites").start();
    }

    private void runFavoritesExport(final Activity activity,
                                    final List<String> rowKeys,
                                    final Redactor.Rules rules) {
        runExport(activity, new java.util.concurrent.Callable<Exporter.Result>() {
            @Override
            public Exporter.Result call() throws Exception {
                return Exporter.exportSelectedFavoritesWithRules(
                        activity.getApplicationContext(), rowKeys, rules);
            }
        });
    }

    private void confirmExportSession(final Activity activity,
                                      final String dateText,
                                      final int count,
                                      final String durationText) {
        // 扫描勾选由设置里的导出清洗开关决定：关 = 不扫描，直接原样确认导出
        if (!new McpSettings(activity).isExportRedact()) {
            showPlainConfirm(activity, dateText, count, durationText);
            return;
        }
        Toast.makeText(activity, "正在扫描这次抓包…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                Exporter.SessionScan scan = null;
                try {
                    scan = Exporter.scanSessionRedactCandidates(
                            activity.getApplicationContext(),
                            dateText, durationText);
                } catch (Throwable t) {
                    Log.w(TAG, "scan session failed", t);
                }
                final Exporter.SessionScan result = scan;
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (result == null || result.candidates.isEmpty()) {
                            showPlainConfirm(activity, dateText, count,
                                    durationText);
                        } else {
                            showRedactPicker(activity, "导出这次抓包",
                                    dateText + " · " + result.recordCount
                                            + " 条记录",
                                    result, new RulesExport() {
                                        @Override
                                        public void run(Redactor.Rules rules) {
                                            runExportSession(activity, dateText,
                                                    count, durationText, rules);
                                        }
                                    });
                        }
                    }
                });
            }
        }, "hcy-scan-session").start();
    }

    private void showConfirm(final Activity activity, String title,
                             String message, final Runnable onExport) {
        LinearLayout layout = DialogUi.card(activity, title, message);
        Button cancel = DialogUi.button(activity, "取消", false);
        Button export = DialogUi.button(activity, "导出", true);
        layout.addView(DialogUi.buttonRow(activity, cancel, export));
        final Dialog dialog = DialogUi.show(activity, layout);
        cancel.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                dialog.dismiss();
            }
        });
        export.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                dialog.dismiss();
                onExport.run();
            }
        });
    }

    private void showPlainConfirm(final Activity activity,
                                  final String dateText,
                                  final int count,
                                  final String durationText) {
        showConfirm(activity, "导出这次抓包？",
                dateText + " · " + count + " 条记录\n"
                        + "将导出为 HAR + JSON 到 Download/HttpCanaryExport/",
                new Runnable() {
                    @Override
                    public void run() {
                        runExportSession(activity, dateText, count,
                                durationText, null);
                    }
                });
    }

    private void showRedactPicker(final Activity activity,
                                  final String title,
                                  final String summaryText,
                                  Exporter.SessionScan scan,
                                  final RulesExport export) {
        final McpSettings settings = new McpSettings(activity);
        final List<Exporter.RedactCandidate> candidates = scan.candidates;
        Set<String> saved = settings.getRedactKeys();
        final boolean[] checked = new boolean[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            Exporter.RedactCandidate c = candidates.get(i);
            checked[i] = saved != null
                    ? saved.contains(Redactor.normalize(c.name))
                    : c.sensitiveDefault;
        }

        LinearLayout layout = DialogUi.card(activity, title,
                summaryText + "\n勾选要清洗的参数（替换成 ***），"
                        + "不勾的原样保留");
        LinearLayout listContent = new LinearLayout(activity);
        listContent.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < candidates.size(); i++) {
            Exporter.RedactCandidate c = candidates.get(i);
            listContent.addView(DialogUi.checkRow(activity, c.name,
                    "×" + c.count + " · " + c.sources, checked, i));
        }
        layout.addView(DialogUi.scrollList(activity, listContent));

        // 保存是独立动作：点它就把当前勾选记到设置，不用先导出
        final Button saveButton = DialogUi.button(activity,
                "保存清洗参数到设置", false);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        saveLp.topMargin = DialogUi.dp(activity, 12);
        saveButton.setLayoutParams(saveLp);
        saveButton.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                Set<String> selected = selectedKeys(checked, candidates);
                settings.setRedactKeys(selected);
                saveButton.setText("已保存 " + selected.size()
                        + " 个清洗参数到设置 ✓");
                Toast.makeText(activity,
                        "已保存 " + selected.size() + " 个清洗参数到设置",
                        Toast.LENGTH_SHORT).show();
            }
        });
        layout.addView(saveButton);

        Button raw = DialogUi.button(activity, "原样导出", false);
        Button cancel = DialogUi.button(activity, "取消", false);
        Button cleaned = DialogUi.button(activity, "清洗导出", true);
        layout.addView(DialogUi.buttonRow(activity, raw, cancel, cleaned));
        final Dialog dialog = DialogUi.show(activity, layout);
        raw.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                dialog.dismiss();
                export.run(null);
            }
        });
        cancel.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                dialog.dismiss();
            }
        });
        cleaned.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                dialog.dismiss();
                export.run(new Redactor.Rules(
                        selectedKeys(checked, candidates)));
            }
        });
    }

    private Set<String> selectedKeys(
            boolean[] checked, List<Exporter.RedactCandidate> candidates) {
        Set<String> selected = new HashSet<>();
        for (int i = 0; i < candidates.size(); i++) {
            if (checked[i]) {
                selected.add(Redactor.normalize(candidates.get(i).name));
            }
        }
        return selected;
    }

    private void runExportSession(final Activity activity,
                                  final String dateText,
                                  final int count,
                                  final String durationText,
                                  final Redactor.Rules rules) {
        runExport(activity, new java.util.concurrent.Callable<Exporter.Result>() {
            @Override
            public Exporter.Result call() throws Exception {
                return Exporter.exportSessionWithRules(
                        activity.getApplicationContext(),
                        dateText, count, durationText, rules);
            }
        });
    }

    private void runExport(final Activity activity,
                           final java.util.concurrent.Callable<Exporter.Result> task) {
        Toast.makeText(activity, "正在导出…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final Exporter.Result result = task.call();
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            showResultDialog(activity, result);
                        }
                    });
                } catch (final Throwable t) {
                    Log.e(TAG, "export failed", t);
                    XposedBridge.log(t);
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            LinearLayout layout = DialogUi.card(activity,
                                    "导出失败", String.valueOf(t));
                            Button ok = DialogUi.button(activity,
                                    "知道了", true);
                            layout.addView(DialogUi.buttonRow(activity, ok));
                            final Dialog dialog =
                                    DialogUi.show(activity, layout);
                            ok.setOnClickListener(
                                    new android.view.View.OnClickListener() {
                                        @Override
                                        public void onClick(
                                                android.view.View v) {
                                            dialog.dismiss();
                                        }
                                    });
                        }
                    });
                }
            }
        }, "hcy-export").start();
    }

    private void showResultDialog(final Activity activity, final Exporter.Result result) {
        String message = "已导出 " + result.count + " 条"
                + (result.withBody < result.count
                        ? "（其中 " + result.withBody + " 条带完整报文，其余只有索引）"
                        : "（全部带完整报文）")
                + (result.redacted ? "\n已清洗 Cookie/Token 等敏感信息" : "")
                + (result.matchedBy == null ? "" : "\n" + result.matchedBy)
                + "\n\n" + result.harPath + "\n" + result.jsonPath;
        LinearLayout layout = DialogUi.card(activity, "导出完成", message);
        Button close = DialogUi.button(activity, "关闭", false);
        Button share = DialogUi.button(activity, "分享 HAR", true);
        layout.addView(DialogUi.buttonRow(activity, close, share));
        final Dialog dialog = DialogUi.show(activity, layout);
        close.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                dialog.dismiss();
            }
        });
        share.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                dialog.dismiss();
                shareHar(activity, result.harUri);
            }
        });
    }

    private void shareHar(Activity activity, Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(intent, "分享 HAR 文件"));
        } catch (Throwable t) {
            Toast.makeText(activity, "分享失败，文件已在 Download/HttpCanaryExport/",
                    Toast.LENGTH_LONG).show();
        }
    }
}
