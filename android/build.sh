#!/usr/bin/env bash
#---------------------------------------------------------------------------------------------
#  Copyright (c) Microsoft Corporation. All rights reserved.
#  Licensed under the MIT License. See License.txt in the project root for license information.
#---------------------------------------------------------------------------------------------
#
# Builds the VS Code Android app (APK for tablets).
#
# Works on a PC (Linux, macOS, WSL2) and on Android in Termux. See android/README.md.
#
#   ./android/build.sh [options] <step>...
#
# Steps (in order; "all" runs them all):
#   sdk        PC: installs the Android SDK (build-tools, platform, NDK) in $ANDROID_HOME
#              Termux: installs the build packages (JDK, aapt2, d8, apksigner, clang...)
#   deps       Installs the dependencies of the repository (pnpm install)
#   prefix     Downloads Node.js, bash, git... (Termux packages) for the app's prefix
#   modules    Builds the native modules of the server (node-pty, spdlog...) for Android
#   server     Builds the VS Code server with the web client (reh-web) for Android, in
#              three phases that can also be run alone: server-extensions (built-in
#              extensions), server-bundle (esbuild) and server-package
#   bootstrap  Packs the prefix and the server into the archive that the app installs
#   apk        Builds the APK without Gradle (aapt2, javac, d8, apksigner: see
#              scripts/build-apk.sh), or with Gradle with --gradle
#   all        sdk deps prefix modules server bootstrap apk
#
# Options:
#   --arch <arm64|x64>   Target architecture (default: arm64, or the device's in Termux)
#   --debug              Builds a debug APK (default: release, signed with the debug key
#                        unless android/keystore.properties exists)
#   --no-minify          Builds a non-minified server (faster, bigger)
#   --gradle             Builds the APK with Gradle instead of scripts/build-apk.sh
#   --termux-module      Builds VS Code as a Termux plugin (sharedUserId com.termux, signed with
#                        the key of the Termux builds of GitHub): it uses Termux directly.
#                        Default when building in the Termux of GitHub; --no-termux-module to
#                        turn it off
#
# Environment:
#   ANDROID_HOME              Android SDK (default: ~/Android/Sdk, or ~/android-sdk in Termux)
#   ANDROID_NDK_HOME          Android NDK (PC only; default: the NDK installed by the "sdk" step)
#   VSDROID_EXTRA_PACKAGES    More Termux packages for the prefix (e.g. "python clang make")
#   ACCEPT_ANDROID_SDK_LICENSE=1  Accepts the Android SDK license without asking
#   VSDROID_NODE_MEMORY       Heap limit in MB of the Node.js processes of the server build (6144)
#   GITHUB_TOKEN              GitHub token for the 'server' step, which downloads the built-in
#                             extensions (js-debug...) with the GitHub API (60 requests/hour
#                             without a token)
#
# In Termux, the missing tools are installed with pkg automatically.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/common.sh
. "$SCRIPT_DIR/scripts/common.sh"

ARCH=""
BUILD_TYPE=release
MINIFY=1
USE_GRADLE=0
TERMUX_MODULE=auto
STEPS=()
while [ $# -gt 0 ]; do
	case "$1" in
		--arch) ARCH="$2"; shift 2 ;;
		--arch=*) ARCH="${1#*=}"; shift ;;
		--debug) BUILD_TYPE=debug; shift ;;
		--no-minify) MINIFY=0; shift ;;
		--gradle) USE_GRADLE=1; shift ;;
		--termux-module) TERMUX_MODULE=1; shift ;;
		--no-termux-module) TERMUX_MODULE=0; shift ;;
		-h|--help) sed -n '7,44p' "$0"; exit 0 ;;
		all) STEPS+=(sdk deps prefix modules server bootstrap apk); shift ;;
		sdk|deps|prefix|modules|server|server-extensions|server-bundle|server-package|bootstrap|apk) STEPS+=("$1"); shift ;;
		*) die "Unknown argument: $1 (see --help)" ;;
	esac
