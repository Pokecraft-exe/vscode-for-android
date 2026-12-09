#!/usr/bin/env bash
#---------------------------------------------------------------------------------------------
#  Copyright (c) Microsoft Corporation. All rights reserved.
#  Licensed under the MIT License. See License.txt in the project root for license information.
#---------------------------------------------------------------------------------------------
#
# Builds the APK without Gradle or Android Studio: directly on the tablet in
# Termux, or on a PC that has the Android build-tools.
#
#   ./android/scripts/build-apk.sh [--arch arm64|x64] [--debug] [--bootstrap <zip>] [--termux-module]
#
# --termux-module makes VS Code a Termux plugin (like Termux:API): it shares the Android user
# of Termux (sharedUserId com.termux) and is signed with the key of the Termux builds of
# GitHub, so that it uses Termux directly (terminal, git, ~/.vsworkspaces), without SSH and
# without Termux running. Only for the Termux of GitHub (the F-Droid one has another key).
#
# aapt2 (resources + manifest) -> javac -> d8 (dex) -> zip (dex + bootstrap stored
# uncompressed) -> zipalign -> apksigner.
#
# Environment:
#   ANDROID_JAR                  android.jar of API 34 (otherwise taken from $ANDROID_HOME
#                                or downloaded once from dl.google.com)
#   ACCEPT_ANDROID_SDK_LICENSE=1 don't ask before downloading android.jar
#   AAPT2 D8 APKSIGNER ZIPALIGN JAVAC   tool commands
#   KEYSTORE                     signing keystore when android/keystore.properties does not
#                                exist (default ~/.android/debug.keystore, the Gradle debug
#                                key: created on first run, keep it to update the app)

set -euo pipefail
# shellcheck source=common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/common.sh"

API=34
ARCH=""
DEBUG=false
TERMUX_MODULE=0
BOOTSTRAP=""
while [ $# -gt 0 ]; do
	case "$1" in
		--arch) ARCH="$2"; shift 2 ;;
		--arch=*) ARCH="${1#*=}"; shift ;;
		--debug) DEBUG=true; shift ;;
		--termux-module) TERMUX_MODULE=1; shift ;;
		--bootstrap) BOOTSTRAP="$2"; shift 2 ;;
		-h|--help) sed -n '7,24p' "$0"; exit 0 ;;
		*) die "Unknown argument: $1" ;;
	esac
done
if [ -z "$ARCH" ]; then
	if [ "$IS_TERMUX" = 1 ]; then ARCH="$HOST_ARCH"; else ARCH=arm64; fi
fi
case "$ARCH" in
	arm64) ABI=arm64-v8a ;;
	x64) ABI=x86_64 ;;
	*) die "Unsupported architecture: $ARCH" ;;
esac
BOOTSTRAP="${BOOTSTRAP:-$BUILD_DIR/bootstrap-$ARCH.zip}"
[ -f "$BOOTSTRAP" ] || die "$BOOTSTRAP not found: run ./android/build.sh --arch $ARCH prefix modules server bootstrap"
[ -f "$BOOTSTRAP.version" ] || die "$BOOTSTRAP.version not found: run ./android/build.sh bootstrap"

APP_ID="$(prop applicationId)"
NAMESPACE=io.vsdroid
MIN_SDK="$(prop minSdk)"
TARGET_SDK=34
# Node.js and ripgrep, as lib*.so (see scripts/make-bootstrap.mjs)
JNI_DIR="$BUILD_DIR/jniLibs-$ARCH"
[ -f "$JNI_DIR/$ABI/libnode.so" ] || die "$JNI_DIR/$ABI/libnode.so not found: run ./android/build.sh bootstrap"
[ "${#APP_ID}" = 10 ] || die "applicationId '$APP_ID' must have exactly 10 characters (like com.termux)"

