#!/bin/bash
set -e
export JAVA_HOME=$HOME/workspace/decompile_AutoLinker/tools/jdk
export PATH=$JAVA_HOME/bin:$PATH
ROOT=$HOME/workspace/lightbrowser/android-app
SDK=$HOME/workspace/konix_launcher/sdk
BT=$SDK/android-14
SRC=$ROOT/app/src/main
OUT=$ROOT/build_out
rm -rf $OUT; mkdir -p $OUT/gen $OUT/rclasses $OUT/dex
$BT/aapt2 compile --dir $SRC/res -o $OUT/compiled.zip
$BT/aapt2 link -o $OUT/unsigned.apk -I $SDK/android.jar --manifest $SRC/AndroidManifest.xml $OUT/compiled.zip --java $OUT/gen
javac --release 8 -cp $SDK/android.jar -d $OUT/rclasses $(find $OUT/gen -name "*.java")
$JAVA_HOME/bin/jar cf $OUT/r.jar -C $OUT/rclasses .
find $SRC/java -name "*.kt" > $OUT/sources.txt
$SDK/kotlinc/bin/kotlinc @$OUT/sources.txt -cp $SDK/android.jar:$OUT/rclasses -d $OUT/app.jar -include-runtime
# v1.3: full R8 (shrink + dex in one pass) instead of plain D8.
# App classes are kept by name (the manifest and reflection-free code reference
# them); the win is shrinking the bundled Kotlin runtime to what is used.
cat > $OUT/rules.pro <<'EOF'
-keep class com.konix.lightbrowser.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-dontwarn org.jetbrains.annotations.**
-dontwarn kotlin.**
-dontwarn javax.annotation.**
-dontwarn sun.misc.**
EOF
# NO-R8 variant (v1.7.5, Achour's request): plain D8 dexing, no shrinking.
# The full Kotlin runtime stays in, so the APK is ~3x bigger; D8 may emit
# multidex (classes.dex, classes2.dex, ...) — the zip step below takes all.
$BT/d8 --release --min-api 26 --lib $SDK/android.jar --output $OUT/dex $OUT/app.jar $OUT/r.jar
cd $OUT && cp unsigned.apk withdex.apk && zip -q withdex.apk -j dex/*.dex
$BT/zipalign -f 4 withdex.apk aligned.apk
# Signing keystore (dedicated to LightBrowser, not the KoniX-Auto key)
KS=$ROOT/lightbrowser.jks
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias lightbrowser -keyalg RSA -keysize 2048 -validity 10000 -storepass lightbrowser -keypass lightbrowser -dname "CN=KoniX LightBrowser, O=Achour" >/dev/null 2>&1
fi
$BT/apksigner sign --ks "$KS" --ks-pass pass:lightbrowser --key-pass pass:lightbrowser --out $ROOT/KoniX_LightBrowser.apk aligned.apk
echo BUILD_OK
ls -l $ROOT/KoniX_LightBrowser.apk
sha256sum $ROOT/KoniX_LightBrowser.apk