done
[ ${#STEPS[@]} -gt 0 ] || { sed -n '7,44p' "$0"; exit 1; }

if [ -z "$ARCH" ]; then
	if [ "$IS_TERMUX" = 1 ]; then ARCH="$HOST_ARCH"; else ARCH=arm64; fi
fi
case "$ARCH" in
	arm64) ABI=arm64-v8a; NDK_TRIPLE=aarch64-linux-android ;;
	x64) ABI=x86_64; NDK_TRIPLE=x86_64-linux-android ;;
	*) die "Unsupported architecture: $ARCH (arm64 or x64)" ;;
esac

APP_ID="$(prop applicationId)"
MIN_SDK="$(prop minSdk)"
PREFIX_DIR="$BUILD_DIR/prefix-$ARCH"
SERVER_DIR="$(dirname "$ROOT")/vscode-reh-web-android-$ARCH"
BOOTSTRAP_ZIP="$BUILD_DIR/bootstrap-$ARCH.zip"

if [ "$IS_TERMUX" = 1 ]; then
	export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
else
	export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
fi
export ANDROID_SDK_ROOT="$ANDROID_HOME"

NDK_VERSION="27.2.12479018"
SDK_PLATFORM="android-34"
SDK_BUILD_TOOLS="34.0.0"

log "Host: $([ "$IS_TERMUX" = 1 ] && echo "Termux ($HOST_ARCH)" || echo "$(uname -s) ($HOST_ARCH)"), target: android-$ARCH ($ABI), steps: ${STEPS[*]}"
mkdir -p "$BUILD_DIR"

add_build_tools_to_path

# pnpm, in the version pinned by package.json. build/npm/postinstall.ts runs the nested
# installs with the pnpm of PATH, so it must be installed (not only run with npx).
ensure_pnpm() {
	local version
	version="$(node -p "require('$ROOT/package.json').packageManager.split('@')[1].split('+')[0]")"
	local dir="$BUILD_DIR/tools"
	case ":$PATH:" in
		*":$dir/node_modules/.bin:"*) ;;
		*) export PATH="$dir/node_modules/.bin:$PATH" ;;
	esac
	hash -r
	# pnpm, and node-gyp for the install scripts of native modules (pnpm does not provide
	# it). Installed together, in one package.json: an install with --no-save would remove
	# the package that the other one installed.
	if [ "$(pnpm --version 2>/dev/null)" != "$version" ] || ! command -v node-gyp >/dev/null 2>&1; then
		log "Installing pnpm $version and node-gyp in $dir..."
		mkdir -p "$dir"
		[ -f "$dir/package.json" ] || echo '{ "name": "vsdroid-tools", "private": true }' > "$dir/package.json"
		env -u npm_config_package_import_method npm install --prefix "$dir" --no-audit --no-fund \
			"pnpm@$version" node-gyp@11 >/dev/null 2>&1 || die "Could not install pnpm $version and node-gyp"
		hash -r
	fi
	[ "$(pnpm --version 2>/dev/null)" = "$version" ] || die "Could not install pnpm $version (found: $(command -v pnpm || echo none))"
}

pnpm_cmd() {
	ensure_pnpm
	if [ "$IS_TERMUX" = 1 ] && [ "${1:-}" = install ]; then
		# No hard links on Android (see scripts/common.sh)
		shift
		set -- install --package-import-method=copy "$@"
	fi
	pnpm "$@"
}

# --- sdk ---------------------------------------------------------------------------------

