package com.kzs.hagateway;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 一键切换 App。
 *
 * 设计原则(重要): 切换动作绝不触碰 WiFi —— 不调用 svc wifi disable/enable,
 * 不重启 wpa_supplicant, 不改 /data/misc/wifi/wpa_supplicant.conf。
 * 这样在"智能手机 <-> 多模网关"之间切换时, 光猫 kzs/kzs-5g 的关联保持不变,
 * 不会再次触发 RTL8192CD 驱动的关联死锁。
 */
public class MainActivity extends Activity {

    private static final int REQ_LOCATION = 1001;
    private TextView tvStatus;
    private TextView tvDetail;
    private Button btnSwitch;
    private Button btnConfig;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.app_name);

        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(pad, pad, pad, pad);

        tvStatus = new TextView(this);
        tvStatus.setTextSize(22);
        tvStatus.setGravity(Gravity.CENTER);
        tvStatus.setPadding(0, dp(16), 0, dp(8));
        root.addView(tvStatus);

        tvDetail = new TextView(this);
        tvDetail.setTextSize(14);
        tvDetail.setGravity(Gravity.CENTER);
        tvDetail.setPadding(0, 0, 0, dp(24));
        root.addView(tvDetail);

        btnSwitch = new Button(this);
        btnSwitch.setText(R.string.switch_btn);
        btnSwitch.setTextSize(20);
        btnSwitch.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(64)));
        btnSwitch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleMode();
            }
        });
        root.addView(btnSwitch);

        btnConfig = new Button(this);
        btnConfig.setText("HomeAssistant 设置");
        btnConfig.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
        btnConfig.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showConfig();
            }
        });
        root.addView(btnConfig);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);

        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean gw = Prefs.isGateway(this);
        boolean running = GatewayService.isRunning();
        if (gw) {
            tvStatus.setText(R.string.mode_gateway);
            tvDetail.setText(running
                    ? "BLE 扫描已启动 · 正向 HomeAssistant 上报\nWiFi 保持连接(未改动)"
                    : "已选择多模网关模式 · 服务未运行\n点“一键切换”启动");
            btnSwitch.setText("切回 " + getString(R.string.mode_phone));
        } else {
            tvStatus.setText(R.string.mode_phone);
            tvDetail.setText("普通智能手机模式\nBLE 扫描关闭, WiFi 保持连接(未改动)");
            btnSwitch.setText("切到 " + getString(R.string.mode_gateway));
        }
    }

    private void toggleMode() {
        boolean toGateway = !Prefs.isGateway(this);
        Prefs.setMode(this, toGateway);
        if (toGateway) {
            // 切换到网关模式: 先要定位权限(Android 6 BLE 扫描必需)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        android.Manifest.permission.ACCESS_COARSE_LOCATION,
                        android.Manifest.permission.ACCESS_FINE_LOCATION
                }, REQ_LOCATION);
                Toast.makeText(this, "请先授予定位权限(BLE 扫描需要)", Toast.LENGTH_LONG).show();
                return;
            }
            startGateway();
        } else {
            stopGateway();
        }
        refresh();
    }

    private void startGateway() {
        Intent i = new Intent(this, GatewayService.class);
        i.setAction(GatewayService.ACTION_START);
        startService(i);
        Toast.makeText(this, "多模网关模式已启动", Toast.LENGTH_SHORT).show();
    }

    private void stopGateway() {
        Intent i = new Intent(this, GatewayService.class);
        i.setAction(GatewayService.ACTION_STOP);
        startService(i);
        stopService(new Intent(this, GatewayService.class));
        Toast.makeText(this, "已切回智能手机模式", Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startGateway();
            refresh();
        }
    }

    private void showConfig() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, pad, pad, pad);

        final EditText host = new EditText(this);
        host.setHint("http://127.0.0.1:18123");
        host.setText(Prefs.haHost(this));
        box.addView(host);

        final EditText token = new EditText(this);
        token.setHint("HomeAssistant 长期访问令牌");
        token.setText(Prefs.haToken(this));
        box.addView(token);

        TextView scaleTitle = new TextView(this);
        scaleTitle.setText("AFU 体脂秤(身高/年龄/性别, 用于 BIA 估算)");
        box.addView(scaleTitle);

        final EditText height = new EditText(this);
        height.setHint("身高 cm");
        height.setText(String.valueOf(Prefs.scaleHeight(this)));
        box.addView(height);

        final EditText age = new EditText(this);
        age.setHint("年龄");
        age.setText(String.valueOf(Prefs.scaleAge(this)));
        box.addView(age);

        final EditText sex = new EditText(this);
        sex.setHint("性别: 男填 1, 女填 0");
        sex.setText(Prefs.scaleMale(this) ? "1" : "0");
        box.addView(sex);

        new AlertDialog.Builder(this)
                .setTitle("HomeAssistant 设置")
                .setView(box)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        int h = 170, a = 30;
                        try { h = Integer.parseInt(height.getText().toString().trim()); } catch (Exception ignored) {}
                        try { a = Integer.parseInt(age.getText().toString().trim()); } catch (Exception ignored) {}
                        boolean male = !"0".equals(sex.getText().toString().trim());
                        Prefs.get(MainActivity.this).edit()
                                .putString(Prefs.KEY_HA_HOST, host.getText().toString().trim())
                                .putString(Prefs.KEY_HA_TOKEN, token.getText().toString().trim())
                                .putInt(Prefs.KEY_SCALE_HEIGHT, h)
                                .putInt(Prefs.KEY_SCALE_AGE, a)
                                .putBoolean(Prefs.KEY_SCALE_MALE, male)
                                .commit();
                        Toast.makeText(MainActivity.this, "已保存", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
