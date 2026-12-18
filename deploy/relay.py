#!/usr/bin/env python3
"""TCP relay 127.0.0.1:18123 -> HA 10.0.0.178:8123 with AFU scale REST->MQTT bridge.

The lephone App posts scale data to /api/states/sensor.afu_scale_* over the ADB
reverse tunnel. Those 9 entities are registered under the MQTT device
"蚂蚁阿福体脂秤". To feed them, we intercept those POSTs, publish the state to
MQTT, and return 200 without writing the REST state-only entity. All other
requests (e.g. sensor.lephone_bt_gateway) are transparently relayed to HA.
"""
import json
import logging
import os
import socket
import threading

LISTEN_HOST = "127.0.0.1"
LISTEN_PORT = 18123
TARGET_HOST = "10.0.0.178"
TARGET_PORT = 8123
CONF_PATH = "/opt/kzs-hagateway/mqtt.conf"
SENSORS_CONF = "/opt/kzs-hagateway/sensors.conf"  # LinpTech bindkey (600, 不入库)
BUF = 65536

# LinpTech HS1BB2 (领普人体传感器3) — 从米家提取的 16 字节 MiBeacon bindkey。
# 生产部署时放在 sensors.conf {"linptech_bindkey":"...","linptech_macs":[...]}，
# 不入库。下面函数按需加载，源码中不含密钥。
LINPTECH_MACS = {"a4c1380a3fb8"}  # 默认要关注的 MAC（无冒号、小写）
ADV_PATH = "/kzs/ble/adv"

import mibeacon
import linptech_motion


def linptech_bindkey():
    """Load the MiBeacon bindkey from the local secrets file (never in repo)."""
    try:
        with open(SENSORS_CONF) as f:
            conf = json.load(f)
        return conf.get("linptech_bindkey", "")
    except Exception:
        return ""

# REST entity id -> MQTT state topic key
AFU_MAP = {
    "/api/states/sensor.afu_scale_weight": "weight",
    "/api/states/sensor.afu_scale_impedance": "impedance",
    "/api/states/sensor.afu_scale_bmi": "bmi",
    "/api/states/sensor.afu_scale_body_fat": "body_fat",
    "/api/states/sensor.afu_scale_water": "water",
    "/api/states/sensor.afu_scale_muscle": "muscle",
    "/api/states/sensor.afu_scale_protein": "protein",
    "/api/states/sensor.afu_scale_bone": "bone",
    "/api/states/binary_sensor.afu_scale_measuring": "measuring",
}

logging.basicConfig(level=logging.INFO,
                    format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("kzs-ha-relay")

_mqtt = None


def mqtt_client():
    global _mqtt
    if _mqtt is not None:
        return _mqtt
    import paho.mqtt.client as mqtt
    conf = {}
    try:
        with open(CONF_PATH) as f:
            conf = json.load(f)
    except Exception as e:
        log.error("cannot read %s: %s", CONF_PATH, e)
        return None
    c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="kzs-ha-relay-afu")
    c.username_pw_set(conf.get("user", "kzs"), conf.get("password", ""))
    try:
        c.connect(conf.get("host", "10.0.0.178"), int(conf.get("port", 1883)), 10)
        c.loop_start()
        _mqtt = c
        log.info("MQTT connected to %s", conf.get("host", "10.0.0.178"))
    except Exception as e:
        log.error("MQTT connect failed: %s", e)
    return _mqtt


def publish_afu(path, body):
    key = AFU_MAP.get(path)
    if not key:
        return False
    try:
        state = json.loads(body.decode("utf-8")).get("state", "")
    except Exception:
        return False
    c = mqtt_client()
    if c is None:
        return False
    c.publish("hagateway/afu_scale/" + key + "/state", str(state), qos=1)
    log.info("AFU MQTT %s=%s", key, state)
    return True


