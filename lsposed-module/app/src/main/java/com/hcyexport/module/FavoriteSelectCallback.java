package com.hcyexport.module;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SearchEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.AbsListView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 收藏页多选导出：左右滑动任意一条包进入多选模式（被滑的那条默认选中），
 * 点选/取消其他条目，底部操作栏点「导出」后回调选中的行标识。
 *
 * 行标识 = 方法 + 行上显示的 URL（可能截断），导出时在 Exporter 里
 * 用方法 + URL 前缀匹配回记录。只在收藏页生效（标题/类名识别）。
 */
public final class FavoriteSelectCallback implements Window.Callback {
    private static final String TAG = "HcyExport";
    private static final String BAR_TAG = "hcy_favorite_bar";
    private static final Pattern ROW_RE = Pattern.compile(
            "(GET|POST|PUT|DELETE|HEAD|OPTIONS|PATCH)\\s+(https?://\\S+)");

    public interface Listener {
        void onExportFavorites(Activity activity, List<String> rowKeys);
    }

    private final Activity activity;
    private final Window.Callback delegate;
    private final Listener listener;
    private final float density;
    private final Set<String> selected = new LinkedHashSet<>();

    private boolean selecting;
    private float downX;
    private float downY;
    private View rowView;
    private String rowKey;
    private boolean intercepting;
    private boolean scrolling;
    private LinearLayout bar;
    private TextView countText;
    private final Runnable refreshLoop = new Runnable() {
        @Override
        public void run() {
            if (!selecting) return;
            refreshHighlights();
            if (bar != null) bar.postDelayed(this, 400);
        }
    };

    private FavoriteSelectCallback(Activity activity,
                                   Window.Callback delegate,
                                   Listener listener) {
        this.activity = activity;
        this.delegate = delegate;
        this.listener = listener;
        this.density = activity.getResources().getDisplayMetrics().density;
    }

    public static void install(Activity activity, Listener listener) {
        Window window = activity.getWindow();
        if (window == null) return;
        Window.Callback current = window.getCallback();
        if (current instanceof FavoriteSelectCallback) return;
        window.setCallback(new FavoriteSelectCallback(activity, current, listener));
        Log.i(TAG, "favorite select installed on "
                + activity.getClass().getName()
                + " title=" + activity.getTitle());
    }

    private boolean isFavoritesPage() {
        CharSequence title = activity.getTitle();
        if (title != null && title.toString().contains("收藏")) return true;
        String cls = activity.getClass().getName().toLowerCase();
        return cls.contains("favor") || cls.contains("collect")
                || cls.contains("bookmark") || cls.contains("star");
    }

