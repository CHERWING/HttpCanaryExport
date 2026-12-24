package com.hcyexport.module;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.os.Build;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 把模块设置注入 HttpCanary 的设置页面。
 *
 * 不依赖它的设置页类名：靠标题/类名识别设置页，优先把面板插进页面
 * ScrollView 的顶部（跟着页面滚动），找不到就以卡片形式贴在页面底部。
 * 面板可折叠，默认展开。
 */
public final class SettingsPanel {
    private static final String TAG = "HcyExport";
    private static final String PANEL_TAG = "hcy_mcp_panel";
    private static final String STATUS_TAG = "hcy_mcp_status";
    private static final String ADDR_TAG = "hcy_mcp_addr";
    private static final String TOKEN_TAG = "hcy_mcp_token";
    private static final String REDACT_KEYS_TAG = "hcy_mcp_redact_keys";
    private static final String REDACT_LIST_TAG = "hcy_mcp_redact_list";
    // Token 默认打码，避免截图/投屏时明文外泄；点按 Token 行才显示，
    // 离开设置页再回来（install 再次被调用）自动恢复打码。
    private static boolean tokenVisible = false;

    private SettingsPanel() {
    }

    public static boolean isSettingsActivity(Activity activity) {
        String className = activity.getClass().getName();
        CharSequence title = activity.getTitle();
        String titleText = title == null ? "" : title.toString();
        return className.contains("Setting")
                || titleText.contains("设置")
                || titleText.toLowerCase(java.util.Locale.US).contains("setting");
    }

