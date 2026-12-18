package com.kzs.hagateway;

import android.content.Context;
import android.content.SharedPreferences;

/** 模式状态持久化。Gateway=多模网关模式, Phone=智能手机模式。 */
public final class Prefs {
    private static final String P = "hagateway";
    public static final String KEY_MODE = "mode";           // "gateway" | "phone"
    public static final String KEY_HA_HOST = "ha_host";     // HomeAssistant 地址, 如 http://10.0.0.254:8123
    public static final String KEY_HA_TOKEN = "ha_token";   // HA 长期访问令牌
    public static final String KEY_SCAN_PERIOD = "scan_ms"; // 扫描上报周期(ms)
    // AFU 体脂秤(沃莱/蚂蚁阿福 AFU-WL-TZ-A1)配置
    public static final String KEY_SCALE_MAC = "scale_mac";
    public static final String KEY_SCALE_HEIGHT = "scale_height";
    public static final String KEY_SCALE_AGE = "scale_age";
    public static final String KEY_SCALE_MALE = "scale_male";

    // 抓包确认的体脂秤地址(BLE public MAC); 若未来变化, 会由广播名称(AFU*)自动刷新
    private static final String DEFAULT_SCALE_MAC = "B0:82:AB:1B:9C:98";

    public static SharedPreferences get(Context c) {
        return c.getSharedPreferences(P, Context.MODE_PRIVATE);
    }

    public static boolean isGateway(Context c) {
        return "gateway".equals(get(c).getString(KEY_MODE, "phone"));
    }

    public static void setMode(Context c, boolean gateway) {
        get(c).edit().putString(KEY_MODE, gateway ? "gateway" : "phone").commit();
    }

    // 默认通过 USB ADB 反向隧道上报: 手机 127.0.0.1:18123 -> fnOS 中继 -> HA 10.0.0.178:8123
    // 避免在手机上启用 WiFi(光猫双频 WiFi 不稳定, 绝不能触碰)。
    private static final String DEFAULT_HA_HOST = "http://127.0.0.1:18123";
    // 安全: 令牌绝不能写入公开仓库。实际令牌在部署机本地构建时由 build.sh 生成
    // BuildConfig.HA_TOKEN(取自环境变量 HA_TOKEN, 仅存在于部署机, 不入库)。
    private static final String DEFAULT_HA_TOKEN = BuildConfig.HA_TOKEN;

    public static String haHost(Context c) {
        return get(c).getString(KEY_HA_HOST, DEFAULT_HA_HOST);
    }

    public static String haToken(Context c) {
        return get(c).getString(KEY_HA_TOKEN, DEFAULT_HA_TOKEN);
    }

    public static long scanPeriod(Context c) {
        return get(c).getLong(KEY_SCAN_PERIOD, 30000L);
    }

    public static String scaleMac(Context c) {
        return get(c).getString(KEY_SCALE_MAC, DEFAULT_SCALE_MAC);
    }

    public static int scaleHeight(Context c) {
        return get(c).getInt(KEY_SCALE_HEIGHT, 170);
    }

    public static int scaleAge(Context c) {
        return get(c).getInt(KEY_SCALE_AGE, 30);
    }

    public static boolean scaleMale(Context c) {
        return get(c).getBoolean(KEY_SCALE_MALE, true);
    }
}
