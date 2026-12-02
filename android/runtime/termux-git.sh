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
