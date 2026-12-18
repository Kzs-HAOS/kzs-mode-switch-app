#!/usr/bin/env python3
"""LinpTech HS1BB2 (领普人体传感器3) -> Home Assistant MQTT bridge.

Consumes decoded MiBeacon dictionaries from mibeacon.decode_advertisement() and
publishes MQTT discovery + state for motion, illuminance and battery, grouped
under one HA device "领普人体传感器3".

Device identity (read from Mi Home cache on mi6):
    model linp.motion.hs1bb2, MAC A4:C1:38:0A:3F:B8, product_id 0x50D4
"""
import json
import logging

log = logging.getLogger("kzs-ha-relay")

DEVICE_ID = "linp_hs1bb2_a4c1380a3fb8"
DEVICE_NAME = "领普人体传感器3"
MAC = "A4:C1:38:0A:3F:B8"
MODEL = "linp.motion.hs1bb2"
MANUFACTURER = "Linptech 领普"

DISCOVERY_PREFIX = "homeassistant"
STATE_TOPIC = "hagateway/linptech_motion/state"

# entity key -> (component, name, device_class, unit, value_template)
ENTITIES = {
    "motion": ("binary_sensor", "人体移动", "motion", None, "{{ value_json.motion }}"),
    "illuminance": ("sensor", "照度", "illuminance", "lx", "{{ value_json.illuminance }}"),
    "battery": ("sensor", "电量", "battery", "%", "{{ value_json.battery }}"),
}

_discovery_done = set()
_last_state = {"motion": None, "illuminance": None, "battery": None}


def _device_block():
    return {
        "identifiers": [DEVICE_ID],
        "name": DEVICE_NAME,
        "model": MODEL,
        "manufacturer": MANUFACTURER,
        "connections": [["mac", MAC]],
    }


def publish_discovery(c):
    for key, (comp, name, dev_cls, unit, val_tpl) in ENTITIES.items():
        uid = DEVICE_ID + "_" + key
        topic = f"{DISCOVERY_PREFIX}/{comp}/{uid}/config"
        payload = {
            # HA 会把 device.name 作为前缀; 这里只放实体名, 避免"设备名 设备名 实体名"重复
            "name": name,
            "unique_id": uid,
            "state_topic": STATE_TOPIC,
            "value_template": val_tpl,
            "device": _device_block(),
            "availability_topic": STATE_TOPIC + "/availability",
            "payload_available": "online",
            "payload_not_available": "offline",
        }
        if dev_cls:
            payload["device_class"] = dev_cls
        if unit:
            payload["unit_of_measurement"] = unit
        if comp == "binary_sensor":
            payload["payload_on"] = "True"
            payload["payload_off"] = "False"
        c.publish(topic, json.dumps(payload, ensure_ascii=False), qos=1, retain=True)
    c.publish(STATE_TOPIC + "/availability", "online", qos=1, retain=True)
    log.info("LinpTech discovery published (3 entities)")


def update(decoded, c):
    """Update HA state from a decoded MiBeacon dict. Returns True if published."""
    if not decoded:
        return False
    pid = decoded.get("product_id")
    if pid != 0x50D4:
        return False  # not our sensor

    changed = False
    for key in ("motion", "illuminance", "battery"):
        v = decoded.get(key)
        if v is not None and v != _last_state[key]:
            _last_state[key] = v
            changed = True

    if "done" not in _discovery_done:
        publish_discovery(c)
        _discovery_done.add("done")

    # Publish full state compactly on every valid frame; HA value_template picks fields.
    c.publish(STATE_TOPIC, json.dumps(_last_state, ensure_ascii=False), qos=1)
    if changed:
        log.info("LinpTech MQTT state=%s", _last_state)
    return True