    // ---------------------------------------------------------------- 手势

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        try {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    onDown(event);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (onMove(event)) return true;
                    break;
                case MotionEvent.ACTION_UP:
                    if (intercepting) {
                        float dx = event.getRawX() - downX;
                        resetRow(true);
                        intercepting = false;
                        if (Math.abs(dx) >= 60 * density && rowKey != null) {
                            if (!selecting) enterSelection(rowKey);
                            else toggle(rowKey);
                        }
                        clearRow();
                        return true;
                    }
                    if (selecting && rowKey != null
                            && Math.abs(event.getRawX() - downX) < 12 * density
                            && Math.abs(event.getRawY() - downY) < 12 * density
                            && !isOnBar(event)) {
                        // 多选模式下点行切换选中，吞掉这次抬起避免打开详情
                        toggle(rowKey);
                        clearRow();
                        return true;
                    }
                    clearRow();
                    break;
                case MotionEvent.ACTION_CANCEL:
                    resetRow(false);
                    intercepting = false;
                    clearRow();
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "favorite select handling failed", t);
            resetRow(false);
            intercepting = false;
            clearRow();
        }
        return delegate != null && delegate.dispatchTouchEvent(event);
    }

    private void onDown(MotionEvent event) {
        downX = event.getRawX();
        downY = event.getRawY();
        intercepting = false;
        scrolling = false;
        clearRow();
        if (event.getPointerCount() > 1) return;
        if (!selecting && !isFavoritesPage()) return;
        findPacketRow(activity.getWindow().getDecorView(), downX, downY);
    }

    private boolean onMove(MotionEvent event) {
        if (rowView == null || scrolling) return false;
        float dx = event.getRawX() - downX;
        float dy = event.getRawY() - downY;
        if (!intercepting) {
            if (Math.abs(dy) > 20 * density
                    && Math.abs(dy) > Math.abs(dx)) {
                scrolling = true;
                return false;
            }
            if (Math.abs(dx) > 20 * density
                    && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                intercepting = true;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                if (delegate != null) delegate.dispatchTouchEvent(cancel);
                cancel.recycle();
            } else {
                return false;
            }
        }
        float shift = dx * 0.55f;
        float max = 120 * density;
        if (shift > max) shift = max;
        if (shift < -max) shift = -max;
        rowView.setTranslationX(shift);
        return true;
    }

    private void resetRow(boolean animate) {
        if (rowView == null) return;
        if (animate) {
            rowView.animate().translationX(0).setDuration(180).start();
        } else {
            rowView.setTranslationX(0);
        }
    }

    private void clearRow() {
        rowView = null;
        rowKey = null;
    }

    private boolean isOnBar(MotionEvent event) {
        return bar != null && containsRaw(bar, event.getRawX(), event.getRawY());
    }

    // ---------------------------------------------------------------- 多选模式

    private void enterSelection(String firstKey) {
        selecting = true;
        selected.clear();
        selected.add(firstKey);
        showBar();
        refreshHighlights();
        Toast.makeText(activity, "已进入多选，点选要导出的包",
                Toast.LENGTH_SHORT).show();
        Log.i(TAG, "favorite selection entered: " + firstKey);
    }

    private void exitSelection() {
        selecting = false;
        selected.clear();
        if (bar != null) {
            ViewGroup parent = (ViewGroup) bar.getParent();
            if (parent != null) parent.removeView(bar);
            bar = null;
        }
        refreshHighlights();
    }

    private void toggle(String key) {
        if (selected.contains(key)) selected.remove(key);
        else selected.add(key);
        refreshHighlights();
        updateCount();
    }

    private void updateCount() {
        if (countText != null) {
            countText.setText("已选 " + selected.size() + " 条");
        }
    }

    private void showBar() {
        if (bar != null) return;
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof FrameLayout)) return;
        bar = new LinearLayout(activity);
        bar.setTag(BAR_TAG);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), 0xFFE0E0E0);
        bar.setBackground(bg);
        bar.setElevation(dp(8));
        int pad = dp(10);
        bar.setPadding(pad, pad, pad, pad);

        countText = new TextView(activity);
        countText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        countText.setTextColor(0xFF263238);
        countText.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(countText);

        bar.addView(barButton("全选", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectAll();
            }
        }));
        bar.addView(barButton("取消", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exitSelection();
            }
        }));
        bar.addView(barButton("导出", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (selected.isEmpty()) {
                    Toast.makeText(activity, "先点选要导出的包",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                List<String> keys = new ArrayList<>(selected);
                exitSelection();
                listener.onExportFavorites(activity, keys);
            }
        }));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        lp.leftMargin = dp(12);
        lp.rightMargin = dp(12);
        lp.bottomMargin = dp(18);
        ((FrameLayout) decor).addView(bar, lp);
        updateCount();
        bar.postDelayed(refreshLoop, 400);
    }

    private Button barButton(String label, boolean primary,
                             View.OnClickListener onClick) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        button.setTextColor(primary ? 0xFFFFFFFF : 0xFF3949AB);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? 0xFF6C7CF0 : 0xFFEEF1FB);
        bg.setCornerRadius(dp(10));
        button.setBackground(bg);
        button.setStateListAnimator(null);
        button.setMinHeight(dp(42));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        button.setLayoutParams(lp);
        button.setOnClickListener(onClick);
        return button;
    }

    private void selectAll() {
        Toast.makeText(activity, "正在读取全部收藏…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<String> keys = Exporter.favoriteRowKeys(
                        activity.getApplicationContext());
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (keys.isEmpty()) {
                            // 收藏标记没发现时，至少选中当前可见行
                            for (View row : visibleRows()) {
                                String key = rowKeyOf(row);
                                if (key != null) selected.add(key);
                            }
                            Toast.makeText(activity,
                                    "没发现收藏标记，已选中当前可见的 "
                                            + selected.size() + " 条",
                                    Toast.LENGTH_LONG).show();
                        } else {
                            selected.addAll(keys);
                        }
                        refreshHighlights();
                        updateCount();
                    }
                });
            }
        }, "hcy-favorite-all").start();
    }

    /** 给可见行按选中状态上色；列表回收/滚动后靠定时刷新跟上。 */
    private void refreshHighlights() {
        for (View row : visibleRows()) {
            String key = rowKeyOf(row);
            if (key == null) continue;
            row.setBackgroundColor(selecting && selected.contains(key)
                    ? 0xFFE3E7FD : 0x00000000);
        }
    }

    private List<View> visibleRows() {
        List<View> rows = new ArrayList<>();
        List<ViewGroup> lists = new ArrayList<>();
        collectLists(activity.getWindow().getDecorView(), lists);
        for (ViewGroup list : lists) {
            for (int i = 0; i < list.getChildCount(); i++) {
                rows.add(list.getChildAt(i));
            }
        }
        return rows;
    }

    // ---------------------------------------------------------------- 找行

    private void findPacketRow(View decor, float rawX, float rawY) {
        List<ViewGroup> lists = new ArrayList<>();
        collectLists(decor, lists);
        for (ViewGroup list : lists) {
            if (!containsRaw(list, rawX, rawY)) continue;
            for (int i = 0; i < list.getChildCount(); i++) {
                View child = list.getChildAt(i);
                if (!containsRaw(child, rawX, rawY)) continue;
                String key = rowKeyOf(child);
                if (key != null) {
                    rowView = child;
                    rowKey = key;
                    return;
                }
            }
        }
    }

    private String rowKeyOf(View row) {
        Matcher m = ROW_RE.matcher(collectText(row));
        return m.find() ? m.group(1) + " " + m.group(2) : null;
    }

    private void collectLists(View view, List<ViewGroup> out) {
        if (view instanceof AbsListView
                || view.getClass().getName().contains("RecyclerView")) {
            out.add((ViewGroup) view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectLists(group.getChildAt(i), out);
            }
        }
    }

    private String collectText(View view) {
        StringBuilder sb = new StringBuilder();
        collectText(view, sb);
        return sb.toString();
    }

    private void collectText(View view, StringBuilder sb) {
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null) sb.append(text).append('\n');
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectText(group.getChildAt(i), sb);
            }
        }
    }

    private boolean containsRaw(View view, float rawX, float rawY) {
        if (view.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX < loc[0] + view.getWidth()
                && rawY >= loc[1] && rawY < loc[1] + view.getHeight();
    }

    private int dp(int value) {
        return (int) (value * density + 0.5f);
    }

    // ---------------------------------------------------------------- 透传

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        return delegate != null && delegate.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchKeyShortcutEvent(KeyEvent event) {
        return delegate != null && delegate.dispatchKeyShortcutEvent(event);
    }

    @Override
    public boolean dispatchTrackballEvent(MotionEvent event) {
        return delegate != null && delegate.dispatchTrackballEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        return delegate != null && delegate.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent event) {
        return delegate != null && delegate.dispatchPopulateAccessibilityEvent(event);
    }

    @Override
    public View onCreatePanelView(int featureId) {
        return delegate == null ? null : delegate.onCreatePanelView(featureId);
    }

    @Override
    public boolean onCreatePanelMenu(int featureId, Menu menu) {
        return delegate != null && delegate.onCreatePanelMenu(featureId, menu);
    }

    @Override
    public boolean onPreparePanel(int featureId, View view, Menu menu) {
        return delegate != null && delegate.onPreparePanel(featureId, view, menu);
    }

    @Override
    public boolean onMenuOpened(int featureId, Menu menu) {
        return delegate != null && delegate.onMenuOpened(featureId, menu);
    }

    @Override
    public boolean onMenuItemSelected(int featureId, MenuItem item) {
        return delegate != null && delegate.onMenuItemSelected(featureId, item);
    }

    @Override
    public void onWindowAttributesChanged(WindowManager.LayoutParams attrs) {
        if (delegate != null) delegate.onWindowAttributesChanged(attrs);
    }

    @Override
    public void onContentChanged() {
        if (delegate != null) delegate.onContentChanged();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        if (delegate != null) delegate.onWindowFocusChanged(hasFocus);
    }

    @Override
    public void onAttachedToWindow() {
        if (delegate != null) delegate.onAttachedToWindow();
    }

    @Override
    public void onDetachedFromWindow() {
        if (delegate != null) delegate.onDetachedFromWindow();
    }

    @Override
    public void onPanelClosed(int featureId, Menu menu) {
        if (delegate != null) delegate.onPanelClosed(featureId, menu);
    }

    @Override
    public boolean onSearchRequested() {
        return delegate != null && delegate.onSearchRequested();
    }

    @Override
    public boolean onSearchRequested(SearchEvent searchEvent) {
        return delegate != null && delegate.onSearchRequested(searchEvent);
    }

    @Override
    public ActionMode onWindowStartingActionMode(ActionMode.Callback callback) {
        return delegate == null ? null : delegate.onWindowStartingActionMode(callback);
    }

    @Override
    public void onActionModeStarted(ActionMode mode) {
        if (delegate != null) delegate.onActionModeStarted(mode);
    }

    @Override
    public ActionMode onWindowStartingActionMode(ActionMode.Callback callback,
                                                  int type) {
        return delegate == null ? null
                : delegate.onWindowStartingActionMode(callback, type);
    }

    @Override
    public void onActionModeFinished(ActionMode mode) {
        if (delegate != null) delegate.onActionModeFinished(mode);
    }
}
