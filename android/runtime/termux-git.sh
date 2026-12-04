#!/system/bin/sh
#---------------------------------------------------------------------------------------------
#  Copyright (c) Microsoft Corporation. All rights reserved.
#  Licensed under the MIT License. See License.txt in the project root for license information.
#---------------------------------------------------------------------------------------------
#
# The git of VS Code ("git.path"): the git of Termux, through SSH, in the repositories of the
# shared storage (VSWorkspaces), which Termux can access; the git of the app otherwise.
#
# Shipped in the APK as lib/<abi>/libtermuxgit.so (see android/build.sh), because Android 10+
# only lets apps execute the files of their APK. The programs of the app's data directory
# (ssh, git) are run with the system linker, which Android allows.
# Runs with /system/bin/sh (mksh). @@FILES@@ is replaced by the files directory of the app.

FILES=@@FILES@@
PREFIX=$FILES/usr
SSH_DIR=$FILES/home/.ssh
LINKER=/system/bin/linker64
KEY=$SSH_DIR/termux_rsa

# VS Code is a Termux module (same Android user as Termux, see TermuxBridge.java): the git of
# Termux directly, with the environment of Termux. Otherwise the files of Termux can't be read.
TERMUX=/data/data/com.termux/files
if [ -x "$TERMUX/usr/bin/git" ]; then
	unset LD_LIBRARY_PATH LD_PRELOAD SSL_CERT_FILE CURL_CA_BUNDLE GIT_SSL_CAINFO NODE_EXTRA_CA_CERTS NPM_CONFIG_PREFIX npm_config_prefix
	export PREFIX=$TERMUX/usr HOME=$TERMUX/home TMPDIR=$TERMUX/usr/tmp PATH=$TERMUX/usr/bin
	export TERMUX__PREFIX=$TERMUX/usr TERMUX__ROOTFS=$TERMUX TERMUX__HOME=$TERMUX/home
	export TERMUX_APP__PACKAGE_NAME=com.termux TERMUX_APP__DATA_DIR=/data/user/0/com.termux TERMUX_APP__LEGACY_DATA_DIR=/data/data/com.termux
	for l in "$PREFIX/lib/libtermux-exec-ld-preload.so" "$PREFIX/lib/libtermux-exec.so"; do
		if [ -f "$l" ]; then export LD_PRELOAD="$l"; break; fi
	done
	exec "$LINKER" "$TERMUX/usr/bin/git" "$@"
fi

# One shared SSH connection (ControlMaster) for the many git calls of VS Code
ssh_termux() {
	"$LINKER" "$PREFIX/bin/ssh" -i "$KEY" -p 8022 -o IdentitiesOnly=yes -o BatchMode=yes \
		-o StrictHostKeyChecking=accept-new -o UserKnownHostsFile="$SSH_DIR/termux_known_hosts" \
		-o LogLevel=ERROR -o ConnectTimeout=3 \
		-o ControlMaster=auto -o ControlPath="$SSH_DIR/termux-%C" -o ControlPersist=600 \
		127.0.0.1 "$@"
}

# Quotes an argument for the shell of Termux
quote() {
	typeset s=$1
	s=${s//\'/\'\\\'\'}
	printf "'%s'" "$s"
}

case $PWD in
/storage/*|/sdcard/*)
	if [ -f "$KEY" ] && ssh_termux true </dev/null >/dev/null 2>&1; then
		command="cd $(quote "$PWD") && exec git"
		for arg in "$@"; do
			command="$command $(quote "$arg")"
		done
		ssh_termux "$command"
		exit $?
	fi
	;;
esac

exec "$LINKER" "$PREFIX/bin/git" "$@"
