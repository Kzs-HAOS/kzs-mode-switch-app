# 多模网关切换（一键切换 App）

> 原属 [yhgw-openwrt](https://github.com/Kzs-HAOS/yhgw-openwrt) 固件项目，现拆分为独立仓库维护。

一个跑在 **lephone 手机**上的最小 Android App：在「**智能手机模式**」与「**HomeAssistant 多模蓝牙网关模式**」之间一键切换。

## 设计原则（重要）

切换动作**绝不触碰 WiFi**——不调用 `svc wifi disable/enable`、不改 SSID、不改随机 MAC。这样在两种模式之间来回切换时，光猫 `kzs` 双频 WiFi 的关联保持不变，不会因为重连 WiFi 触发 RTL8192CD 私有驱动的关联超时问题。

网络通道走 **USB ADB 反向隧道**：手机 `127.0.0.1:18123` → 宿主机中继 → HA `10.0.0.178:8123`，全程不依赖手机 WiFi 直连 HA。

## 功能

- **一键切换**：主界面一个按钮在「智能手机 / 多模网关」两态间切换，状态持久化（`SharedPreferences`）。
- **蓝牙网关**：`GatewayService` 常驻，扫描 BLE 广播（含蚂蚁阿福 AFU 体脂秤 `B0:82:AB:1B:9C:98`），解析体重/阻抗并计算 BMI、体脂率、水分率、肌肉量、蛋白质、骨量，1.5 秒防抖上报 HA。
- **开机自启**：`BootReceiver` 监听 `BOOT_COMPLETED`。
- **HA 上报**：REST `POST /api/states/...`，网络请求全部在后台线程（规避 `NetworkOnMainThreadException`）。
- **MQTT 桥接**：宿主机 `deploy/relay.py` 把 9 个体脂秤 REST state 转成 MQTT discovery 实体的 state，统一归入 HA 设备「蚂蚁阿福体脂秤」。
- **领普人体传感器3**：被动捕获 MiBeacon 广播（MAC `A4:C1:38:0A:3F:B8`，model `linp.motion.hs1bb2`），App 透传原始 `0xFE95` Service Data 给 relay，relay 用 bindkey 解密出 motion / 照度 / 电量，生成 HA 设备「领普人体传感器3」（3 个实体）。**切换不碰 WiFi 的设计同样适用于它**。

## 目录结构

```
.
├── AndroidManifest.xml              # 权限与组件声明
├── build.sh                         # 最小工具链构建脚本（无需完整 Android SDK）
├── java/com/kzs/hagateway/
│   ├── MainActivity.java            # 一键切换 UI
│   ├── GatewayService.java          # BLE 扫描 + 体脂秤协议解析 + HA 上报
│   ├── BootReceiver.java            # 开机自启
│   └── Prefs.java                   # 模式/HA 地址/令牌/体脂秤参数持久化
├── res/values/                      # 字符串与主题
└── deploy/                          # 宿主机常驻服务
    ├── relay.py                     # TCP 中继 + 体脂秤 REST->MQTT 桥 + MiBeacon 广播端点
    ├── mibeacon.py                  # MiBeacon v4/v5 AES-CCM 解密 + Object TLV 解析（可离线自测）
    ├── linptech_motion.py           # 领普人体传感器3 -> HA MQTT discovery/state
    ├── sensors.conf.example         # bindkey 配置模板（真实值放现场 sensors.conf，不入库）
    ├── usb-tunnel.sh                # 维持 ADB reverse tcp:18123
    ├── kzs-usb-tunnel.service
    └── kzs-ha-relay.service
```

## 领普人体传感器3（linp.motion.hs1bb2）

这是**标准加密 MiBeacon 传感器，不是 BLE Mesh**（米家官方 `xiaomi_ble` 集成明确不支持 Mesh，但支持这类广播设备）。它周期性广播 `0xFE95` Service Data，motion/照度/电量在 AES-CCM 加密的 Object 里，需 16 字节 bindkey 解密。

**随机广播地址处理（关键）**：小米传感器常用随机/厂商自定义 BLE 广播地址，真实设备 MAC 内嵌在 MiBeacon service data 中（Frame Control bit4=1）。因此 App **不按广播 MAC 过滤**，而是透传所有加密的 `0xFE95` 广播；relay 端用 bindkey 做 AES-CCM MIC 校验，再从解密结果中取内嵌 MAC + product_id（`0x50D4`）做白名单确认。MIC 不匹配或设备不符的广播直接丢弃，**不会误报**，也无需为每台设备改 App。

数据链路：

```
传感器 BLE 广播(任意地址) → lephone App 透传所有加密 FE95 → POST /kzs/ble/adv (USB 隧道)
    → relay.py: MIC 解密 + 内嵌 MAC 校验 → MQTT discovery/state → HA 设备「领普人体传感器3」
```

一次性配置（宿主机）：

```bash
# 1) 从米家提取 bindkey（在已添加该传感器的手机上，读米家数据目录）：
#    - shared_prefs/ble_device_prop_cache.*.xml 里该 MAC 的 encryptedToken
#    - 用米家账号 serviceToken 解密: key=MD5(serviceToken), AES-ECB 解 encryptedToken 取前16字节
# 2) 写现场配置（600，不入库）：
cp deploy/sensors.conf.example /opt/kzs-hagateway/sensors.conf
# 编辑填入 linptech_bindkey（32 位十六进制）
chmod 600 /opt/kzs-hagateway/sensors.conf
# 3) 安装依赖并重启 relay
pip3 install -r deploy/requirements.txt
systemctl restart kzs-ha-relay
```

验证解密算法（离线，无需设备）：

```bash
python3 deploy/mibeacon.py     # 输出 SELFTEST OK
```

HA 中会出现设备「领普人体传感器3」（identifiers `mqtt/linp_hs1bb2_a4c1380a3fb8`，connections `mac/a4:c1:38:0a:3f:b8`），含 3 个实体：人体移动（binary_sensor）、照度（lx）、电量（%），MQTT topic `hagateway/linptech_motion/state`。传感器是**事件驱动**广播（有人移动/周期心跳才发），刚部署后若状态未更新，等待一次触发即可；也可临时 POST 一帧验证链路：

```bash
# 构造真实 bindkey 的帧注入(离线验证用, 脚本见部署机):
python3 /path/to/e2e_linptech.py   # 预期 POST 200, relay 日志出现 "LinpTech adv OK"
```

## 构建

无需完整 Android SDK，只需 JDK（javac/jarsigner/keytool）+ 三个 jar。把以下工具放到仓库根的 `tools/android-sdk/`：

```
tools/android-sdk/android.jar
tools/android-sdk/r8.jar
tools/android-sdk/aapt2.jar   # 从 aapt2.jar 解出 aapt2.exe（Windows）
```

然后：

```bash
# 令牌从环境变量注入，源码中不保存明文令牌
HA_TOKEN='<HomeAssistant 长期访问令牌>' bash build.sh
# 产出 build/hagateway-v1.0.apk
```

`build.sh` 会保留 `.hagateway-debug.jks` 签名密钥以保证 `install -r` 覆盖升级签名一致；该密钥**不入库**（`.gitignore` 已忽略），由脚本首次构建时自动生成。

安装：

```bash
adb -s <手机序列号> install -r build/hagateway-v1.0.apk
```

> 在 App 内也可手动填写 HA 地址与令牌，会覆盖构建时注入的默认值。默认 HA 地址为 `http://127.0.0.1:18123`（走 USB 反向隧道）。

## 部署（宿主机）

```bash
mkdir -p /opt/kzs-hagateway
cp deploy/*.py deploy/*.sh /opt/kzs-hagateway/
cp deploy/*.service /etc/systemd/system/
# MQTT 连接参数（不进仓库）：/opt/kzs-hagateway/mqtt.conf，权限 600
# 内容：{"host":"10.0.0.178","port":1883,"user":"<用户>","password":"<密码>"}
systemctl enable --now kzs-usb-tunnel kzs-ha-relay
```

`usb-tunnel.sh` 中的 `SERIAL` 与 `relay.py` 中的 HA 地址/端口按现场实际修改。

## 安全

- HA 长期令牌**不入库**：构建期经 `HA_TOKEN` 环境变量写入 `BuildConfig.HA_TOKEN`，运行期也可在 App 内输入存于手机 `SharedPreferences`。
- MQTT 凭据放现场文件 `/opt/kzs-hagateway/mqtt.conf`（600），不进仓库。
- 签名密钥 `.hagateway-debug.jks` 不进仓库。

## 关联项目

- 固件与刷机镜像：[yhgw-openwrt](https://github.com/Kzs-HAOS/yhgw-openwrt)