def publish_ble_adv(body):
    """Decode a MiBeacon advertisement posted by the App and feed HA via MQTT."""
    try:
        obj = json.loads(body.decode("utf-8"))
    except Exception as e:
        log.error("adv json: %s", e)
        return False
    mac = str(obj.get("mac", "")).replace(":", "").replace("-", "").lower()
    hexdata = str(obj.get("data", "")).replace(" ", "")
    if not hexdata:
        log.debug("adv ignored (empty) mac=%s", mac)
        return False
    bindkey = linptech_bindkey()
    if not bindkey:
        log.warning("linptech bindkey not configured (%s)", SENSORS_CONF)
        return False
    try:
        raw = bytes.fromhex(hexdata)
    except ValueError:
        log.error("adv bad hex: %s", hexdata[:64])
        return False
    # 小米传感器常用随机广播地址, 真实设备身份靠 service data 内嵌 MAC + AES-CCM MIC。
    # 不按广播 mac 过滤: 传 mac 仅作为"无内嵌 MAC"帧的 nonce 兜底; decode 会优先用
    # 帧内嵌 MAC 并校验 MIC, MIC 不匹配即返回 None(不会误报其它设备)。
    decoded = mibeacon.decode_advertisement(raw, bindkey, mac or None)
    if decoded is None:
        log.debug("adv decode failed (MIC mismatch or no object) mac=%s counter=%s",
                  mac, obj.get("counter"))
        return False
    # MIC 校验已通过, 再用产品 ID 与内嵌 MAC 做最终白名单确认。
    if decoded.get("product_id") != 0x50D4:
        log.debug("adv product_id=%s not linp hs1bb2, ignored", decoded.get("product_id"))
        return False
    inner_mac = decoded.get("xiaomi_mac", "")
    if inner_mac and inner_mac not in LINPTECH_MACS:
        log.debug("adv inner_mac=%s not in whitelist, ignored", inner_mac)
        return False
    log.info("LinpTech adv OK mac(adv)=%s inner=%s counter=%s decoded=%s",
             mac, inner_mac, decoded.get("counter"), decoded)
    c = mqtt_client()
    if c is None:
        return False
    return linptech_motion.update(decoded, c)


def read_request(conn):
    """Read one HTTP request (headers + body). Return (raw, path, body) or None."""
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = conn.recv(BUF)
        if not chunk:
            return None
        buf += chunk
        if len(buf) > 1024 * 1024:
            return None
    header, rest = buf.split(b"\r\n\r\n", 1)
    lines = header.split(b"\r\n")
    try:
        path = lines[0].decode("latin1").split()[1]
    except Exception:
        return None
    clen = 0
    for line in lines[1:]:
        if line.lower().startswith(b"content-length:"):
            try:
                clen = int(line.split(b":", 1)[1].strip())
            except Exception:
                pass
    while len(rest) < clen:
        chunk = conn.recv(BUF)
        if not chunk:
            return None
        rest += chunk
    body = rest[:clen]
    leftover = rest[clen:]
    return header + b"\r\n\r\n" + body, path, body, leftover


def pump(src, dst, tag):
    try:
        while True:
            data = src.recv(BUF)
            if not data:
                break
            dst.sendall(data)
    except Exception as e:
        log.debug("%s: %s", tag, e)
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except Exception:
            pass


def handle(conn, addr):
    log.info("connect from %s", addr)
    try:
        req = read_request(conn)
        if req is None:
            conn.close()
            return
        raw, path, body, leftover = req
        if path in AFU_MAP and publish_afu(path, body):
            conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            conn.close()
            return
        if path == ADV_PATH:
            ok = publish_ble_adv(body)
            status = b"200 OK" if ok else b"202 Accepted"
            conn.sendall(b"HTTP/1.1 " + status +
                         b"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            conn.close()
            return
        # transparent relay: send the first request then pump both directions
        up = socket.create_connection((TARGET_HOST, TARGET_PORT), timeout=10)
        up.sendall(raw + leftover)
        t1 = threading.Thread(target=pump, args=(conn, up, "phone->ha"), daemon=True)
        t2 = threading.Thread(target=pump, args=(up, conn, "ha->phone"), daemon=True)
        t1.start(); t2.start(); t1.join(); t2.join()
        conn.close(); up.close()
    except Exception as e:
        log.error("handle: %s", e)
        try:
            conn.close()
        except Exception:
            pass


def main():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((LISTEN_HOST, LISTEN_PORT))
    srv.listen(16)
    log.info("listening on %s:%s -> %s:%s (AFU REST->MQTT bridge)",
             LISTEN_HOST, LISTEN_PORT, TARGET_HOST, TARGET_PORT)
    while True:
        conn, addr = srv.accept()
        threading.Thread(target=handle, args=(conn, addr), daemon=True).start()


if __name__ == "__main__":
    main()
