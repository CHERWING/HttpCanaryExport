package com.hcyexport.module;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 统一的圆角卡片弹窗样式，和设置面板同一套紫色主题。
 * 替代系统默认 AlertDialog（淡粉色按钮文字看不清）。
 */
public final class DialogUi {
    public static final int ACCENT = 0xFF6C7CF0;
    public static final int ACCENT_DARK = 0xFF3949AB;
    public static final int ACCENT_BG = 0xFFEEF1FB;
    public static final int TEXT_MAIN = 0xFF263238;
    public static final int TEXT_SUB = 0xFF78909C;

    private DialogUi() {
    }

    public static int dp(Context context, int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                value, context.getResources().getDisplayMetrics());
    }

    /** 卡片容器：标题加粗 + 说明灰色小字，内容往里加。 */
    public static LinearLayout card(Activity activity, String title,
                                    String message) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(activity, 20));
        layout.setBackground(bg);
        int pad = dp(activity, 20);
        layout.setPadding(pad, dp(activity, 18), pad, dp(activity, 16));

        TextView titleView = new TextView(activity);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(TEXT_MAIN);
        layout.addView(titleView);

        if (message != null && !message.isEmpty()) {
            TextView messageView = new TextView(activity);
            messageView.setText(message);
            messageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            messageView.setTextColor(TEXT_SUB);
            messageView.setLineSpacing(dp(activity, 2), 1f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(activity, 6);
            messageView.setLayoutParams(lp);
            layout.addView(messageView);
        }
        return layout;
    }

    public static Dialog show(Activity activity, View content) {
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(content);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = (int) (activity.getResources().getDisplayMetrics()
                    .widthPixels * 0.88f);
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
        return dialog;
    }

    public static Button button(Activity activity, String label,
                                boolean primary) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setSingleLine(true);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        if (primary) button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(primary ? Color.WHITE : ACCENT_DARK);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? ACCENT : ACCENT_BG);
        bg.setCornerRadius(dp(activity, 12));
        button.setBackground(bg);
        button.setStateListAnimator(null);
        button.setMinHeight(dp(activity, 46));
        button.setPadding(dp(activity, 10), dp(activity, 8),
                dp(activity, 10), dp(activity, 8));
        return button;
    }

    /** 底部按钮行：按钮按权重平分，间距 8dp。 */
    public static LinearLayout buttonRow(Activity activity,
                                         Button... buttons) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(activity, 14);
        row.setLayoutParams(rowLp);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(activity, 8);
            buttons[i].setLayoutParams(lp);
            row.addView(buttons[i]);
        }
        return row;
    }

    /**
     * 可勾选参数行：浅色圆角底，选中时底色加深；
     * 名字左、次数/来源灰色小字、勾选框右。整行可点。
     */
    public static View checkRow(Activity activity, String name, String meta,
                                final boolean[] checked, final int index) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int padH = dp(activity, 14);
        row.setPadding(padH, dp(activity, 10), padH, dp(activity, 10));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(activity, 6);
        row.setLayoutParams(rowLp);

        TextView nameView = new TextView(activity);
        nameView.setText(name);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        nameView.setTextColor(TEXT_MAIN);
        nameView.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(nameView);

        if (meta != null && !meta.isEmpty()) {
            TextView metaView = new TextView(activity);
            metaView.setText(meta);
            metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            metaView.setTextColor(TEXT_SUB);
            row.addView(metaView);
        }

        final CheckBox box = new CheckBox(activity);
        box.setChecked(checked[index]);
        box.setClickable(false);
        if (Build.VERSION.SDK_INT >= 21) {
            box.setButtonTintList(new ColorStateList(
                    new int[][]{{android.R.attr.state_checked}, {}},
                    new int[]{ACCENT, 0xFFB0BEC5}));
        }
        row.addView(box);

        applyRowBg(activity, row, checked[index]);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                checked[index] = !checked[index];
                box.setChecked(checked[index]);
                applyRowBg(activity, row, checked[index]);
            }
        });
        return row;
    }

    private static void applyRowBg(Activity activity, View row,
                                   boolean checked) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(checked ? 0xFFE3E7FD : 0xFFF5F7FA);
        bg.setCornerRadius(dp(activity, 12));
        row.setBackground(bg);
    }

    /** 参数列表滚动区，最高约 320dp。 */
    public static ScrollView scrollList(Activity activity,
                                        LinearLayout listContent) {
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(listContent);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 8);
        scroll.setLayoutParams(lp);
        scroll.post(new Runnable() {
            @Override
            public void run() {
                int max = dp(activity, 320);
                if (scroll.getHeight() > max) {
                    ViewGroup.LayoutParams p = scroll.getLayoutParams();
                    p.height = max;
                    scroll.setLayoutParams(p);
                }
            }
        });
        return scroll;
    }
}
