#!/usr/bin/env bash
#---------------------------------------------------------------------------------------------
#  Copyright (c) Microsoft Corporation. All rights reserved.
#  Licensed under the MIT License. See License.txt in the project root for license information.
#---------------------------------------------------------------------------------------------
#
# Shared by build.sh and scripts/build-apk.sh: logging, Termux detection, and
# ensure_cmd, which installs the missing tools with pkg when running in Termux.

ANDROID_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ROOT="$(cd "$ANDROID_DIR/.." && pwd)"
BUILD_DIR="$ROOT/.build/android"

log() { printf '\033[1;34m[vsdroid]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[vsdroid] WARNING:\033[0m %s\n' "$*" >&2; }
die() { printf '\033[1;31m[vsdroid] ERROR:\033[0m %s\n' "$*" >&2; exit 1; }

prop() { grep -E "^$1=" "$ANDROID_DIR/vsdroid.properties" | head -n1 | cut -d= -f2-; }

IS_TERMUX=0
if [ -n "${TERMUX_VERSION:-}" ] || [[ "${PREFIX:-}" == *com.termux* ]]; then
	IS_TERMUX=1
fi

if [ "$IS_TERMUX" = 1 ]; then
	# Android's SELinux policy forbids hard links in app data (link() fails with EACCES),
	# and pnpm imports packages from its store with hard links by default: copy instead.
	# Environment variables, so that the nested installs of build/npm/postinstall.ts and
	# of the remote/ folder use it too.
	export npm_config_package_import_method=copy
	export pnpm_config_package_import_method=copy
	export PNPM_CONFIG_PACKAGE_IMPORT_METHOD=copy
fi

case "$(uname -m)" in
	aarch64|arm64) HOST_ARCH=arm64 ;;
	x86_64|amd64) HOST_ARCH=x64 ;;
	*) HOST_ARCH="$(uname -m)" ;;
esac

# Command -> Termux packages that may provide it (tried in order)
declare -A TERMUX_PKGS=(
	[node]="nodejs-lts nodejs"
	[npm]="nodejs-lts nodejs"
	[git]="git"
	[curl]="curl"
	[tar]="tar"
	[xz]="xz-utils"
	[zip]="zip"
	[unzip]="unzip"
	[python3]="python"
	[make]="make"
	[clang]="clang"
	[clang++]="clang"
	[llvm-ar]="binutils llvm"
	[pkg-config]="pkg-config"
	[java]="openjdk-21 openjdk-17"
	[javac]="openjdk-21 openjdk-17"
	[keytool]="openjdk-21 openjdk-17"
	[aapt2]="aapt2 aapt"
	[d8]="d8"
	[apksigner]="apksigner"
	[zipalign]="zipalign aapt"
	[gradle]="gradle"
)

# Hints for a PC, where nothing is installed automatically
declare -A PC_HINTS=(
	[node]="Install Node.js $(cat "$ROOT/.nvmrc" 2>/dev/null) (https://nodejs.org or nvm)."
	[java]="Install a JDK 17+."
	[javac]="Install a JDK 17+."
	[keytool]="Install a JDK 17+."
	[aapt2]="Run: ./android/build.sh sdk (installs the Android build-tools)."
	[d8]="Run: ./android/build.sh sdk (installs the Android build-tools)."
	[apksigner]="Run: ./android/build.sh sdk (installs the Android build-tools)."
	[zipalign]="Run: ./android/build.sh sdk (installs the Android build-tools)."
)

_pkg_updated=0
ensure_cmd() {
	local cmd=$1
	command -v "$cmd" >/dev/null 2>&1 && return 0
	if [ "$IS_TERMUX" = 1 ] && [ -n "${TERMUX_PKGS[$cmd]:-}" ]; then
		if [ "$_pkg_updated" = 0 ]; then
			pkg update -y >/dev/null 2>&1 || true
			_pkg_updated=1
		fi
		local p
		for p in ${TERMUX_PKGS[$cmd]}; do
			log "Installing the Termux package $p (for $cmd)..."
			pkg install -y "$p" >/dev/null 2>&1 || apt-get install -y "$p" >/dev/null 2>&1 || true
			hash -r
			command -v "$cmd" >/dev/null 2>&1 && return 0
		done
		die "'$cmd' not found. Run: pkg install ${TERMUX_PKGS[$cmd]%% *}"
	fi
	die "'$cmd' not found. ${PC_HINTS[$cmd]:-Install it with your package manager.}"
}

ensure_cmds() {
	local cmd
	for cmd in "$@"; do
		ensure_cmd "$cmd"
	done
}

# Adds the newest Android build-tools of $ANDROID_HOME (aapt2, d8, apksigner, zipalign)
# to PATH on a PC. In Termux they come from packages: the SDK ones are x86 binaries.
add_build_tools_to_path() {
	[ "$IS_TERMUX" = 1 ] && return 0
	[ -d "${ANDROID_HOME:-}/build-tools" ] || return 0
	local latest
	latest="$(ls -1 "$ANDROID_HOME/build-tools" 2>/dev/null | sort -V | tail -n1)"
	[ -n "$latest" ] && export PATH="$PATH:$ANDROID_HOME/build-tools/$latest"
	return 0
}
