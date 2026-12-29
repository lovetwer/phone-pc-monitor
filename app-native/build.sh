#!/bin/bash
# MonitorX 手机端构建（无 gradle，纯命令行：aapt2 → javac → d8 → aapt add → zipalign → apksigner）
# 用法：./build.sh            # release 签名（monitorx.keystore）
#       ./build.sh debug      # 自测用（build/debug.keystore）
set -e
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-/c/Users/10292/AppData/Local/Android/Sdk}"
BT="$SDK/build-tools/33.0.1"
PLAT="$SDK/platforms/android-33/android.jar"
# aapt2 是 Windows 原生程序，参数里的 /c/... 路径在某些 MSYS 环境下不会被自动转换，统一转成 Windows 路径
command -v cygpath >/dev/null 2>&1 && PLAT="$(cygpath -w "$PLAT")"
JH="${MONITORX_JDK_HOME:-/c/Program Files/Java/jdk-17}"   # CI 可用环境变量覆盖
JAVAC="$JH/bin/javac.exe"
JAR="$JH/bin/jar.exe"
KEYTOOL="$JH/bin/keytool.exe"

OUT=build
rm -rf $OUT
mkdir -p $OUT/classes $OUT/dex $OUT/gen

echo "[1/6] aapt2 compile"
"$BT/aapt2" compile --dir res -o $OUT/res.zip

echo "[2/6] aapt2 link（同时生成 R.java）"
"$BT/aapt2" link -o $OUT/base.apk --manifest AndroidManifest.xml -I "$PLAT" \
    --auto-add-overlay -R $OUT/res.zip --java $OUT/gen \
    --min-sdk-version 23 --target-sdk-version 33

echo "[3/6] javac"
find src $OUT/gen -name '*.java' > $OUT/sources.txt
# 注意：这里用 -classpath 而不是 -bootclasspath。
# android.jar 里的 java.lang.invoke.LambdaMetafactory 是空壳，用 bootclasspath 会让
# 所有 lambda / 方法引用报 "cannot find symbol: metafactory"；改用 classpath 后
# java.* 由 JDK 提供、android.* 由 android.jar 提供，d8 再做脱糖。
# javac 的退出码不能进管道：之前 `javac | grep || true` 把失败吞掉了，而 javac
# 部分报错时仍会写出已成功编译的 class（例如 Ui 失败、MainActivity 成功），
# 于是打出残缺 APK 还报 "APK OK"，装上去直接 NoClassDefFoundError。
# 这里先落日志、按真实退出码中断。
JAVAC_RC=0
"$JAVAC" -J-Duser.language=en -J-Duser.country=US -nowarn -encoding UTF-8 \
    -classpath "$PLAT" -source 1.8 -target 1.8 \
    -d $OUT/classes @$OUT/sources.txt > $OUT/javac.log 2>&1 || JAVAC_RC=$?
grep -av 'bootstrap class path\|source value 8\|target value 8\|deprecat' $OUT/javac.log || true
if [ $JAVAC_RC -ne 0 ]; then echo "!! 编译失败（javac 退出码 $JAVAC_RC，完整输出 $OUT/javac.log）"; exit 1; fi
if grep -aq 'error:' $OUT/javac.log; then echo "!! javac 报了 error 但退出码为 0，拒绝出包"; exit 1; fi
[ -f $OUT/classes/com/desk/monitorx/MainActivity.class ] || { echo "!! 编译失败"; exit 1; }
SRC_N=$(wc -l < $OUT/sources.txt)
CLS_N=$(find $OUT/classes -name '*.class' | wc -l)
echo "  $SRC_N 个源文件 → $CLS_N 个 class"

echo "[4/6] jar + d8"
"$JAR" --create --file $OUT/classes.jar -C $OUT/classes .
"$BT/d8.bat" --release --lib "$PLAT" --min-api 23 --output $OUT/dex $OUT/classes.jar

echo "[5/6] aapt add + zipalign"
( cd $OUT/dex && "$BT/aapt" add ../base.apk classes.dex > /dev/null )
# 宠物动作精灵图：只打运行时需要的 sheet/（API 23 直接解码 PNG），不打原始 WebP 源素材
if [ -d assets/pet/sheet ]; then
  mkdir -p $OUT/dex/assets/pet/sheet
  cp assets/pet/sheet/*.png $OUT/dex/assets/pet/sheet/
  ( cd $OUT/dex && "$BT/aapt" add ../base.apk assets/pet/sheet/*.png > /dev/null )
fi
# 真 3D 宠物 GLB 资产（OpenGL ES 2.0 运行时直接读取，零原生库）
mkdir -p $OUT/dex/assets/pet/glb
cp assets/pet/glb/*.glb $OUT/dex/assets/pet/glb/
( cd $OUT/dex && "$BT/aapt" add ../base.apk assets/pet/glb/*.glb > /dev/null )
mv $OUT/base.apk $OUT/unsigned.apk
"$BT/zipalign.exe" -f 4 $OUT/unsigned.apk $OUT/aligned.apk

echo "[6/6] sign"
MODE="${1:-release}"
if [ "$MODE" = "debug" ]; then
    KS=$OUT/debug.keystore; KSPASS=android; ALIAS=androiddebugkey
    [ -f "$KS" ] || "$KEYTOOL" -genkeypair -keystore "$KS" -storepass android -keypass android \
        -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" \
        -keyalg RSA -keysize 2048 -validity 10000 > /dev/null 2>&1
else
    # 注意：keystore 必须放在 build/ 之外 —— 上面的 rm -rf $OUT 会清空 build/，
    # 若 keystore 在里面，每次构建都重新生成签名，导致覆盖安装报
    # INSTALL_FAILED_UPDATE_INCOMPATIBLE。请把 monitorx.keystore 异地备份。
    KS=monitorx.keystore; KSPASS=monitorx2024; ALIAS=monitorx
    if [ ! -f "$KS" ]; then
        echo "  首次构建：生成正式签名。请把 monitorx.keystore 与口令 $KSPASS 异地备份 —— 丢了无法原地升级。"
        "$KEYTOOL" -genkeypair -keystore "$KS" -storepass "$KSPASS" -keypass "$KSPASS" \
            -alias "$ALIAS" -dname "CN=MonitorX, O=MonitorX, C=CN" \
            -keyalg RSA -keysize 2048 -validity 10950 > /dev/null 2>&1
    fi
fi
"$BT/apksigner.bat" sign --ks "$KS" --ks-pass "pass:$KSPASS" --ks-key-alias "$ALIAS" \
    --out MonitorX.apk $OUT/aligned.apk
"$BT/apksigner.bat" verify MonitorX.apk && echo "签名校验通过"
ls -l MonitorX.apk
echo "APK OK"
