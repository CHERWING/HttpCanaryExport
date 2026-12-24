package com.hcyexport.module;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** 模块说明页：告诉用户怎么启用、导出文件在哪。 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        TextView text = new TextView(this);
        text.setTextSize(16);
        text.setLineSpacing(0, 1.3f);
        text.setText(
                "HttpCanary 历史导出（LSPosed 模块）\n\n"
                + "使用方法：\n"
                + "1. 在 LSPosed 里启用本模块，作用域勾选 HttpCanary"
                + "（普通版 com.guoshi.httpcanary / 高级版 .premium）。\n"
                + "2. 强制停止 HttpCanary 后重新打开。\n"
                + "3. 在历史记录列表里左右滑动某一行，确认后即可"
                + "导出那一次抓包（长按删除、点击进入、上下滚动不受影响）。\n"
                + "4. 在收藏页左右滑动任意一条包进入多选，点选后点底部「导出」，"
                + "再按清洗开关走参数清洗流程。\n\n"
                + "导出文件：Download/HttpCanaryExport/ 下的 .har 和 .json，"
                + "HAR 可用 Chrome DevTools、Charles、mitmproxy 打开。\n\n"
                + "MCP 服务：HttpCanary 打开后自动在 127.0.0.1:8765/mcp 提供 MCP 接口，"
                + "开关/端口/Token 在 HttpCanary 设置页顶部的「历史导出 · MCP 服务」面板里。\n\n"
                + "注意：导出文件含真实 Cookie / Token，别直接分享给别人。\n\n"
                + "作者：CHERWIN");
        layout.addView(text);

        TextView github = new TextView(this);
        github.setTextSize(16);
        github.setText("GitHub：github.com/CHERWING/HttpCanaryExport");
        github.setTextColor(0xFF3949AB);
        github.setPadding(0, pad / 2, 0, 0);
        github.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/CHERWING/"
                                + "HttpCanaryExport")));
            }
        });
        layout.addView(github);

        Button open = new Button(this);
        open.setText("打开 HttpCanary");
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String[] pkgs = {"com.guoshi.httpcanary", "com.guoshi.httpcanary.premium"};
                for (String pkg : pkgs) {
                    Intent intent = getPackageManager().getLaunchIntentForPackage(pkg);
                    if (intent != null) {
                        startActivity(intent);
                        return;
                    }
                }
                Toast.makeText(MainActivity.this, "没找到 HttpCanary",
                        Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad;
        layout.addView(open, lp);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
    }
}