step_sdk() {
	if [ "$IS_TERMUX" = 1 ]; then
		# Everything comes from Termux packages (the SDK tools are x86 binaries);
		# android.jar is downloaded by scripts/build-apk.sh
		ensure_cmds node git curl tar xz zip unzip python3 make clang clang++ llvm-ar pkg-config \
			java javac keytool aapt2 d8 apksigner zipalign
		[ "$USE_GRADLE" = 1 ] && ensure_cmd gradle
		[ -d "$HOME/storage" ] || warn "Run termux-setup-storage to get the APK copied to Downloads."
		return 0
	fi
	ensure_cmds java curl unzip
	local cmdline="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
	if [ ! -x "$cmdline" ]; then
		log "Installing the Android command line tools in $ANDROID_HOME..."
		local os=linux
		[ "$(uname -s)" = Darwin ] && os=mac
		local url="https://dl.google.com/android/repository/commandlinetools-$os-13114758_latest.zip"
		local tmp; tmp="$(mktemp -d)"
		curl -fL --retry 4 -o "$tmp/cmdline-tools.zip" "$url"
		mkdir -p "$ANDROID_HOME/cmdline-tools"
		unzip -q "$tmp/cmdline-tools.zip" -d "$tmp"
		rm -rf "$ANDROID_HOME/cmdline-tools/latest"
		mv "$tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
		rm -rf "$tmp"
	fi
	local packages=("platform-tools" "platforms;$SDK_PLATFORM" "build-tools;$SDK_BUILD_TOOLS" "ndk;$NDK_VERSION")
	log "Installing ${packages[*]}..."
	if [ "${ACCEPT_ANDROID_SDK_LICENSE:-0}" = 1 ]; then
		yes | "$cmdline" --sdk_root="$ANDROID_HOME" --licenses >/dev/null || true
	else
		"$cmdline" --sdk_root="$ANDROID_HOME" --licenses
	fi
	"$cmdline" --sdk_root="$ANDROID_HOME" "${packages[@]}"
	add_build_tools_to_path
}

# --- deps --------------------------------------------------------------------------------

step_deps() {
	ensure_cmds node git python3 make
	# kerberos (a native module of remote/) needs the Kerberos headers
	[ "$IS_TERMUX" = 1 ] && ensure_cmds clang clang++ pkg-config krb5-config
	cd "$ROOT"
	if [ "$IS_TERMUX" = 1 ]; then
		# The desktop (Electron) native modules can't be built in Termux and are not
		# needed for the server: skip the scripts of the root, including its postinstall.
		export ELECTRON_SKIP_BINARY_DOWNLOAD=1 PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1 PUPPETEER_SKIP_DOWNLOAD=1
		export VSCODE_SEQUENTIAL_NATIVE_INSTALLS=1
		pnpm_cmd install --ignore-scripts
		ensure_pnpm
		# The other install roots, like build/npm/postinstall.ts does (see separateRoots in
		# build/npm/dirs.ts), but without their install scripts: they download binaries that
		# don't exist for Android (@vscode/vsce-sign...) or build native modules for Termux,
		# which the server doesn't use (the 'modules' step builds them for Android).
		# pnpm only honors --ignore-scripts on the command line here, not as a variable.
		local dir
		for dir in build remote; do
			log "Installing the dependencies of $dir/..."
			(cd "$dir" && pnpm_cmd install --ignore-scripts)
		done
		# Native build tools without an android package (TypeScript 7)
		node "$SCRIPT_DIR/scripts/termux-shims.mjs" "$ROOT" "$HOST_ARCH"
		# Generates files that the build of the Copilot extension needs (tokenizers, wasm)
		log "Running the postinstall script of the Copilot extension..."
		(cd extensions/copilot && pnpm run postinstall) || warn "The postinstall script of extensions/copilot failed"
	else
		ensure_pnpm
		pnpm_cmd install
	fi
}

# --- prefix ------------------------------------------------------------------------------

step_prefix() {
	ensure_cmds node tar xz
	local packages; packages="$(prop packages) ${VSDROID_EXTRA_PACKAGES:-}"
	node "$SCRIPT_DIR/scripts/fetch-termux-packages.mjs" \
		--arch "$ARCH" \
		--out "$PREFIX_DIR" \
		--cache "$BUILD_DIR/termux-cache-$ARCH" \
		--app-id "$APP_ID" \
		--repo "$(prop termuxRepo)" \
		--node-package "$(prop nodePackage)" \
		--packages "$packages"
}

