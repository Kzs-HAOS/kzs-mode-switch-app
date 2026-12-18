#!/bin/bash
# Keep the ADB reverse tunnel alive: phone 127.0.0.1:18123 -> host 127.0.0.1:18123
# The host relay.py then forwards 127.0.0.1:18123 -> HA 10.0.0.178:8123.
# Re-applies the reverse rule whenever adb reconnects / phone reboots.
SERIAL=VOI7JFCMIVSWWGAM
adb() { /usr/bin/adb "$@"; }
while true; do
  STATE=$(adb get-state 2>/dev/null)
  if [ "$STATE" = "device" ]; then
    if ! adb -s "$SERIAL" reverse --list 2>/dev/null | grep -q 'tcp:18123'; then
      adb -s "$SERIAL" reverse tcp:18123 tcp:18123 >/dev/null 2>&1
      echo "$(date) reverse rule (re)applied"
    fi
  fi
  sleep 10
done