VSCODE_VERSION="$(sed -n 's/^[[:space:]]*"version":[[:space:]]*"\([^"]*\)".*/\1/p' "$ROOT/package.json" | head -n1)"
IFS=.- read -r V_MAJOR V_MINOR V_PATCH _ <<< "$VSCODE_VERSION.0.0"
VERSION_CODE=$(( V_MAJOR * 1000000 + V_MINOR * 1000 + V_PATCH ))
VERSION_NAME="$VSCODE_VERSION-$ARCH"

SRC="$ANDROID_DIR/app/src/main"
OUT="$BUILD_DIR/apk-$ARCH"
APK_NAME="VSCode-$VERSION_NAME.apk"
[ "$DEBUG" = true ] && APK_NAME="VSCode-$VERSION_NAME-debug.apk"
[ "$TERMUX_MODULE" = 1 ] && APK_NAME="${APK_NAME%.apk}-termux.apk"

# ---------------------------------------------------------------------------------------------
# 1. Tools
# ---------------------------------------------------------------------------------------------
add_build_tools_to_path
JAVAC=${JAVAC:-javac}
AAPT2=${AAPT2:-aapt2}
D8=${D8:-d8}
APKSIGNER=${APKSIGNER:-apksigner}
ZIPALIGN=${ZIPALIGN:-zipalign}
[ "$JAVAC" = javac ] && ensure_cmd javac
[ "$AAPT2" = aapt2 ] && ensure_cmd aapt2
[ "$D8" = d8 ] && ensure_cmd d8
[ "$APKSIGNER" = apksigner ] && ensure_cmd apksigner
[ "$ZIPALIGN" = zipalign ] && ensure_cmd zipalign
ensure_cmds zip unzip keytool

# ---------------------------------------------------------------------------------------------
# 2. android.jar (framework API to compile and link against)
# ---------------------------------------------------------------------------------------------
mkdir -p "$BUILD_DIR"
if [ -z "${ANDROID_JAR:-}" ]; then
	if [ -f "${ANDROID_HOME:-/nonexistent}/platforms/android-$API/android.jar" ]; then
		ANDROID_JAR="$ANDROID_HOME/platforms/android-$API/android.jar"
	else
		ANDROID_JAR="$BUILD_DIR/android-$API.jar"
	fi
fi
if [ ! -f "$ANDROID_JAR" ]; then
	ensure_cmd curl
	echo
	echo "android.jar (Android SDK Platform $API) is needed to build the APK."
	echo "It is downloaded from dl.google.com and is covered by the"
	echo "Android Software Development Kit License Agreement:"
	echo "  https://developer.android.com/studio/terms"
	if [ "${ACCEPT_ANDROID_SDK_LICENSE:-0}" != 1 ]; then
		read -r -p "Do you accept that license and want to download it? [y/N] " answer
		case "$answer" in y|Y|yes|YES|o|O|oui|OUI) ;; *) die "android.jar is required (or set ANDROID_JAR)" ;; esac
	fi
	repo=https://dl.google.com/android/repository
	zipname=$(curl -fsSL "$repo/repository2-3.xml" |
		awk -v p="platforms;android-$API" \
			'index($0, "path=\"" p "\"") {f=1} f && /<url>/ {gsub(/.*<url>|<\/url>.*/, ""); print; exit}' || true)
	zipname=${zipname:-platform-34-ext7_r03.zip}
	log "Downloading $zipname..."
	curl -fL --retry 4 --progress-bar -o "$BUILD_DIR/platform.zip" "$repo/$zipname"
	unzip -p "$BUILD_DIR/platform.zip" '*/android.jar' > "$ANDROID_JAR.tmp"
	mv "$ANDROID_JAR.tmp" "$ANDROID_JAR"
	rm -f "$BUILD_DIR/platform.zip"
fi
[ -s "$ANDROID_JAR" ] || die "android.jar not found: $ANDROID_JAR"

# ---------------------------------------------------------------------------------------------
# 3. aapt2: resources + manifest -> base APK and R.java
# ---------------------------------------------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/assets"

log "aapt2 compile"
"$AAPT2" compile --dir "$SRC/res" -o "$OUT/resources.zip"

log "aapt2 link"
# Gradle takes the package name from build.gradle; aapt2 wants it in the manifest
MANIFEST_ATTRIBUTES="package=\"$NAMESPACE\" "
if [ "$TERMUX_MODULE" = 1 ]; then
	# Shares the Android user (files, permissions) of Termux, like the Termux plugins
	MANIFEST_ATTRIBUTES="$MANIFEST_ATTRIBUTES android:sharedUserId=\"com.termux\" android:sharedUserLabel=\"@string/termux_shared_user_label\" "
	log "Termux module: sharedUserId com.termux"
