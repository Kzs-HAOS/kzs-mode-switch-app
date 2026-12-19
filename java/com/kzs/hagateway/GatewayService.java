package com.kzs.hagateway;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.os.ParcelUuid;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

/**
 * 多模网关后台服务:
 *  - 用 BLE 扫描收集周边蓝牙广播(智能家居 Beacon / 传感器)
 *  - 主动 GATT 连接 AFU 体脂秤(沃莱 / 蚂蚁阿福 AFU-WL-TZ-A1), 解析 0xAC 报文,
 *    读取体重/阻抗/稳定标志/电量, 计算 BIA 指标
 *  - 通过 HomeAssistant REST API 上报 sensor / binary_sensor 实体
 *  - 前台服务保活
 *
 * 关键: 本服务不触碰 WiFi —— 不 enable/disable、不改 supplicant、不切频段。
 * 因此从"智能手机模式"切到"多模网关模式"不会影响 kzs/kzs-5g 的 WiFi 关联。
 */
public class GatewayService extends Service {
    public static final String ACTION_START = "com.kzs.hagateway.START";
    public static final String ACTION_STOP = "com.kzs.hagateway.STOP";
    private static final String TAG = "HAGateway";
    private static final int NOTIF_ID = 1001;
    private static volatile boolean running = false;