# --- modules -----------------------------------------------------------------------------

node_target_version() {
	[ -f "$PREFIX_DIR/node-version.txt" ] || die "Run the 'prefix' step first."
	tr -d '[:space:]' < "$PREFIX_DIR/node-version.txt"
}

remote_modules_cache() { echo "$BUILD_DIR/remote-node_modules-$ARCH"; }

remote_modules_stamp() {
	{ cat "$ROOT/remote/pnpm-lock.yaml"; node_target_version; echo "$ARCH"; } | node -e "
		const h = require('crypto').createHash('sha256');
		process.stdin.on('data', d => h.update(d)).on('end', () => console.log(h.digest('hex')));"
}

# remote/node_modules/.vsdroid-android marks an install for Android (complete when
# .vsdroid-stamp exists too). Moves remote/node_modules (built for the host) aside,
# and puts the Android one in place.
swap_in_android_modules() {
	if [ -d "$ROOT/remote/node_modules" ] && [ ! -e "$ROOT/remote/node_modules/.vsdroid-android" ]; then
		rm -rf "$ROOT/remote/.node_modules.host"
		mv "$ROOT/remote/node_modules" "$ROOT/remote/.node_modules.host"
	fi
	if [ -d "$(remote_modules_cache)" ]; then
		rm -rf "$ROOT/remote/node_modules"
		mv "$(remote_modules_cache)" "$ROOT/remote/node_modules"
	fi
}

swap_out_android_modules() {
	if [ -e "$ROOT/remote/node_modules/.vsdroid-android" ]; then
		rm -rf "$(remote_modules_cache)"
		mv "$ROOT/remote/node_modules" "$(remote_modules_cache)"
	fi
	if [ -d "$ROOT/remote/.node_modules.host" ]; then
		rm -rf "$ROOT/remote/node_modules"
		mv "$ROOT/remote/.node_modules.host" "$ROOT/remote/node_modules"
	fi
}

node_headers() {
	local version="$1"
	local dir="$BUILD_DIR/node-headers/node-v$version"
	if [ ! -f "$dir/include/node/node.h" ]; then
		log "Downloading the Node.js $version headers..." >&2
		mkdir -p "$BUILD_DIR/node-headers"
		curl -fL --retry 4 "https://nodejs.org/dist/v$version/node-v$version-headers.tar.gz" | tar -xz -C "$BUILD_DIR/node-headers"
	fi
	echo "$dir"
}

node_gyp() {
	if command -v node-gyp >/dev/null 2>&1; then
		node-gyp "$@"
	elif [ -f "$ROOT/node_modules/node-gyp/bin/node-gyp.js" ]; then
		node "$ROOT/node_modules/node-gyp/bin/node-gyp.js" "$@"
	else
		npx --yes node-gyp@11 "$@"
	fi
}