fi
sed "s|<manifest |<manifest $MANIFEST_ATTRIBUTES|" "$SRC/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"
# The small assets go through aapt2; the bootstrap is added uncompressed afterwards
cp "$SRC/assets/"* "$OUT/assets/"
# Developer tools of the page (Developer: Toggle Developer Tools): Eruda (MIT), from npm
ERUDA_VERSION=3.4.3
ERUDA_SHA256=1506a5304d408a8a89ca3ebf0663926c49606d20efccc88908360b2e0606bcdc
ERUDA_TGZ="$BUILD_DIR/eruda-$ERUDA_VERSION.tgz"
if [ ! -s "$ERUDA_TGZ" ] || ! echo "$ERUDA_SHA256  $ERUDA_TGZ" | sha256sum -c --status; then
	log "Downloading Eruda $ERUDA_VERSION"
	curl -fsSL -o "$ERUDA_TGZ.part" "https://registry.npmjs.org/eruda/-/eruda-$ERUDA_VERSION.tgz" \
		|| die "Could not download Eruda"
	echo "$ERUDA_SHA256  $ERUDA_TGZ.part" | sha256sum -c --status || die "Eruda: unexpected checksum"
	mv "$ERUDA_TGZ.part" "$ERUDA_TGZ"
fi
tar -xzOf "$ERUDA_TGZ" package/eruda.js > "$OUT/assets/eruda.js"
LINK_ARGS=()
[ "$DEBUG" = true ] && LINK_ARGS+=(--debug-mode)
"$AAPT2" link -o "$OUT/base.apk" \
	-I "$ANDROID_JAR" \
	--manifest "$OUT/AndroidManifest.xml" \
	--rename-manifest-package "$APP_ID" \
	--custom-package "$NAMESPACE" \
	--min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
	--version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
	--java "$OUT/gen" \
	-A "$OUT/assets" \
	--auto-add-overlay \
	"${LINK_ARGS[@]}" \
	"$OUT/resources.zip"

cat > "$OUT/gen/BuildConfig.java" <<EOF
package $NAMESPACE;

/** Generated by android/scripts/build-apk.sh. */
public final class BuildConfig {
	public static final boolean DEBUG = $DEBUG;
	public static final String APPLICATION_ID = "$APP_ID";
	public static final String BUILD_TYPE = "$([ "$DEBUG" = true ] && echo debug || echo release)";
	public static final int VERSION_CODE = $VERSION_CODE;
	public static final String VERSION_NAME = "$VERSION_NAME";
	public static final String VSCODE_ARCH = "$ARCH";
	public static final String VSCODE_ABI = "$ABI";
}
EOF

# ---------------------------------------------------------------------------------------------
# 4. javac + d8
# ---------------------------------------------------------------------------------------------
log "javac"
find "$SRC/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
if ! "$JAVAC" --release 8 -nowarn -Xlint:-options -encoding UTF-8 \
	-cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt" > "$OUT/javac.log" 2>&1; then
	grep -v -e '^Note:' -e 'UnsupportedAppUsage' -e '^Picked up' "$OUT/javac.log" >&2 || true
	die "javac failed"
fi

log "d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$D8" $([ "$DEBUG" = true ] && echo --debug || echo --release) --min-api "$MIN_SDK" --lib "$ANDROID_JAR" --output "$OUT/dex" @"$OUT/classes.txt"
[ -f "$OUT/dex/classes.dex" ] || die "d8 failed"

# ---------------------------------------------------------------------------------------------
# 5. Package, align, sign
# ---------------------------------------------------------------------------------------------
log "Packaging (bootstrap: $(du -h "$BOOTSTRAP" | cut -f1))"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
# Stored (-0): the app reads the bootstrap with openFd() and shows the progress
mkdir -p "$OUT/stage/assets"
ln -sf "$BOOTSTRAP" "$OUT/stage/assets/bootstrap.zip"
cp "$BOOTSTRAP.version" "$OUT/stage/assets/bootstrap.version"
(cd "$OUT/stage" && zip -q -0 "$OUT/unsigned.apk" assets/bootstrap.zip assets/bootstrap.version)
# The native executables, extracted to nativeLibraryDir on install (extractNativeLibs)
mkdir -p "$OUT/stage/lib"
cp -r "$JNI_DIR/$ABI" "$OUT/stage/lib/$ABI"
(cd "$OUT/stage" && zip -q -r "$OUT/unsigned.apk" "lib/$ABI")

