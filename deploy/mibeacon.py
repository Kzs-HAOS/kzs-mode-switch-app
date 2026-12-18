#!/usr/bin/env python3
"""Xiaomi MiBeacon v4/v5 passive decoder for LinpTech HS1BB2 motion sensor.

Decodes encrypted 0xFE95 Service Data using a 16-byte bindkey. Implements the
same algorithm as Home Assistant's xiaomi-ble integration:

    nonce = mac[::-1] + data[2:5] + data[-7:-4]   # 6+3+3 = 12 bytes
    aad   = b"\\x11"
    mic   = data[-4:]
    payload = AESCCM(bindkey, tag_length=4).decrypt(nonce, data[i:-7]+mic, aad)

Then parses MiBeacon Object TLVs (little-endian 2-byte type, 1-byte len, data).

Supported objects for linp.motion.hs1bb2:
    0x0003 motion detected (event)
    0x1017 seconds without motion (<=30 => motion ON)
    0x101b no-motion timeout => motion OFF
    0x1007 illuminance (uint24 LE, lux)
    0x100a battery percent
    0x4805 float illuminance (some LinpTech firmware)

This module has no HA dependency and is unit-testable offline.
"""
import struct
from Cryptodome.Cipher import AES

MIBEACON_UUID = "0000fe95-0000-1000-8000-00805f9b34fb"

# Xiaomi service data 16-bit UUID appears as bytes fe 95 in AD type 0x16.
SERVICE_DATA_PREFIX = b"\x95\xfe"


def _u16(b, o=0):
    return b[o] | (b[o + 1] << 8)


def decode_advertisement(service_data, bindkey_hex, src_mac_hex=None):
    """Decode one MiBeacon Service Data blob (the value of AD type 0x16 / FE95).

    Args:
        service_data: bytes, starting with 0x95 0xfe (UUID LE) then frame bytes,
                      OR raw frame bytes starting at Frame Control.
        bindkey_hex: 32 hex chars (16-byte bindkey).
        src_mac_hex: optional "a4:c1:38:0a:3f:b8" / "A4C1380A3FB8" of the advertiser,
                     used for MAC validation and nonce construction.

    Returns:
        dict with keys: product_id, counter, version, encrypted, motion(bool|None),
        illuminance(lux|None), battery(int|None), objects(list), raw_payload(hex)
        or None if not parseable / MAC mismatch / MIC fails.
    """
    d = bytes(service_data)
    if len(d) >= 2 and d[0:2] == SERVICE_DATA_PREFIX:
        d = d[2:]
    if len(d) < 5:
        return None

    fc = _u16(d, 0)
    version = (fc >> 12) & 0xF
    encrypted = bool((fc >> 3) & 1)
    has_mac = bool((fc >> 4) & 1)
    has_cap = bool((fc >> 5) & 1)
    has_obj = bool((fc >> 6) & 1)
    mesh = bool((fc >> 7) & 1)
    product_id = _u16(d, 2)
    counter = d[4]

    # Locate the object/payload offset i and the Xiaomi MAC used by nonce.
    i = 5
    if has_mac:
        if len(d) < i + 6:
            return None
        xiaomi_mac = d[i:i + 6][::-1]  # frame stores reversed MAC
        i += 6
    else:
        if not src_mac_hex:
            return None
        xiaomi_mac = bytes.fromhex(src_mac_hex.replace(":", "").replace("-", ""))

    # 广播地址与帧内嵌 MAC 不一致时(小米随机广播地址), 以 MIC 校验为准,
    # 不强拒绝。只有无内嵌 MAC 的帧才依赖 src_mac_hex 构造 nonce。
    if src_mac_hex and not has_mac:
        try:
            xiaomi_mac = bytes.fromhex(src_mac_hex.replace(":", "").replace("-", ""))
        except ValueError:
            return None

    if has_cap:
        if len(d) < i + 1:
            return None
        cap = d[i]
        i += 1
        if cap & 0x20:  # I/O capability present
            i += 2

    payload = None
    if encrypted:
        if not bindkey_hex:
            return None
        if len(d) < i + 9:
            return None
        bindkey = bytes.fromhex(bindkey_hex.replace(":", ""))
        if len(bindkey) != 16:
            return None
        if version <= 3:
            # legacy v2/v3: 12-byte key expanded with fixed 4 bytes, AES-CBC no MIC
            bindkey = bindkey[0:6] + bytes.fromhex("8d3d3c97") + bindkey[6:]
            cipher = AES.new(bindkey, AES.MODE_CBC, iv=b"\x00" * 16)
            payload = cipher.decrypt(d[i:-4])
        else:
            # v4/v5: AES-CCM, tag_length=4
            nonce = xiaomi_mac[::-1] + d[2:5] + d[-7:-4]
            mic = d[-4:]
            cipher = AES.new(bindkey, AES.MODE_CCM, nonce=nonce, mac_len=4)
            cipher.update(b"\x11")  # associated data
            try:
                # PyCryptodome decrypt_and_verify takes ciphertext WITHOUT the
                # tag as arg1 and the tag as arg2 (unlike cryptography.AESCCM).
                payload = cipher.decrypt_and_verify(d[i:-7], mic)
            except ValueError:  # MIC mismatch
                return None
    else:
        if len(d) < i + 3:
            return None
        payload = d[i:]

    result = {
        "product_id": product_id,
        "counter": counter,
        "version": version,
        "encrypted": encrypted,
        "mesh": mesh,
        "xiaomi_mac": xiaomi_mac.hex(),
        "motion": None,
        "illuminance": None,
        "battery": None,
        "objects": [],
        "raw_payload": payload.hex(),
    }
    _parse_objects(payload, result)
    return result