step_modules() {
	ensure_pnpm
	local version; version="$(node_target_version)"
	local stamp; stamp="$(remote_modules_stamp)"
	local headers; headers="$(node_headers "$version")"

	trap swap_out_android_modules EXIT
	swap_in_android_modules
	if [ -f "$ROOT/remote/node_modules/.vsdroid-stamp" ] && [ "$(cat "$ROOT/remote/node_modules/.vsdroid-stamp")" = "$stamp" ]; then
		log "The native modules for android-$ARCH are up to date."
		swap_out_android_modules
		trap - EXIT
		return
	fi

	log "Installing the server dependencies for android-$ARCH..."
	rm -rf "$ROOT/remote/node_modules"
	(cd "$ROOT/remote" && pnpm_cmd install --frozen-lockfile --ignore-scripts --os android --cpu "$ARCH")
	touch "$ROOT/remote/node_modules/.vsdroid-android"

	# Toolchain: the NDK on a PC, clang in Termux
	local -a env_vars
	# Node.js' common.gypi needs android_ndk_path with OS=android (only for an include path)
	local ndk_path
	ensure_cmds node python3 make curl
	if [ "$IS_TERMUX" = 1 ]; then
		ensure_cmds clang clang++ llvm-ar
		# 16 KB page alignment (Android 15+ devices with 16 KB pages)
		env_vars=(CC=clang CXX=clang++ LINK=clang++ AR=llvm-ar "LDFLAGS=${LDFLAGS:-} -Wl,-z,max-page-size=16384")
		ndk_path="${PREFIX:-/data/data/com.termux/files/usr}"
	else
		local ndk="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/$NDK_VERSION}"
		[ -d "$ndk" ] || die "Android NDK not found in $ndk. Run the 'sdk' step or set ANDROID_NDK_HOME."
		local host_tag=linux-x86_64
		[ "$(uname -s)" = Darwin ] && host_tag=darwin-x86_64
		local bin="$ndk/toolchains/llvm/prebuilt/$host_tag/bin"
		ndk_path="$ndk"
		env_vars=(
			"CC=$bin/$NDK_TRIPLE$MIN_SDK-clang"
			"CXX=$bin/$NDK_TRIPLE$MIN_SDK-clang++"
			"LINK=$bin/$NDK_TRIPLE$MIN_SDK-clang++"
			"AR=$bin/llvm-ar"
			"RANLIB=$bin/llvm-ranlib"
			"STRIP=$bin/llvm-strip"
			"CC_host=cc" "CXX_host=c++" "LINK_host=c++" "AR_host=ar"
			# 16 KB page alignment (Android 15+ devices with 16 KB pages)
			"LDFLAGS=${LDFLAGS:-} -Wl,-z,max-page-size=16384"
		)
	fi

	# The native modules that the server can't work without
	local required=" node-pty @vscode/spdlog @parcel/watcher "
	local failed=()
	local jobs; jobs="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"
	local gyp
	while IFS= read -r gyp; do
		# Only the packages themselves: .pnpm/<id>/node_modules/[@scope/]<name>/binding.gyp
		[[ "$gyp" =~ /\.pnpm/[^/]+/node_modules/(@[^/]+/)?[^/]+/binding\.gyp$ ]] || continue
		local dir; dir="$(dirname "$gyp")"
		local name; name="$(node -p "require(process.argv[1]).name" "$dir/package.json")"
		case "$name" in
			@vscode/windows-*|windows-*|cpu-features|koffi) continue ;;
		esac
		log "Building $name for android-$ARCH..."
		if (
			cd "$dir"
			export "${env_vars[@]}"
			export GYP_DEFINES="OS=android android_ndk_path=$ndk_path" npm_config_nodedir="$headers" npm_config_arch="$ARCH" npm_config_target_arch="$ARCH"
			node_gyp rebuild --release --arch="$ARCH" --nodedir="$headers" -j "$jobs"
		); then
			if [ "$IS_TERMUX" = 0 ]; then
				find "$dir/build/Release" -maxdepth 1 -name '*.node' -exec "$bin/llvm-strip" --strip-unneeded {} \; 2>/dev/null || true
			fi
		else
			if [[ "$required" == *" $name "* ]]; then
				die "Failed to build $name for android-$ARCH."
			fi
			warn "Failed to build the optional module $name: the features that use it won't be available."
			rm -rf "$dir/build"
			failed+=("$name")
		fi
	done < <(find "$ROOT/remote/node_modules/.pnpm" -mindepth 4 -maxdepth 5 -name binding.gyp 2>/dev/null | sort)

	echo "$stamp" > "$ROOT/remote/node_modules/.vsdroid-stamp"
	[ ${#failed[@]} -eq 0 ] || warn "Optional modules not built: ${failed[*]}"
	swap_out_android_modules
	trap - EXIT
}

# --- server ------------------------------------------------------------------------------

# Runs a gulp task of the server build with the Android native modules in remote/
run_server_gulp() {
	[ -d "$(remote_modules_cache)" ] || die "The native modules for android-$ARCH are missing ($(remote_modules_cache)). Run: make redo-modules (or ./build.sh modules)"
	cd "$ROOT"
	if [ "$IS_TERMUX" = 1 ]; then
		# Native build tools without an android package (TypeScript 7)
		node "$SCRIPT_DIR/scripts/termux-shims.mjs" "$ROOT" "$HOST_ARCH"
	fi
	# Every Node.js process of the build (esbuild bundles, compilers...) gets this heap
	# limit, not only gulp: Node.js' default is about 1 GB on a tablet
	export NODE_OPTIONS="${NODE_OPTIONS:-} --max-old-space-size=${VSDROID_NODE_MEMORY:-6144}"
	# The names of the Android app in the web client too (build/next/index.ts)
	export VSCODE_PRODUCT_OVERRIDES="$SCRIPT_DIR/product.android.json"
	trap swap_out_android_modules EXIT
	swap_in_android_modules
	log "Running gulp $1 (heap limit ${VSDROID_NODE_MEMORY:-6144} MB, VSDROID_NODE_MEMORY to change it)..."
	pnpm_cmd run gulp "$1"
	swap_out_android_modules
	trap - EXIT
}

server_task_prefix() { echo "vscode-reh-web-android-$ARCH"; }
server_min_suffix() { [ "$MINIFY" = 1 ] && echo "-min" || true; }

# The server build in three phases, which can be run (and rerun) separately
step_server-extensions() {
	run_server_gulp "$(server_task_prefix)-extensions"
}

step_server-bundle() {
	run_server_gulp "$(server_task_prefix)$(server_min_suffix)-bundle"
}

step_server-package() {
	run_server_gulp "$(server_task_prefix)$(server_min_suffix)-ci"
	[ -f "$SERVER_DIR/out/server-main.js" ] || die "The server build did not produce $SERVER_DIR/out/server-main.js"
	log "Server ready in $SERVER_DIR"
}

step_server() {
	step_server-extensions
	step_server-bundle
	step_server-package
}

# --- bootstrap ---------------------------------------------------------------------------

step_bootstrap() {
	[ -d "$PREFIX_DIR/usr" ] || die "Run the 'prefix' step first."
	[ -f "$SERVER_DIR/out/server-main.js" ] || die "Run the 'server' step first."
	# Executables that the app runs from its APK (nativeLibraryDir), because Android 10+
	# forbids executing files of the app's data directory: Node.js (the server, which
	# restarts itself with process.execPath) and ripgrep (static, so the system linker
	# can't run it). termux-exec runs the other programs with the system linker.
	local rg="usr/opt/vscode-server/node_modules/@vscode/ripgrep-universal/bin/linux-$ARCH/rg"
	node "$SCRIPT_DIR/scripts/make-bootstrap.mjs" \
		--prefix "$PREFIX_DIR/usr" \
		--server "$SERVER_DIR" \
		--out "$BOOTSTRAP_ZIP" \
		--jni-dir "$BUILD_DIR/jniLibs-$ARCH/$ABI" \
		--native "usr/bin/node=libnode.so $rg=librg.so"
	# The git of VS Code (a script, executable from the APK: see android/runtime/termux-git.sh)
	sed "s|@@FILES@@|/data/data/$APP_ID/files|" "$SCRIPT_DIR/runtime/termux-git.sh" \
		> "$BUILD_DIR/jniLibs-$ARCH/$ABI/libtermuxgit.so"
	chmod 755 "$BUILD_DIR/jniLibs-$ARCH/$ABI/libtermuxgit.so"
	# The clangd of VS Code (C/C++ completion, see android/runtime/termux-clangd.sh)
	cp "$SCRIPT_DIR/runtime/termux-clangd.sh" "$BUILD_DIR/jniLibs-$ARCH/$ABI/libtermuxclangd.so"
	chmod 755 "$BUILD_DIR/jniLibs-$ARCH/$ABI/libtermuxclangd.so"
}

# --- apk ---------------------------------------------------------------------------------

step_apk() {
	[ -f "$BOOTSTRAP_ZIP" ] || die "Run the 'bootstrap' step first."
	if [ "$USE_GRADLE" = 0 ]; then
		local -a args=(--arch "$ARCH" --bootstrap "$BOOTSTRAP_ZIP")
		[ "$BUILD_TYPE" = debug ] && args+=(--debug)
		local module="$TERMUX_MODULE"
		if [ "$module" = auto ]; then
			# In Termux, a module unless Termux comes from F-Droid or Google Play (signed with
			# other keys). Termux says where it comes from in TERMUX_APK_RELEASE ("Github",
			# "F-Droid", "Google Play Store"...), when it sets it.
			module=0
			if [ "$IS_TERMUX" = 1 ]; then
				case "$(printf '%s' "${TERMUX_APK_RELEASE:-}" | tr '[:upper:]' '[:lower:]')" in
					*droid*|*play*) module=0 ;;
					*) module=1 ;;
				esac
			fi
			if [ "$module" = 1 ]; then
				log "Termux module APK (Termux: ${TERMUX_APK_RELEASE:-unknown}); --no-termux-module (make TERMUX_MODULE=0) for a standalone APK"
			else
				log "Standalone APK (Termux: ${TERMUX_APK_RELEASE:-none}); --termux-module (make TERMUX_MODULE=1) for a Termux module"
			fi
		fi
		[ "$module" = 1 ] && args+=(--termux-module)
		"$SCRIPT_DIR/scripts/build-apk.sh" "${args[@]}"
		return
	fi

	ensure_cmd java
	[ -d "$ANDROID_HOME/platforms" ] || die "Android SDK not found in $ANDROID_HOME. Run the 'sdk' step."
	cd "$SCRIPT_DIR"
	local -a gradle_args=("-Pvsdroid.arch=$ARCH" "-Pvsdroid.bootstrap=$BOOTSTRAP_ZIP")
	if [ "$IS_TERMUX" = 1 ]; then
		# The aapt2 of Maven is an x86 Linux binary: use the one of Termux
		ensure_cmd aapt2
		gradle_args+=("-Pandroid.aapt2FromMavenOverride=$(command -v aapt2)" "--no-daemon" "-Dorg.gradle.jvmargs=-Xmx2g")
	fi
	echo "sdk.dir=$ANDROID_HOME" > "$SCRIPT_DIR/local.properties"
	local task=assembleRelease
	[ "$BUILD_TYPE" = debug ] && task=assembleDebug
	local gradle=./gradlew
	if [ "$IS_TERMUX" = 1 ] && command -v gradle >/dev/null 2>&1; then
		gradle=gradle
	fi
	log "Building the APK with Gradle ($task)..."
	"$gradle" "${gradle_args[@]}" "$task"
	local apk
	apk="$(find "$SCRIPT_DIR/app/build/outputs/apk/$BUILD_TYPE" -name '*.apk' | head -n1)"
	[ -n "$apk" ] || die "No APK was produced"
	mkdir -p "$BUILD_DIR/out"
	cp "$apk" "$BUILD_DIR/out/"
	log "APK: $BUILD_DIR/out/$(basename "$apk")"
	if [ "$IS_TERMUX" = 1 ] && [ -d "$HOME/storage/downloads" ]; then
		cp "$apk" "$HOME/storage/downloads/"
		log "Copied to Downloads."
	fi
}

# A build that was killed (out of memory...) can leave the Android modules in remote/node_modules
# and the ones of the host in remote/.node_modules.host: put them back where they belong
if [ -e "$ROOT/remote/node_modules/.vsdroid-android" ] || [ -d "$ROOT/remote/.node_modules.host" ]; then
	log "Restoring the modules of remote/ left by an interrupted build..."
	swap_out_android_modules
fi

for step in "${STEPS[@]}"; do
	"step_$step"
done