log "zipalign"
"$ZIPALIGN" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
rm -f "$OUT/unsigned.apk"

SIGN_ARGS=()
if [ "$TERMUX_MODULE" = 1 ]; then
	# The key of the Termux builds of GitHub, public in the repository of Termux. Android only
	# lets apps share the user of Termux when they are signed with the same key.
	TERMUX_KEY="$BUILD_DIR/termux-testkey_untrusted.jks"
	TERMUX_KEY_SHA256=a2ba19f2417de94dd3bdfb6ceece070cdc5f9b492af09cd5900058e860b18c7d
	if [ ! -f "$TERMUX_KEY" ] || ! echo "$TERMUX_KEY_SHA256  $TERMUX_KEY" | sha256sum -c - >/dev/null 2>&1; then
		ensure_cmd curl
		log "Downloading the signing key of the Termux builds of GitHub..."
		curl -fsSL --retry 4 -o "$TERMUX_KEY.tmp" https://raw.githubusercontent.com/termux/termux-app/master/app/testkey_untrusted.jks
		echo "$TERMUX_KEY_SHA256  $TERMUX_KEY.tmp" | sha256sum -c - >/dev/null 2>&1 || die "Unexpected signing key of Termux (checksum)"
		mv "$TERMUX_KEY.tmp" "$TERMUX_KEY"
	fi
	SIGN_ARGS=(--ks "$TERMUX_KEY" --ks-pass pass:xrj45yWGLbsO7W0v --key-pass pass:xrj45yWGLbsO7W0v --ks-key-alias alias)
	log "Signing with the key of the Termux builds of GitHub"
elif [ -f "$ANDROID_DIR/keystore.properties" ]; then
	kprop() { grep -E "^$1=" "$ANDROID_DIR/keystore.properties" | head -n1 | cut -d= -f2-; }
	store="$(kprop storeFile)"
	case "$store" in /*) ;; *) store="$ANDROID_DIR/$store" ;; esac
	SIGN_ARGS=(--ks "$store" --ks-pass "pass:$(kprop storePassword)" --key-pass "pass:$(kprop keyPassword)" --ks-key-alias "$(kprop keyAlias)")
	log "Signing with $store"
else
	KEYSTORE=${KEYSTORE:-$HOME/.android/debug.keystore}
	if [ ! -f "$KEYSTORE" ]; then
		log "Creating the debug keystore $KEYSTORE (keep it to install updates)"
		mkdir -p "$(dirname "$KEYSTORE")"
		keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
			-alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
			-dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
	fi
	SIGN_ARGS=(--ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey)
	log "Signing with the debug key $KEYSTORE"
fi

mkdir -p "$BUILD_DIR/out"
"$APKSIGNER" sign "${SIGN_ARGS[@]}" --out "$BUILD_DIR/out/$APK_NAME" "$OUT/aligned.apk"
"$APKSIGNER" verify "$BUILD_DIR/out/$APK_NAME"
rm -f "$OUT/aligned.apk" "$BUILD_DIR/out/$APK_NAME.idsig"

log "APK: $BUILD_DIR/out/$APK_NAME ($(du -h "$BUILD_DIR/out/$APK_NAME" | cut -f1))"
if [ "$TERMUX_MODULE" = 1 ]; then
	echo "Termux module: needs the Termux of GitHub. Uninstall a VS Code installed without --termux-module"
	echo "first: Android doesn't let an installed app join the user of Termux (your projects in"
	echo "Termux's ~/.vsworkspaces are kept, the private data of the app is not)."
fi
if [ "$IS_TERMUX" = 1 ]; then
	if [ -d "$HOME/storage/downloads" ]; then
		cp "$BUILD_DIR/out/$APK_NAME" "$HOME/storage/downloads/"
		echo "Copied to Downloads: install it from your file manager (allow \"install unknown apps\"),"
	else
		echo "Run 'termux-setup-storage' to let this script copy the APK to Downloads,"
	fi
	echo "or run: termux-open $BUILD_DIR/out/$APK_NAME"
else
	echo "Install it with: adb install -r $BUILD_DIR/out/$APK_NAME"
fi
