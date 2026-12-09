#!/system/bin/sh
#---------------------------------------------------------------------------------------------
#  Copyright (c) Microsoft Corporation. All rights reserved.
#  Licensed under the MIT License. See License.txt in the project root for license information.
#---------------------------------------------------------------------------------------------
#
# The clangd of VS Code ("clangd.path", C/C++ completion of the clangd extension): the clangd
# of Termux (pkg install clang), with the environment of Termux.
#
# Shipped in the APK as lib/<abi>/libtermuxclangd.so (see android/build.sh), because Android
# 10+ only lets apps execute the files of their APK: clangd is run with the system linker.
# Runs with /system/bin/sh (mksh).

TERMUX=/data/data/com.termux/files
CLANGD=$TERMUX/usr/bin/clangd
if [ ! -f "$CLANGD" ]; then
	echo "clangd is not installed in Termux: run 'pkg install clang' in the terminal, then reload the window." >&2
	exit 127
fi

unset LD_LIBRARY_PATH LD_PRELOAD SSL_CERT_FILE CURL_CA_BUNDLE GIT_SSL_CAINFO NODE_EXTRA_CA_CERTS NPM_CONFIG_PREFIX npm_config_prefix
export PREFIX=$TERMUX/usr HOME=$TERMUX/home TMPDIR=$TERMUX/usr/tmp PATH=$TERMUX/usr/bin
export TERMUX__PREFIX=$TERMUX/usr TERMUX__ROOTFS=$TERMUX TERMUX__HOME=$TERMUX/home
export TERMUX_APP__PACKAGE_NAME=com.termux TERMUX_APP__DATA_DIR=/data/user/0/com.termux TERMUX_APP__LEGACY_DATA_DIR=/data/data/com.termux
for l in "$PREFIX/lib/libtermux-exec-ld-preload.so" "$PREFIX/lib/libtermux-exec.so"; do
	if [ -f "$l" ]; then export LD_PRELOAD="$l"; break; fi
done

# Run by the system linker, clangd sees /system/bin/linker64 as its own executable and would
# look for the headers of the compiler (stddef.h...) next to it: they are in lib/clang/<version>
resource_dir=
for d in "$PREFIX"/lib/clang/*; do
	if [ -d "$d/include" ]; then resource_dir=$d; fi
done
if [ -n "$resource_dir" ]; then
	set -- "--resource-dir=$resource_dir" "$@"
fi

exec /system/bin/linker64 "$CLANGD" "$@"