    public static void install(Activity activity) {
        if (!isSettingsActivity(activity)) return;
        View decor = activity.getWindow().getDecorView();
        View existing = decor.findViewWithTag(PANEL_TAG);
        if (existing != null) {
            tokenVisible = false;
            refresh(activity, decor);
            return;
        }
        try {
            View panel = buildPanel(activity);
            ViewGroup scrollChild = findScrollChild(decor);
            if (scrollChild != null) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                int m = dp(activity, 12);
                lp.setMargins(m, m, m, m);
                panel.setLayoutParams(lp);
                scrollChild.addView(panel, 0);
            } else if (decor instanceof ViewGroup) {
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM);
                int m = dp(activity, 12);
                lp.setMargins(m, m, m, m);
                panel.setLayoutParams(lp);
                ((ViewGroup) decor).addView(panel);
            }
            Log.i(TAG, "settings panel injected into "
                    + activity.getClass().getName());
        } catch (Throwable t) {
            Log.w(TAG, "inject settings panel failed", t);
        }
    }

    private static ViewGroup findScrollChild(View view) {
        if (view instanceof ScrollView) {
            View child = ((ScrollView) view).getChildAt(0);
            if (child instanceof ViewGroup) return (ViewGroup) child;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                ViewGroup found = findScrollChild(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 面板 UI

    private static View buildPanel(final Activity activity) {
        final McpSettings settings = new McpSettings(activity);
        final McpServer server = McpServer.get(activity);

        LinearLayout panel = new LinearLayout(activity);
        panel.setTag(PANEL_TAG);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(activity, 12));
        bg.setStroke(dp(activity, 1), 0xFFE0E0E0);
        panel.setBackground(bg);
        panel.setElevation(dp(activity, 4));
        int pad = dp(activity, 16);
        panel.setPadding(pad, pad, pad, pad);

        final TextView header = new TextView(activity);
        header.setText("历史导出 · MCP 服务  ▾");
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        header.setTextColor(0xFF263238);
        panel.addView(header);

        final LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        panel.addView(body);
        header.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = body.getVisibility() != View.VISIBLE;
                body.setVisibility(show ? View.VISIBLE : View.GONE);
                header.setText("历史导出 · MCP 服务  " + (show ? "▾" : "▸"));
            }
        });

        TextView desc = text(activity,
                "让 AI 客户端通过 MCP 查询/导出抓包历史。历史列表里左右滑动某一行也可直接导出。");
        body.addView(desc);

        Switch enableSwitch = styleSwitch(new Switch(activity));
        enableSwitch.setText("启用 MCP 服务");
        enableSwitch.setChecked(settings.isEnabled());
        enableSwitch.setOnCheckedChangeListener(
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        settings.setEnabled(checked);
                        server.restart();
                        refresh(activity,
                                activity.getWindow().getDecorView());
                    }
                });
        body.addView(enableSwitch);

        TextView status = text(activity, "");
        status.setTag(STATUS_TAG);
        body.addView(status);

        TextView addr = text(activity, "");
        addr.setTag(ADDR_TAG);
        addr.setTextIsSelectable(true);
        body.addView(addr);

        final TextView token = text(activity, "");
        token.setTag(TOKEN_TAG);
        token.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tokenVisible = !tokenVisible;
                refresh(activity, activity.getWindow().getDecorView());
            }
        });
        body.addView(token);

        LinearLayout buttons = new LinearLayout(activity);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        Button copy = styledButton(activity, "复制客户端配置");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) activity
                        .getSystemService(Context.CLIPBOARD_SERVICE);
                String url = settings.endpointUrl();
                String hint = "已复制。电脑端先执行 adb forward tcp:"
                        + settings.getPort() + " tcp:" + settings.getPort();
                if (settings.isLanEnabled()) {
                    NetUtil.Addr preferred = NetUtil.preferredLanAddress();
                    if (preferred != null) {
                        url = preferred.url(settings.getPort());
                        hint = "已复制局域网地址配置：" + url;
                    }
                }
                cm.setPrimaryClip(ClipData.newPlainText(
                        "httpcanary-mcp", settings.clientConfigJson(url)));
                Toast.makeText(activity, hint, Toast.LENGTH_LONG).show();
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        copyLp.rightMargin = dp(activity, 8);
        copy.setLayoutParams(copyLp);
        buttons.addView(copy);
        Button reset = styledButton(activity, "重置 Token");
        reset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                settings.resetToken();
                tokenVisible = false;
                refresh(activity, activity.getWindow().getDecorView());
                Toast.makeText(activity, "Token 已重置，客户端配置需更新",
                        Toast.LENGTH_SHORT).show();
            }
        });
        reset.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        buttons.addView(reset);
        body.addView(buttons);

        Switch redactSwitch = styleSwitch(new Switch(activity));
        redactSwitch.setText("查询结果默认脱敏（Token/Cookie）");
        redactSwitch.setChecked(settings.isRedactDefault());
        redactSwitch.setOnCheckedChangeListener(
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        settings.setRedactDefault(checked);
                    }
                });
        body.addView(redactSwitch);

        Switch exportRedactSwitch = styleSwitch(new Switch(activity));
        exportRedactSwitch.setText("导出时扫描并清洗敏感信息（Cookie/Token 等）");
        exportRedactSwitch.setChecked(settings.isExportRedact());
        exportRedactSwitch.setOnCheckedChangeListener(
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        settings.setExportRedact(checked);
                    }
                });
        body.addView(exportRedactSwitch);

        TextView redactKeysStatus = text(activity, "");
        redactKeysStatus.setTag(REDACT_KEYS_TAG);
        body.addView(redactKeysStatus);
        Button redactListButton = styledButton(activity, "");
        redactListButton.setTag(REDACT_LIST_TAG);
        redactListButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSavedRedactKeys(activity, settings);
            }
        });
        body.addView(redactListButton);

        Switch lanSwitch = styleSwitch(new Switch(activity));
        lanSwitch.setText("允许局域网访问（危险：抓包数据含真实 Token）");
        lanSwitch.setChecked(settings.isLanEnabled());
        lanSwitch.setOnCheckedChangeListener(
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        settings.setLanEnabled(checked);
                        server.restart();
                        refresh(activity,
                                activity.getWindow().getDecorView());
                        if (checked) {
                            Toast.makeText(activity,
                                    "已监听局域网，请确保网络可信且 Token 不外泄",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
        body.addView(lanSwitch);

        Switch ipv6Switch = styleSwitch(new Switch(activity));
        ipv6Switch.setText("允许 IPv6 监听");
        ipv6Switch.setChecked(settings.isIpv6Enabled());
        ipv6Switch.setOnCheckedChangeListener(
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        settings.setIpv6Enabled(checked);
                        server.restart();
                        refresh(activity,
                                activity.getWindow().getDecorView());
                    }
                });
        body.addView(ipv6Switch);

        LinearLayout portRow = new LinearLayout(activity);
        portRow.setOrientation(LinearLayout.HORIZONTAL);
        portRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView portLabel = text(activity, "端口");
        portRow.addView(portLabel);
        final EditText portEdit = new EditText(activity);
        portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEdit.setText(String.valueOf(settings.getPort()));
        portEdit.setLayoutParams(new LinearLayout.LayoutParams(
                dp(activity, 100), ViewGroup.LayoutParams.WRAP_CONTENT));
        portRow.addView(portEdit);
        Button applyPort = styledButton(activity, "应用并重启服务");
        applyPort.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    int port = Integer.parseInt(
                            portEdit.getText().toString().trim());
                    if (port < 1024 || port > 65535) {
                        throw new NumberFormatException();
                    }
                    settings.setPort(port);
                    server.restart();
                    refresh(activity, activity.getWindow().getDecorView());
                } catch (NumberFormatException e) {
                    Toast.makeText(activity, "端口需在 1024-65535 之间",
                            Toast.LENGTH_SHORT).show();
                }
            }
        });
        portRow.addView(applyPort);
        body.addView(portRow);

        refresh(activity, panel);
        return panel;
    }

    private static void refresh(Activity activity, View root) {
        McpSettings settings = new McpSettings(activity);
        McpServer server = McpServer.get(activity);
        TextView status = root.findViewWithTag(STATUS_TAG);
        if (status != null) status.setText("状态：" + server.statusText());
        TextView addr = root.findViewWithTag(ADDR_TAG);
        if (addr != null) {
            addr.setText(addressText(settings));
        }
        TextView redactKeys = root.findViewWithTag(REDACT_KEYS_TAG);
        if (redactKeys != null) {
            java.util.Set<String> keys = settings.getRedactKeys();
            redactKeys.setText(keys == null
                    ? "开关开着时，滑动导出会扫描那一条历史让你勾选；勾选只对本次导出，"
                            + "点弹窗里的「保存清洗参数到设置」才会记到设置；"
                            + "MCP 查询脱敏共用同一份名单"
                    : "开关开着时，滑动导出会扫描那一条历史让你勾选"
                            + "（已保存 " + keys.size()
                            + " 个，MCP 查询脱敏共用）");
        }
        Button redactListButton = root.findViewWithTag(REDACT_LIST_TAG);
        if (redactListButton != null) {
            java.util.Set<String> keys = settings.getRedactKeys();
            redactListButton.setText(keys == null
                    ? "已保存的清洗参数：无（默认规则）"
                    : "已保存的清洗参数（" + keys.size() + " 个）›");
        }
        TextView token = root.findViewWithTag(TOKEN_TAG);
        if (token != null) {
            String value = settings.getToken();
            if (tokenVisible) {
                token.setText("Token：" + value + "（点按隐藏）");
                token.setTextIsSelectable(true);
            } else {
                String masked = value.length() > 8
                        ? value.substring(0, 4) + "••••••••"
                                + value.substring(value.length() - 4)
                        : "••••••••";
                token.setText("Token：" + masked + "（点按显示完整）");
                token.setTextIsSelectable(false);
            }
        }
    }

    /** 本机模式只显示回环地址；局域网模式列出全部网卡的 IPv4/IPv6 地址。 */
    /** 已保存的清洗参数弹窗：取消勾选即移除，保存后生效。 */
    private static void showSavedRedactKeys(final Activity activity,
                                            final McpSettings settings) {
        java.util.Set<String> keys = settings.getRedactKeys();
        if (keys == null || keys.isEmpty()) {
            LinearLayout layout = DialogUi.card(activity, "已保存的清洗参数",
                    "还没有保存过清洗参数，当前使用默认规则。\n\n"
                            + "滑动导出时勾选参数，点「保存清洗参数到设置」，"
                            + "就会记到这里。");
            Button ok = DialogUi.button(activity, "知道了", true);
            layout.addView(DialogUi.buttonRow(activity, ok));
            final android.app.Dialog dialog = DialogUi.show(activity, layout);
            ok.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                }
            });
            return;
        }
        final java.util.List<String> sorted =
                new java.util.ArrayList<>(keys);
        java.util.Collections.sort(sorted);
        final boolean[] checked = new boolean[sorted.size()];
        java.util.Arrays.fill(checked, true);

        LinearLayout layout = DialogUi.card(activity, "已保存的清洗参数",
                "取消勾选即移除，保存后生效");
        LinearLayout listContent = new LinearLayout(activity);
        listContent.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < sorted.size(); i++) {
            listContent.addView(DialogUi.checkRow(activity, sorted.get(i),
                    null, checked, i));
        }
        layout.addView(DialogUi.scrollList(activity, listContent));

        Button restore = DialogUi.button(activity, "恢复默认", false);
        Button cancel = DialogUi.button(activity, "取消", false);
        Button save = DialogUi.button(activity, "保存", true);
        layout.addView(DialogUi.buttonRow(activity, restore, cancel, save));
        final android.app.Dialog dialog = DialogUi.show(activity, layout);
        restore.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                settings.clearRedactKeys();
                dialog.dismiss();
                refresh(activity, activity.getWindow().getDecorView());
                Toast.makeText(activity, "已恢复默认清洗规则",
                        Toast.LENGTH_SHORT).show();
            }
        });
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                java.util.Set<String> remaining = new java.util.HashSet<>();
                for (int i = 0; i < sorted.size(); i++) {
                    if (checked[i]) remaining.add(sorted.get(i));
                }
                if (remaining.isEmpty()) {
                    settings.clearRedactKeys();
                    Toast.makeText(activity, "已全部取消，恢复默认清洗规则",
                            Toast.LENGTH_SHORT).show();
                } else {
                    settings.setRedactKeys(remaining);
                    Toast.makeText(activity,
                            "已保存 " + remaining.size() + " 个清洗参数",
                            Toast.LENGTH_SHORT).show();
                }
                dialog.dismiss();
                refresh(activity, activity.getWindow().getDecorView());
            }
        });
    }

    private static final int ACCENT = 0xFF6C7CF0;

    private static Button styledButton(Activity activity, String label) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        button.setTextColor(0xFF3949AB);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFEEF1FB);
        bg.setCornerRadius(dp(activity, 10));
        button.setBackground(bg);
        button.setStateListAnimator(null);
        button.setMinHeight(dp(activity, 42));
        button.setPadding(dp(activity, 14), dp(activity, 8),
                dp(activity, 14), dp(activity, 8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 6);
        lp.bottomMargin = dp(activity, 6);
        button.setLayoutParams(lp);
        return button;
    }

    private static Switch styleSwitch(Switch sw) {
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        sw.setTextColor(0xFF263238);
        sw.setPadding(0, dp(sw.getContext(), 7), 0, dp(sw.getContext(), 7));
        if (Build.VERSION.SDK_INT >= 23) {
            ColorStateList thumb = new ColorStateList(
                    new int[][]{{android.R.attr.state_checked}, {}},
                    new int[]{ACCENT, 0xFFECEFF1});
            ColorStateList track = new ColorStateList(
                    new int[][]{{android.R.attr.state_checked}, {}},
                    new int[]{0xFFC5CBF5, 0xFFCFD8DC});
            sw.setThumbTintList(thumb);
            sw.setTrackTintList(track);
        }
        return sw;
    }

    private static String addressText(McpSettings settings) {
        int port = settings.getPort();
        StringBuilder sb = new StringBuilder();
        sb.append("本机：http://127.0.0.1:").append(port).append("/mcp");
        if (settings.isIpv6Enabled()) {
            sb.append("\n本机 IPv6：http://[::1]:").append(port).append("/mcp");
        }
        sb.append("\n电脑端转发：adb forward tcp:").append(port)
                .append(" tcp:").append(port);
        if (settings.isLanEnabled()) {
            java.util.List<NetUtil.Addr> addrs = new java.util.ArrayList<>();
            for (NetUtil.Addr a : NetUtil.localAddresses()) {
                if (a.ipv6 && !settings.isIpv6Enabled()) continue;
                addrs.add(a);
            }
            if (addrs.isEmpty()) {
                sb.append("\n局域网：未检测到网卡地址");
            } else {
                sb.append("\n局域网地址（全部网卡）：");
                for (NetUtil.Addr a : addrs) {
                    sb.append("\n· ").append(a.url(port))
                            .append("  (").append(a.iface)
                            .append(a.ipv6 ? ", IPv6" : ", IPv4")
                            .append(a.linkLocal ? ", 链路本地" : "")
                            .append(")");
                }
                for (NetUtil.Addr a : addrs) {
                    if (a.isPublicIpv6()) {
                        sb.append("\n注意：含公网 IPv6 地址，局域网模式下")
                                .append("该地址也可能被外网访问（有 Token 鉴权，")
                                .append("不用时建议关掉局域网开关）");
                        break;
                    }
                }
            }
        }
        return sb.toString();
    }

    private static TextView text(Activity activity, String value) {
        TextView tv = new TextView(activity);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextColor(0xFF455A64);
        tv.setPadding(0, dp(activity, 4), 0, dp(activity, 4));
        return tv;
    }

    private static int dp(Activity activity, int value) {
        return dp((Context) activity, value);
    }

    private static int dp(Context context, int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                value, context.getResources().getDisplayMetrics());
    }
}