    // AFU 体脂秤 GATT UUID (来自抓包与开源实现 afu_scale / ant-afu-welland-scale-android)
    private static final UUID AFU_SERVICE = UUID.fromString("0000ffb0-0000-1000-8000-00805f9b34fb");
    private static final UUID AFU_WRITE = UUID.fromString("0000ffb1-0000-1000-8000-00805f9b34fb");
    private static final UUID AFU_NOTIFY = UUID.fromString("0000ffb2-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final long SCALE_IDLE_MS = 15000L;   // 称重变化后 15s 内视为"测量中"
    private static final long SCALE_RETRY_MS = 10000L;  // 断开后重连间隔
    private static final long SCALE_REPORT_DEBOUNCE_MS = 1500L;

    private BluetoothAdapter btAdapter;
    private BluetoothLeScanner bleScanner;
    private Handler handler;
    private PowerManager.WakeLock wakeLock;
    private final Map<String, Long> seen = new LinkedHashMap<String, Long>();
    private long lastReport = 0L;

    // ---- AFU 体脂秤状态 ----
    private BluetoothGatt scaleGatt;
    private volatile boolean scaleConnected = false;
    private volatile String scaleAddr = null;
    private volatile boolean scaleHasData = false;
    private volatile double scaleWeightKg = -1.0;
    private volatile int scaleImpedance = -1;
    private volatile boolean scaleStable = false;
    private volatile int scaleBattery = -1;
    private volatile boolean scaleCharging = false;
    private volatile long scaleLastData = 0L;
    private volatile long scaleLastChange = 0L;
    private volatile String scaleLastRaw = "";
    private final Object scaleLock = new Object();

    // ===== LinpTech 人体传感器3 (linp.motion.hs1bb2) 被动 MiBeacon 上报 =====
    // 广播由 relay.py 用 bindkey 解密; App 只负责把原始 0xFE95 Service Data 透传。
    private static final String LINPTECH_MAC = "A4:C1:38:0A:3F:B8";  // 仅作参考, 过滤交给 relay
    private static final UUID MI_SERVICE_UUID =
            UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb");
    private volatile int lastLinpCounter = -1;
    private volatile long lastLinpReportMs = 0L;
    private volatile long lastLinpLogMs = 0L;
    private volatile String lastLinpAdvHex = "";
    private static final long LINP_REPORT_MIN_MS = 800L;  // 同一 counter 最小上报间隔

    public static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hagateway:scan");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopScan();
            stopSelf();
            return START_NOT_STICKY;
        }
        startScan();
        return START_STICKY;
    }

    private void startScan() {
        if (running) return;
        running = true;
        try {
            btAdapter = BluetoothAdapter.getDefaultAdapter();
            if (btAdapter != null && !btAdapter.isEnabled()) {
                // 只开蓝牙, 不动 WiFi
                btAdapter.enable();
            }
            if (btAdapter != null) {
                bleScanner = btAdapter.getBluetoothLeScanner();
            }
        } catch (Throwable t) {
            Log.e(TAG, "bt init: " + t.getMessage());
        }
        scaleAddr = Prefs.scaleMac(this);
        if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(10 * 60 * 1000L);
        startForeground(NOTIF_ID, buildNotification("多模网关运行中 · 扫描 BLE…"));
        if (bleScanner != null) {
            try {
                ScanSettings settings = new ScanSettings.Builder()
                        .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                        .build();
                bleScanner.startScan(null, settings, scanCb);
                Log.i(TAG, "BLE scan started");
            } catch (Throwable t) {
                Log.e(TAG, "startScan: " + t.getMessage());
            }
        } else {
            Log.w(TAG, "BLE scanner unavailable (设备无 BLE 或未开启)");
        }
        // 周期汇总上报
        handler.postDelayed(reportRunnable, Prefs.scanPeriod(this));
        // 体脂秤主动连接(3 秒后开始, 每 10 秒重试)
        handler.postDelayed(scaleConnectRunnable, 3000L);
    }

    private void stopScan() {
        running = false;
        handler.removeCallbacks(reportRunnable);
        handler.removeCallbacks(scaleConnectRunnable);
        handler.removeCallbacks(scaleConnectTimeout);
        handler.removeCallbacks(scaleImmediateReport);
        if (bleScanner != null) {
            try { bleScanner.stopScan(scanCb); } catch (Throwable ignored) {}
        }
        disconnectScale();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        Log.i(TAG, "gateway stopped (WiFi untouched)");
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            try {
                BluetoothDevice dev = result.getDevice();
                if (dev == null || dev.getAddress() == null) return;
                String mac = dev.getAddress();
                String name = dev.getName() == null ? "" : dev.getName();
                final int rssi = result.getRssi();
                String rec = String.format(Locale.US, "%s|%s|%d", mac, name, rssi);
                seen.put(rec, System.currentTimeMillis());
                // 只保留最近 10 分钟的观察
                long cutoff = System.currentTimeMillis() - 10 * 60 * 1000L;
                List<String> dead = new ArrayList<String>();
                for (Map.Entry<String, Long> e : seen.entrySet()) {
                    if (e.getValue() < cutoff) dead.add(e.getKey());
                }
                for (String k : dead) seen.remove(k);

                // 识别 AFU 体脂秤广播: 名称以 AFU 开头 (如 AFU-WL-TZ-A1 / AFUR-WL-TZ-A1)
                ScanRecord sr = result.getScanRecord();
                String localName = sr == null ? null : sr.getDeviceName();
                if (name.length() == 0 && localName != null) name = localName;
                String upper = name == null ? "" : name.toUpperCase(Locale.US);
                if (upper.startsWith("AFU")) {
                    if (scaleAddr == null || !scaleAddr.equalsIgnoreCase(mac)) {
                        Log.i(TAG, "AFU scale adv mac=" + mac + " name=" + name + " rssi=" + rssi);
                        scaleAddr = mac;
                    }
                    if (scaleGatt == null) {
                        handler.removeCallbacks(scaleConnectRunnable);
                        handler.post(scaleConnectRunnable);
                    }
                }

                // 领普人体传感器3: 被动捕获 MiBeacon (0xFE95) 广播并透传给 relay 解密。
                // 关键: 小米传感器常用随机/厂商自定义广播地址, 真实 MAC 内嵌在
                // MiBeacon service data (Frame Control bit4=1) 中。因此不能按广播
                // 地址 mac 过滤 —— 对所有 FE95 广播透传, 由 relay 用 bindkey MIC
                // 解密 + 内嵌 MAC 双重校验, 只有目标设备才会被上报, 不会误报。
                if (sr != null) {
                    Map<ParcelUuid, byte[]> svcData = sr.getServiceData();
                    if (svcData != null) {
                        byte[] adv = svcData.get(ParcelUuid.fromString(MI_SERVICE_UUID.toString()));
                        // Android 可能返回小端 UUID 键, 做一次兜底匹配
                        if (adv == null) {
                            for (Map.Entry<ParcelUuid, byte[]> e : svcData.entrySet()) {
                                String u = e.getKey().getUuid().toString();
                                if (u.startsWith("0000fe95")) { adv = e.getValue(); break; }
                            }
                        }
                        if (adv != null && adv.length >= 5) {
                            // Frame Control 小端: bit3=加密, bit4=含MAC, bit7=mesh
                            int fc = (adv[0] & 0xFF) | ((adv[1] & 0xFF) << 8);
                            boolean encrypted = ((fc >> 3) & 1) != 0;
                            boolean hasMac = ((fc >> 4) & 1) != 0;
                            boolean mesh = ((fc >> 7) & 1) != 0;
                            int counter = adv[4] & 0xFF;
                            long now = System.currentTimeMillis();
                            final String advHex = hex(adv);
                            final String advMac = mac;
                            // 记录每个 FE95 广播(限频), 便于现场诊断; relay 负责最终过滤
                            if (now - lastLinpLogMs >= 3000L) {
                                lastLinpLogMs = now;
                                Log.i(TAG, "MiBeacon adv mac=" + mac + " fc=" + fc
                                        + " enc=" + encrypted + " hasMac=" + hasMac
                                        + " mesh=" + mesh + " len=" + adv.length
                                        + " hex=" + advHex);
                            }
                            // 加密帧才透传。注意: 领普 HS1BB2 实测帧 hasMac=false(真实 MAC
                            // 就是广播地址), 不能只收 hasMac=true, 否则漏抓真实广播。
                            // relay 对 hasMac=false 帧用广播 MAC 构造 nonce 校验 MIC。
                            // 按 advHex 去重避免刷屏, 但 counter 变化时必报。
                            if (encrypted && !mesh
                                    && (!advHex.equals(lastLinpAdvHex)
                                        || now - lastLinpReportMs >= LINP_REPORT_MIN_MS)) {
                                lastLinpAdvHex = advHex;
                                lastLinpReportMs = now;
                                lastLinpCounter = counter;
                                // 后台线程上报, 不阻塞 BLE 扫描回调(主线程)
                                new Thread(new Runnable() {
                                    @Override public void run() { postAdv(advMac, advHex, rssi); }
                                }).start();
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "onScanResult: " + t.getMessage());
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            Log.e(TAG, "scan failed code=" + errorCode);
        }
    };

    // ==================== AFU 体脂秤 GATT ====================

    private final Runnable scaleConnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (scaleGatt == null) connectScale();
            handler.postDelayed(this, SCALE_RETRY_MS);
        }
    };

    private final Runnable scaleConnectTimeout = new Runnable() {
        @Override
        public void run() {
            if (scaleGatt != null && !scaleConnected) {
                Log.w(TAG, "scale connect timeout, reset gatt");
                resetScaleGatt();
            }
        }
    };

    private final Runnable scaleImmediateReport = new Runnable() {
        @Override
        public void run() {
            if (!running || !scaleHasData) return;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    reportScaleToHA();
                }
            }, "hagateway-scale-report").start();
        }
    };

    private void connectScale() {
        if (btAdapter == null) btAdapter = BluetoothAdapter.getDefaultAdapter();
        if (btAdapter == null || !btAdapter.isEnabled()) return;
        String addr = scaleAddr;
        if (addr == null || addr.length() == 0) addr = Prefs.scaleMac(this);
        try {
            BluetoothDevice dev = btAdapter.getRemoteDevice(addr);
            Log.i(TAG, "scale connecting " + addr);
            scaleGatt = dev.connectGatt(this, false, scaleGattCb, BluetoothDevice.TRANSPORT_LE);
            handler.removeCallbacks(scaleConnectTimeout);
            handler.postDelayed(scaleConnectTimeout, 15000L);
        } catch (Throwable t) {
            Log.e(TAG, "scale connect: " + t);
            resetScaleGatt();
        }
    }

    private void resetScaleGatt() {
        BluetoothGatt g = scaleGatt;
        scaleGatt = null;
        scaleConnected = false;
        handler.removeCallbacks(scaleConnectTimeout);
        if (g != null) {
            try { g.disconnect(); } catch (Throwable ignored) {}
            try { g.close(); } catch (Throwable ignored) {}
        }
    }

    private void disconnectScale() {
        handler.removeCallbacks(scaleConnectTimeout);
        resetScaleGatt();
    }

    private final BluetoothGattCallback scaleGattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            Log.i(TAG, "scale conn state=" + newState + " status=" + status);
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                scaleConnected = true;
                handler.removeCallbacks(scaleConnectTimeout);
                try { gatt.discoverServices(); } catch (Throwable t) { Log.e(TAG, "discover: " + t); }
            } else {
                scaleConnected = false;
                if (gatt == scaleGatt) {
                    scaleGatt = null;
                    handler.removeCallbacks(scaleConnectTimeout);
                    try { gatt.close(); } catch (Throwable ignored) {}
                }
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            Log.i(TAG, "scale services status=" + status);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                resetScaleGatt();
                return;
            }
            BluetoothGattService svc = gatt.getService(AFU_SERVICE);
            if (svc == null) {
                Log.w(TAG, "AFU service FFB0 not found");
                resetScaleGatt();
                return;
            }
            BluetoothGattCharacteristic notify = svc.getCharacteristic(AFU_NOTIFY);
            if (notify == null) {
                Log.w(TAG, "AFU notify char FFB2 not found");
                resetScaleGatt();
                return;
            }
            boolean ok = gatt.setCharacteristicNotification(notify, true);
            BluetoothGattDescriptor cccd = notify.getDescriptor(CCCD);
            Log.i(TAG, "scale notify enable=" + ok + " cccd=" + (cccd != null));
            if (cccd != null) {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                boolean w = gatt.writeDescriptor(cccd);
                Log.i(TAG, "scale write cccd=" + w);
            } else {
                writeScaleUserInfo(gatt, svc);
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            if (descriptor != null && CCCD.equals(descriptor.getUuid())) {
                Log.i(TAG, "scale cccd write status=" + status);
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    BluetoothGattService svc = gatt.getService(AFU_SERVICE);
                    if (svc != null) writeScaleUserInfo(gatt, svc);
                }
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            Log.i(TAG, "scale write char status=" + status);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            if (characteristic == null) return;
            byte[] v = characteristic.getValue();
            handleScalePacket(v);
        }
    };

    /** 发送 AFU 体脂秤用户资料帧(协议 IC V27, 20 字节), 触发秤推送测量数据。 */
    private void writeScaleUserInfo(BluetoothGatt gatt, BluetoothGattService svc) {
        try {
            BluetoothGattCharacteristic w = svc.getCharacteristic(AFU_WRITE);
            if (w == null) {
                Log.w(TAG, "AFU write char FFB1 not found");
                return;
            }
            byte[] payload = buildAfuUserInfo();
            int props = w.getProperties();
            if ((props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                w.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            } else {
                w.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            }
            w.setValue(payload);
            boolean ok = gatt.writeCharacteristic(w);
            Log.i(TAG, "scale user info write=" + ok + " " + hex(payload));
        } catch (Throwable t) {
            Log.e(TAG, "writeScaleUserInfo: " + t);
        }
    }

    /**
     * 构造 20 字节用户资料帧(与官方 App / ant-afu-welland-scale-android 一致):
     *  AC 27 | 时间戳(4, 秒) | UTC 15min 块 | 单位 | 用户序号 | 身高 | 体重(2) |
     *  年龄 | 性别(1男2女) | 0(2) | 功能位 0x03 | 0 | 0xD0 | 校验(2..18 求和 & 0xFF)
     */
    private byte[] buildAfuUserInfo() {
        long now = System.currentTimeMillis();
        long epoch = now / 1000L;
        int quarters = (int) ((TimeZone.getDefault().getOffset(now) / 1000L / 900L) & 0xFF);
        int height = Prefs.scaleHeight(this);
        int age = Prefs.scaleAge(this);
        boolean male = Prefs.scaleMale(this);
        byte[] p = new byte[20];
        p[0] = (byte) 0xAC;
        p[1] = (byte) 0x27; // 设备类型: 广播 manufacturer flags (category=2, subtype=7 -> 0x27)
        p[2] = (byte) (epoch >> 24);
        p[3] = (byte) (epoch >> 16);
        p[4] = (byte) (epoch >> 8);
        p[5] = (byte) epoch;
        p[6] = (byte) quarters;
        p[7] = 0; // 单位 kg
        p[8] = 1; // 用户序号
        p[9] = (byte) height;
        p[10] = 0;
        p[11] = 0;
        p[12] = (byte) age;
        p[13] = (byte) (male ? 1 : 2);
        p[14] = 0;
        p[15] = 0;
        p[16] = 3; // 默认功能位
        p[17] = 0;
        p[18] = (byte) 0xD0;
        int sum = 0;
        for (int i = 2; i < 19; i++) sum += p[i] & 0xFF;
        p[19] = (byte) (sum & 0xFF);
        return p;
    }

    /**
     * 解析 0xAC 测量报文(抓包实测 20 字节):
     *   ac 29 80 68 bd 74 02 00 05 40 00 64 00 00 00 00 00 29 d5 02
     *   [0]=0xAC [1]=设备类型 [3..5]=体重(克, 高字节以 0x68 为偏移)
     *   [6]=稳定标志(0x02) [7]=mode1电量 [8:10]=阻抗(BE) [11]=mode2电量
     */
    private void handleScalePacket(byte[] data) {
        try {
            if (data == null || data.length < 10) return;
            if ((data[0] & 0xFF) != 0xAC) return;
            int hi = (data[3] & 0xFF) - 0x68;
            if (hi < 0) return;
            double kg = (hi * 65536 + (data[4] & 0xFF) * 256 + (data[5] & 0xFF)) / 1000.0;
            boolean stable = (data[6] & 0xFF) == 0x02;
            int imp = ((data[8] & 0xFF) << 8) | (data[9] & 0xFF);
            if (kg <= 0.0 || imp < 500) return; // 过滤无效读数
            int battery = -1;
            boolean charging = false;
            int idx = ((data[6] & 0xFF) == 0x02) ? 11 : 7;
            if (data.length > idx) {
                int raw = data[idx] & 0xFF;
                int lvl = raw & 0x7F;
                if (lvl > 0 && lvl <= 100) {
                    battery = lvl;
                    charging = (raw & 0x80) != 0;
                }
            }
            long now = System.currentTimeMillis();
            boolean changed;
            synchronized (scaleLock) {
                changed = !scaleHasData
                        || Math.abs(kg - scaleWeightKg) >= 0.05
                        || imp != scaleImpedance
                        || stable != scaleStable;
                scaleHasData = true;
                scaleWeightKg = kg;
                scaleImpedance = imp;
                scaleStable = stable;
                scaleLastData = now;
                scaleLastRaw = hex(data);
                if (battery >= 0) {
                    scaleBattery = battery;
                    scaleCharging = charging;
                }
                if (changed) scaleLastChange = now;
            }
            if (changed) {
                Log.i(TAG, String.format(Locale.US,
                        "scale data weight=%.2f stable=%s impedance=%d battery=%d charging=%s raw=%s",
                        kg, stable, imp, battery, charging, hex(data)));
                // 稳定后 1.5s 才上报, 避免连续变化时刷屏
                handler.removeCallbacks(scaleImmediateReport);
                handler.postDelayed(scaleImmediateReport, SCALE_REPORT_DEBOUNCE_MS);
            }
        } catch (Throwable t) {
            Log.e(TAG, "handleScalePacket: " + t);
        }
    }

    // ==================== 上报 HomeAssistant ====================

    private final Runnable reportRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            // Android 禁止在主线程做网络请求(NetworkOnMainThreadException),放到后台线程
            final long period = Prefs.scanPeriod(GatewayService.this);
            new Thread(new Runnable() {
                @Override
                public void run() {
                    reportToHA();
                    reportScaleToHA();
                }
            }, "hagateway-report").start();
            lastReport = System.currentTimeMillis();
            handler.postDelayed(this, period);
        }
    };

    private void reportToHA() {
        String host = Prefs.haHost(this);
        String token = Prefs.haToken(this);
        if (host == null || host.length() == 0 || token == null || token.length() == 0) {
            updateNotification("多模网关 · 扫描中 · 未配置 HA(设置里填地址/令牌)");
            return;
        }
        StringBuilder devices = new StringBuilder();
        synchronized (seen) {
            for (String k : seen.keySet()) devices.append(k).append(";");
        }
        String state = String.valueOf(seen.size());
        String body = String.format(Locale.US,
                "{\"state\":\"%s\",\"attributes\":{\"friendly_name\":\"lephone 多模网关\",\"device_class\":\"\",\"observed\":%d,\"devices\":\"%s\"}}",
                state, seen.size(), esc(devices.toString()));

        int code = postState(host, token, "sensor.lephone_bt_gateway", body, 8000);
        if (code > 0) {
            Log.i(TAG, "HA report code=" + code + " devices=" + seen.size() + " host=" + host);
            updateNotification("多模网关 · " + seen.size() + " 个 BLE 设备 · HA " + code);
        } else {
            Log.e(TAG, "HA report failed host=" + host);
            updateNotification("多模网关 · " + seen.size() + " 设备 · HA 上报失败(检查地址/令牌)");
        }
    }

    private void reportScaleToHA() {
        double w;
        int imp;
        boolean stable;
        int battery;
        boolean charging;
        long changedAt;
        long lastDataAt;
        String raw;
        synchronized (scaleLock) {
            if (!scaleHasData) return;
            w = scaleWeightKg;
            imp = scaleImpedance;
            stable = scaleStable;
            battery = scaleBattery;
            charging = scaleCharging;
            changedAt = scaleLastChange;
            lastDataAt = scaleLastData;
            raw = scaleLastRaw;
        }
        String host = Prefs.haHost(this);
        String token = Prefs.haToken(this);
        if (host == null || host.length() == 0 || token == null || token.length() == 0) return;

        long now = System.currentTimeMillis();
        boolean measuring = (now - changedAt) < SCALE_IDLE_MS;
        String ts = isoUtc(now);
        String lastTs = isoUtc(lastDataAt);

        String weightBody = String.format(Locale.US,
                "{\"state\":\"%.2f\",\"attributes\":{\"friendly_name\":\"AFU 体脂秤 体重\","
                        + "\"unit_of_measurement\":\"kg\",\"device_class\":\"weight\",\"state_class\":\"measurement\","
                        + "\"impedance\":%d,\"stable\":%s,\"battery\":%d,\"charging\":%s,"
                        + "\"last_measurement\":\"%s\",\"raw\":\"%s\",\"source\":\"lephone BLE\"}}",
                w, imp, stable, battery, charging, lastTs, raw);
        int c1 = postState(host, token, "sensor.afu_scale_weight", weightBody, 6000);

        String impBody = String.format(Locale.US,
                "{\"state\":\"%d\",\"attributes\":{\"friendly_name\":\"AFU 体脂秤 阻抗\","
                        + "\"unit_of_measurement\":\"\\u03a9\",\"state_class\":\"measurement\","
                        + "\"last_measurement\":\"%s\"}}", imp, lastTs);
        postState(host, token, "sensor.afu_scale_impedance", impBody, 6000);

        // BIA 估算(与 carl-chang/afu_scale 相同的经验公式; 身高/年龄/性别可在 App 设置里修改)
        int height = Prefs.scaleHeight(this);
        int age = Prefs.scaleAge(this);
        boolean male = Prefs.scaleMale(this);
        if (height > 0 && age > 0) {
            double hm = height / 100.0;
            double bmi = w / (hm * hm);
            double fat = male
                    ? (0.18 * bmi + 0.012 * age + 0.018 * imp - 3.2)
                    : (0.26 * bmi + 0.011 * age + 0.020 * imp - 2.5);
            fat = clamp(fat, 5.0, 55.0);
            double water = clamp(69.7 - fat * 0.55, 35.0, 75.0);
            double bone = clamp(w * (male ? 0.047 : 0.040), 1.5, 5.5);
            double protein = clamp(16.0 + (water - 50.0) * 0.12, 10.0, 24.0);
            double muscle = Math.max(0.0, w * (1.0 - fat / 100.0) - bone);

            postState(host, token, "sensor.afu_scale_bmi",
                    numBody("AFU 体脂秤 BMI", bmi, "", "measurement", lastTs), 6000);
            postState(host, token, "sensor.afu_scale_body_fat",
                    numBody("AFU 体脂秤 体脂率", fat, "%", "measurement", lastTs), 6000);
            postState(host, token, "sensor.afu_scale_water",
                    numBody("AFU 体脂秤 水分率", water, "%", "measurement", lastTs), 6000);
            postState(host, token, "sensor.afu_scale_muscle",
                    numBody("AFU 体脂秤 肌肉量", muscle, "kg", "measurement", lastTs), 6000);
            postState(host, token, "sensor.afu_scale_protein",
                    numBody("AFU 体脂秤 蛋白质率", protein, "%", "measurement", lastTs), 6000);
            postState(host, token, "sensor.afu_scale_bone",
                    numBody("AFU 体脂秤 骨量", bone, "kg", "measurement", lastTs), 6000);
        }

        String measBody = String.format(Locale.US,
                "{\"state\":\"%s\",\"attributes\":{\"friendly_name\":\"AFU 体脂秤 测量中\","
                        + "\"device_class\":\"running\",\"last_change\":\"%s\"}}",
                measuring ? "on" : "off", isoUtc(changedAt));
        postState(host, token, "binary_sensor.afu_scale_measuring", measBody, 6000);

        if (c1 > 0) {
            Log.i(TAG, String.format(Locale.US, "scale HA report code=%d weight=%.2f imp=%d stable=%s battery=%d",
                    c1, w, imp, stable, battery));
            updateNotification(String.format(Locale.US, "多模网关 · 体脂秤 %.2fkg · %d 个 BLE 设备",
                    w, seen.size()));
        } else {
            Log.e(TAG, "scale HA report failed code=" + c1);
        }
    }

    private String numBody(String name, double value, String unit, String stateClass, String ts) {
        String unitAttr = (unit == null || unit.length() == 0) ? ""
                : String.format(Locale.US, "\"unit_of_measurement\":\"%s\",", unit);
        return String.format(Locale.US,
                "{\"state\":\"%.2f\",\"attributes\":{\"friendly_name\":\"%s\",%s"
                        + "\"state_class\":\"%s\",\"last_measurement\":\"%s\"}}",
                value, name, unitAttr, stateClass, ts);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String isoUtc(long millis) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(millis));
    }

    /** POST /api/states/{entityId}; 返回 HTTP 状态码, 失败返回 -1。 */
    private int postState(String host, String token, String entityId, String body, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(host + "/api/states/" + entityId);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Content-Type", "application/json");
            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) Log.w(TAG, "HA " + entityId + " code=" + code);
            return code;
        } catch (Throwable t) {
            Log.e(TAG, "HA post " + entityId + ": " + t);
            return -1;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 透传 MiBeacon 原始广播给 relay (由 relay 用 bindkey 解密并上报 HA)。后台线程调用。 */
    private void postAdv(String mac, String advHex, int rssi) {
        HttpURLConnection conn = null;
        try {
            String host = Prefs.haHost(this);
            URL url = new URL(host + "/kzs/ble/adv");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            String body = "{\"mac\":\"" + mac + "\",\"data\":\"" + advHex
                    + "\",\"rssi\":" + rssi + "}";
            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            if (code != 200) Log.w(TAG, "adv post " + mac + " code=" + code);
        } catch (Throwable t) {
            Log.e(TAG, "adv post " + mac + ": " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    private static String hex(byte[] d) {
        if (d == null) return "";
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }

    private Notification buildNotification(String text) {
        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("多模网关")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Throwable ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopScan();
        super.onDestroy();
    }
}