def _parse_objects(payload, out):
    p = 0
    n = len(payload)
    while n >= p + 3:
        typ = _u16(payload, p)
        ln = payload[p + 2]
        end = p + 3 + ln
        if end > n:
            break
        val = payload[p + 3:end]
        out["objects"].append((typ, val.hex()))
        if typ == 0x0003:          # motion detected (event, no clear)
            if val:
                out["motion"] = bool(val[0])
        elif typ == 0x1017:        # seconds without motion
            if len(val) == 4:
                secs = struct.unpack("<I", val)[0]
                out["motion"] = secs <= 30
        elif typ == 0x101B:        # no-motion timeout
            out["motion"] = False
        elif typ == 0x100F:        # motion + illuminance (uint24 lux)
            if len(val) == 3:
                out["illuminance"] = val[0] | (val[1] << 8) | (val[2] << 16)
                out["motion"] = True
        elif typ == 0x1007:        # illuminance uint24
            if len(val) == 3:
                out["illuminance"] = val[0] | (val[1] << 8) | (val[2] << 16)
        elif typ == 0x4805:        # float illuminance
            if len(val) == 4:
                out["illuminance"] = round(struct.unpack("<f", val)[0], 1)
        elif typ == 0x100A:        # battery percent
            if val:
                out["battery"] = val[0]
        p = end


def selftest():
    """Offline round-trip test: encrypt a known payload, then decode it."""
    # 测试用任意 16 字节密钥即可验证算法, 不使用真实设备 bindkey
    bindkey = "00112233445566778899aabbccddeeff"
    mac = bytes.fromhex("a4c1380a3fb8")
    # Objects: motion detected (0103 0000 as 0x0003 len0? use 0x0003 len1 val1),
    # illuminance 0x1007 len3 = 250 lux, battery 0x100a len1 = 87
    objs = (
        bytes([0x03, 0x00, 0x01, 0x01]) +          # 0x0003 len1 = 1
        bytes([0x07, 0x10, 0x03, 0xFA, 0x00, 0x00]) +  # 0x1007 len3 = 250
        bytes([0x0A, 0x10, 0x01, 0x57])            # 0x100a len1 = 87
    )
    product_id = 0x50D4
    counter = 42
    random = bytes([0x11, 0x22, 0x33])
    fc = (5 << 12) | (1 << 6) | (1 << 4) | (1 << 3)  # v5, obj, MAC included, encrypted
    # Build frame with MAC included (bit4): fc + pid(2) + counter + mac(6) + random(3) + enc_objs + mic(4)
    # Official layout: fc(2) pid(2) counter(1) [mac(6)] [cap] CIPHER RANDOM(3) MIC(4)
    # So d[i:-7] = cipher, d[-7:-4] = random, d[-4:] = mic.
    head = bytes([fc & 0xFF, (fc >> 8) & 0xFF,
                  product_id & 0xFF, (product_id >> 8) & 0xFF, counter]) + mac[::-1]
    nonce = mac[::-1] + head[2:5] + random
    cipher = AES.new(bytes.fromhex(bindkey), AES.MODE_CCM, nonce=nonce, mac_len=4)
    cipher.update(b"\x11")
    enc = cipher.encrypt(objs)
    mic = cipher.digest()
    frame = head + enc + random + mic

    got = decode_advertisement(b"\x95\xfe" + frame, bindkey, mac.hex())
    assert got is not None, "decode returned None"
    assert got["product_id"] == product_id, got
    assert got["motion"] is True, got
    assert got["illuminance"] == 250, got
    assert got["battery"] == 87, got
    assert got["encrypted"] and got["version"] == 5, got
    print("SELFTEST OK:", got)


if __name__ == "__main__":
    selftest()
