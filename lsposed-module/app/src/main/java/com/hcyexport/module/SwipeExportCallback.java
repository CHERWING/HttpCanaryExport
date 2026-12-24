package com.hcyexport.module;

import android.app.Activity;
import android.util.Log;
import android.view.ActionMode;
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
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 给历史记录列表加「左右滑动导出该次抓包」。
 *
 * 不依赖 HttpCanary 的列表类名：包装 Activity 的 Window.Callback，
 * 在触摸事件分发前观察手势。按下时定位手指下的列表行，读行内文本，
 * 若是历史会话行（形如 "12-18 11:33:05 / 记录数: 162 持续时间: 13s 887ms"），
 * 横向滑动超过阈值就拦截手势（给原页面发 ACTION_CANCEL，避免触发点击/长按删除），
 * 行跟随手指平移，松手后回调导出。竖向滑动、长按、点击全部原样放行。
 */
public final class SwipeExportCallback implements Window.Callback {
    private static final String TAG = "HcyExport";
    private static final Pattern DATE_RE = Pattern.compile(
            "\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}:\\d{2}");
    private static final Pattern COUNT_RE = Pattern.compile("记录数\\s*[:：]\\s*(\\d+)");
    private static final Pattern DURATION_RE = Pattern.compile("持续时间\\s*[:：]\\s*(.+)");

    public interface Listener {
        void onSwipeExport(Activity activity, String dateText,
                           int count, String durationText);
    }

    private final Activity activity;
    private final Window.Callback delegate;
    private final Listener listener;
    private final float density;

    private float downX;
    private float downY;
    private View rowView;
    private String rowDate;
    private int rowCount;
    private String rowDuration;
    private boolean intercepting;
    private boolean scrolling;

    private SwipeExportCallback(Activity activity, Window.Callback delegate,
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
        if (current instanceof SwipeExportCallback) return;
        window.setCallback(new SwipeExportCallback(activity, current, listener));
        Log.i(TAG, "swipe export installed on " + activity.getClass().getName());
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
                    if (onMove(event)) return true; // 已拦截，不再往下分发
                    break;
                case MotionEvent.ACTION_UP:
                    if (intercepting) {
                        float dx = event.getRawX() - downX;
                        resetRow(true);
                        intercepting = false;
                        if (Math.abs(dx) >= 80 * density && rowDate != null) {
                            Log.i(TAG, "swipe export: " + rowDate
                                    + " count=" + rowCount);
                            listener.onSwipeExport(activity, rowDate,
                                    rowCount, rowDuration);
                        }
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
            Log.w(TAG, "swipe handling failed", t);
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
        findHistoryRow(activity.getWindow().getDecorView(), downX, downY);
    }

    /** 返回 true 表示手势已被拦截消费。 */
    private boolean onMove(MotionEvent event) {
        if (rowView == null || scrolling) return false;
        float dx = event.getRawX() - downX;
        float dy = event.getRawY() - downY;
        if (!intercepting) {
            if (Math.abs(dy) > 20 * density
                    && Math.abs(dy) > Math.abs(dx)) {
                scrolling = true; // 竖向滚动，放行
                return false;
            }
            if (Math.abs(dx) > 20 * density
                    && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                intercepting = true;
                // 取消原页面的按下状态，避免松手时触发点击/长按
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                if (delegate != null) delegate.dispatchTouchEvent(cancel);
                cancel.recycle();
            } else {
                return false;
            }
        }
        float shift = dx * 0.55f;
        float max = 140 * density;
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
        rowDate = null;
        rowCount = 0;
        rowDuration = null;
    }

    // ---------------------------------------------------------------- 找行

    private void findHistoryRow(View decor, float rawX, float rawY) {
        List<ViewGroup> lists = new ArrayList<>();
        collectLists(decor, lists);
        for (ViewGroup list : lists) {
            if (!containsRaw(list, rawX, rawY)) continue;
            for (int i = 0; i < list.getChildCount(); i++) {
                View child = list.getChildAt(i);
                if (!containsRaw(child, rawX, rawY)) continue;
                String text = collectText(child);
                Matcher date = DATE_RE.matcher(text);
                Matcher count = COUNT_RE.matcher(text);
                if (date.find() && count.find()) {
                    rowView = child;
                    rowDate = date.group();
                    rowCount = Integer.parseInt(count.group(1));
                    Matcher duration = DURATION_RE.matcher(text);
                    rowDuration = duration.find() ? duration.group(1).trim() : null;
                    return;
                }
            }
        }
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
    public ActionMode onWindowStartingActionMode(ActionMode.Callback callback, int type) {
        return delegate == null ? null
                : delegate.onWindowStartingActionMode(callback, type);
    }

    @Override
    public void onActionModeStarted(ActionMode mode) {
        if (delegate != null) delegate.onActionModeStarted(mode);
    }

    @Override
    public void onActionModeFinished(ActionMode mode) {
        if (delegate != null) delegate.onActionModeFinished(mode);
    }
}
