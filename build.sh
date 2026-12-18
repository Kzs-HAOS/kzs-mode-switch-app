#!/bin/bash
# 用最小工具链构建"多模网关切换"APK (无需完整 Android SDK)
# 依赖: JDK(javac/jarsigner/keytool), tools/android-sdk/{android.jar,r8.jar,aapt2.jar}
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
# 本仓库为扁平结构, SDK 在 ./tools/android-sdk; 也兼容旧的 yhgw-openwrt 三层布局。
if [ -d "$HERE/tools/android-sdk" ]; then
  SDK="$HERE/tools/android-sdk"
else
  ROOT="$(cd "$HERE/../../.." && pwd)"
  SDK="$ROOT/tools/android-sdk"
fi
OUT="$HERE/build"
WORK="$OUT/work"

# Java 工具需要 Windows 路径
w(){ cygpath -w "$1"; }
JAVAC="$(which javac)"
JARSIGNER="$(dirname "$JAVAC")/jarsigner"
KEYTOOL="$(dirname "$JAVAC")/keytool"

# 保留签名密钥以便原地升级(签名一致才能 -r 覆盖安装)
if [ -f "$WORK/debug.jks" ]; then cp "$WORK/debug.jks" "$OUT/../.hagateway-debug.jks" 2>/dev/null || true; fi
rm -rf "$OUT"; mkdir -p "$WORK/compiled" "$WORK/classes" "$WORK/gen" "$WORK/dex"
if [ -f "$OUT/../.hagateway-debug.jks" ]; then cp "$OUT/../.hagateway-debug.jks" "$WORK/debug.jks"; fi

# 1. 解压 aapt2.exe
(cd "$WORK" && unzip -oq "$SDK/aapt2.jar" aapt2.exe)
AAPT2="$WORK/aapt2.exe"

# 2. aapt2 compile 资源
"$AAPT2" compile --dir "$(w "$HERE/res")" -o "$(w "$WORK/compiled/res.zip")"

# 3. aapt2 link 生成 R.java 与基础 APK (含资源/清单)
"$AAPT2" link \
  -o "$(w "$WORK/base.apk")" \
  -I "$(w "$SDK/android.jar")" \
  --manifest "$(w "$HERE/AndroidManifest.xml")" \
  -R "$(w "$WORK/compiled/res.zip")" \
  --java "$(w "$WORK/gen")" \
  --min-sdk-version 21 \
  --target-sdk-version 23 \
  --auto-add-overlay

# 3.5 生成 BuildConfig(令牌从环境变量 HA_TOKEN 注入, 绝不入库)
#     本地部署示例: HA_TOKEN='xxx' bash build.sh  -> APK 内置令牌, 源码保持干净
mkdir -p "$WORK/gen/com/kzs/hagateway"
{
  echo 'package com.kzs.hagateway;'
  echo 'public final class BuildConfig {'
  echo '  public static final String HA_TOKEN = "'"${HA_TOKEN:-}"'";'
  echo '}'
} > "$WORK/gen/com/kzs/hagateway/BuildConfig.java"

# 4. javac 编译 java (生成 R.java 一起编译)
find "$HERE/java" "$WORK/gen" -name '*.java' | while read f; do cygpath -w "$f"; done > "$WORK/sources-win.txt"
javac -encoding UTF-8 -source 8 -target 8 -classpath "$(w "$SDK/android.jar")" \
  -d "$(w "$WORK/classes")" @"$WORK/sources-win.txt" 2>&1 | grep -v 'bootstrap class path' || true

if [ ! -f "$WORK/classes/com/kzs/hagateway/MainActivity.class" ]; then
  echo "JAVAC FAILED"; exit 1
fi

# 5. d8 转 dex
find "$WORK/classes" -name '*.class' | while read f; do echo "$(w "$f")"; done > "$WORK/classes-win.txt"
java -cp "$(w "$SDK/r8.jar")" com.android.tools.r8.D8 \
  --output "$(w "$WORK/dex")" \
  --lib "$(w "$SDK/android.jar")" \
  --min-api 21 \
  @"$WORK/classes-win.txt"

# 6. 把 classes.dex 塞进 APK (python zipfile)
python3 - "$WORK/base.apk" "$WORK/dex/classes.dex" "$WORK/app-unsigned.apk" <<'PY'
import sys, zipfile, shutil
base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
shutil.copy(base, out)
with zipfile.ZipFile(out,'a',zipfile.ZIP_DEFLATED) as z:
    z.write(dex,'classes.dex')
PY

# 7. 签名 (debug key)
if [ ! -f "$WORK/debug.jks" ]; then
  "$KEYTOOL" -genkeypair -keystore "$(w "$WORK/debug.jks")" -storepass android \
    -keypass android -alias debugkey -dname "CN=HAGateway,OU=Kzs,O=Kzs,L=CN,C=CN" \
    -validity 10000 -keyalg RSA -keysize 2048 >/dev/null 2>&1
fi
"$JARSIGNER" -keystore "$(w "$WORK/debug.jks")" -storepass android -keypass android \
  "$(w "$WORK/app-unsigned.apk")" debugkey >/dev/null 2>&1

cp "$WORK/app-unsigned.apk" "$OUT/hagateway-v1.0.apk"
echo "APK: $OUT/hagateway-v1.0.apk ($(stat -c%s "$OUT/hagateway-v1.0.apk") bytes)"
