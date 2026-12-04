/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.system.Os;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;

/**
 * Runs the terminal of VS Code in Termux, when it is installed.
 *
 * Android apps can't execute each other's programs, so the "Termux" terminal profile
 * ($PREFIX/bin/termux-shell) connects with SSH to the SSH server of Termux on 127.0.0.1:8022,
 * with a key of this app. The app:
 * - offers to install Termux when it is missing;
 * - gives the command that sets Termux up once (SSH server, key, external apps);
 * - then starts the SSH server of Termux on each launch, with the RUN_COMMAND intent.
 * When Termux can't be reached, termux-shell falls back to the local bash of the app.
 */
final class TermuxBridge {

	static final String TERMUX_PACKAGE = "com.termux";
	static final int SSH_PORT = 8022;
	private static final String PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND";
	private static final String TERMUX_BASH = "/data/data/com.termux/files/usr/bin/bash";
	private static final String INSTALL_URL = "https://f-droid.org/packages/com.termux/";
	private static final String TAG = "VsDroid.Termux";

	private final Activity activity;
	private final SharedPreferences prefs;

	TermuxBridge(Activity activity) {
		this.activity = activity;
		this.prefs = activity.getSharedPreferences("termux", Context.MODE_PRIVATE);
	}

	static final String TERMUX_FILES = "/data/data/com.termux/files";

	/**
	 * Whether VS Code is a Termux module: built with --termux-module (sharedUserId com.termux,
	 * signed with the key of the Termux of GitHub), it runs as the Android user of Termux. It
	 * then uses Termux directly (terminal, git, ~/.vsworkspaces), without SSH and without
	 * Termux running.
	 */
	static boolean isModule(Context context) {
		try {
			return context.getPackageManager().getApplicationInfo(TERMUX_PACKAGE, 0).uid == context.getApplicationInfo().uid;
		} catch (PackageManager.NameNotFoundException e) {
			return false;
		}
	}

	/** The workspaces of a Termux module: ~/.vsworkspaces in the home of Termux. */
	static File termuxWorkspaces() {
		return new File(TERMUX_FILES + "/home/.vsworkspaces");
	}

	private static String termuxVersion(Context context) {
		try {
			return context.getPackageManager().getPackageInfo(TERMUX_PACKAGE, 0).versionName;
		} catch (PackageManager.NameNotFoundException e) {
			return "";
		}
	}

	/** SHA-256 of the certificate of the Termux builds of GitHub (public test key of Termux). */
	private static final String TERMUX_GITHUB_CERTIFICATE_SHA256 = "b6da01480eefd5fbf2cd3771b8d1021ec791304bdd6c4bf41d3faabad48ee5e1";

	/** Whether the installed Termux is signed with the key that the module APK uses (Termux of GitHub). */
	@SuppressWarnings("deprecation")
	static boolean acceptsModules(Context context) {
		try {
			android.content.pm.Signature[] signatures;
			if (Build.VERSION.SDK_INT >= 28) {
				android.content.pm.PackageInfo info = context.getPackageManager().getPackageInfo(TERMUX_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES);
				signatures = info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
			} else {
				signatures = context.getPackageManager().getPackageInfo(TERMUX_PACKAGE, PackageManager.GET_SIGNATURES).signatures;
			}
			if (signatures == null) {
				return false;
			}
			for (android.content.pm.Signature signature : signatures) {
				byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(signature.toByteArray());
				StringBuilder hex = new StringBuilder();
				for (byte b : digest) {
					hex.append(String.format("%02x", b));
				}
				if (TERMUX_GITHUB_CERTIFICATE_SHA256.equals(hex.toString())) {
					return true;
				}
			}
		} catch (Exception e) {
			Log.w(TAG, "Could not read the signature of Termux", e);
		}
		return false;
	}

	static boolean isInstalled(Context context) {
		try {
			context.getPackageManager().getPackageInfo(TERMUX_PACKAGE, 0);
			return true;
		} catch (PackageManager.NameNotFoundException e) {
			return false;
		}
	}

	private static File sshDir(Context context) {
		return new File(VsDroid.home(context), ".ssh");
	}

	static File privateKey(Context context) {
		return new File(sshDir(context), "termux_rsa");
	}

	private static File publicKey(Context context) {
		return new File(sshDir(context), "termux_rsa.pub");
	}

	/** Called once the server runs: offers to install or set up Termux, or starts its SSH server. */
	void onAppStarted(int requestCode) {
		if (isModule(activity)) {
			// Nothing to set up: VS Code uses the files and programs of Termux directly
			File workspaces = termuxWorkspaces();
			if (!workspaces.isDirectory() && !workspaces.mkdirs()) {
				Log.w(TAG, "Could not create " + workspaces);
			}
			return;
		}
		if (prefs.getBoolean("disabled", false)) {
			return;
		}
		if (!isInstalled(activity)) {
			if (!prefs.getBoolean("installAsked", false)) {
				askToInstall();
			}
			return;
		}
		if (acceptsModules(activity) && !prefs.getBoolean("moduleHintShown", false)) {
			// Better than the SSH link: VS Code as a Termux module (see isModule)
			prefs.edit().putBoolean("moduleHintShown", true).apply();
			new AlertDialog.Builder(activity)
				.setTitle(R.string.termux_module_title)
				.setMessage(R.string.termux_module_message)
				.setPositiveButton(android.R.string.ok, (d, w) -> { })
				.show();
			return;
		}
		String publicKey;
		try {
			publicKey = ensureKey(activity);
		} catch (Exception e) {
			Log.e(TAG, "Could not create the SSH key", e);
			return;
		}
		if (Build.VERSION.SDK_INT >= 23 && activity.checkSelfPermission(PERMISSION_RUN_COMMAND) != PackageManager.PERMISSION_GRANTED
			&& !prefs.getBoolean("permissionAsked", false)) {
			prefs.edit().putBoolean("permissionAsked", true).apply();
			activity.requestPermissions(new String[] { PERMISSION_RUN_COMMAND }, requestCode);
		}
		if (!prefs.getBoolean("setupShown", false)) {
			showSetup(publicKey);
		} else {
			startSshServer(publicKey);
		}
	}

	private void askToInstall() {
		new AlertDialog.Builder(activity)
			.setTitle(R.string.termux_install_title)
			.setMessage(R.string.termux_install_message)
			.setPositiveButton(R.string.termux_install, (d, w) -> {
				prefs.edit().putBoolean("installAsked", true).apply();
				openUrl(INSTALL_URL);
			})
			.setNeutralButton(R.string.termux_never, (d, w) -> prefs.edit().putBoolean("disabled", true).apply())
			.setNegativeButton(R.string.termux_later, (d, w) -> { })
			.show();
	}

	/** The command to run once in Termux: SSH server, key of this app, external apps. */
	/** Creates ~/.vsworkspaces in Termux: a link to the workspaces in the shared storage. */
	private static String workspacesLinkCommand() {
		String shared = VsDroid.sharedWorkspaces().getAbsolutePath();
		return "(mkdir -p '" + shared + "' 2>/dev/null; [ -e ~/.vsworkspaces ] || ln -s '" + shared + "' ~/.vsworkspaces)";
	}

	static String setupCommand(String publicKey) {
		return "mkdir -p ~/.termux ~/.ssh"
			+ " && (grep -q '^allow-external-apps *= *true' ~/.termux/termux.properties 2>/dev/null"
			+ " || echo 'allow-external-apps = true' >> ~/.termux/termux.properties)"
			+ " && (grep -qF '" + publicKey + "' ~/.ssh/authorized_keys 2>/dev/null"
			+ " || echo '" + publicKey + "' >> ~/.ssh/authorized_keys)"
			+ " && chmod 700 ~/.ssh && chmod 600 ~/.ssh/authorized_keys"
			+ " && (command -v sshd >/dev/null || pkg install -y openssh)"
			// The git of VS Code is the one of Termux (see android/runtime/termux-git.sh)
			+ " && (command -v git >/dev/null || pkg install -y git)"
			+ " && termux-reload-settings"
			// Access to the shared storage, where the workspaces of VS Code are
			+ " && ([ -d ~/storage ] || termux-setup-storage; true)"
			+ " && " + workspacesLinkCommand()
			+ " && (pgrep -x sshd >/dev/null || sshd -o ListenAddress=127.0.0.1 -p " + SSH_PORT + ")"
			+ " && echo 'VS Code: Termux is ready (~/.vsworkspaces)'";
	}

	private void showSetup(String publicKey) {
		String command = setupCommand(publicKey);
		new AlertDialog.Builder(activity)
			.setTitle(R.string.termux_setup_title)
			.setMessage(activity.getString(R.string.termux_setup_message))
			.setPositiveButton(R.string.termux_setup_copy_open, (d, w) -> {
				prefs.edit().putBoolean("setupShown", true).apply();
				ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
				clipboard.setPrimaryClip(ClipData.newPlainText("Termux", command));
				Toast.makeText(activity, R.string.termux_setup_copied, Toast.LENGTH_LONG).show();
				Intent launch = activity.getPackageManager().getLaunchIntentForPackage(TERMUX_PACKAGE);
				if (launch != null) {
					activity.startActivity(launch);
				}
			})
			.setNeutralButton(R.string.termux_never, (d, w) -> prefs.edit().putBoolean("disabled", true).apply())
			.setNegativeButton(R.string.termux_later, (d, w) -> { })
			.show();
	}

	/**
	 * Starts the SSH server of Termux (and authorizes the key again, in case it was
	 * removed) with the RUN_COMMAND intent. Needs the RUN_COMMAND permission, and
	 * allow-external-apps in Termux (set by the setup command).
	 */
	void startSshServer(String publicKey) {
		if (Build.VERSION.SDK_INT >= 23 && activity.checkSelfPermission(PERMISSION_RUN_COMMAND) != PackageManager.PERMISSION_GRANTED) {
			return;
		}
		String script = "mkdir -p ~/.ssh"
			+ "; grep -qF '" + publicKey + "' ~/.ssh/authorized_keys 2>/dev/null || echo '" + publicKey + "' >> ~/.ssh/authorized_keys"
			+ "; command -v sshd >/dev/null || pkg install -y openssh"
			+ "; command -v git >/dev/null || pkg install -y git"
			+ "; " + workspacesLinkCommand()
			+ "; pgrep -x sshd >/dev/null || sshd -o ListenAddress=127.0.0.1 -p " + SSH_PORT;
		Intent intent = new Intent()
			.setClassName(TERMUX_PACKAGE, "com.termux.app.RunCommandService")
			.setAction("com.termux.RUN_COMMAND")
			.putExtra("com.termux.RUN_COMMAND_PATH", TERMUX_BASH)
			.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[] { "-c", script })
			.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
		try {
			activity.startService(intent);
		} catch (Exception e) {
			Log.w(TAG, "Could not start the SSH server of Termux", e);
		}
	}

	private void openUrl(String url) {
		try {
			activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
		} catch (Exception e) {
			Log.w(TAG, "Could not open " + url, e);
		}
	}

	/** Creates the SSH key of the app if needed. Returns the public key (OpenSSH format). */
	static synchronized String ensureKey(Context context) throws Exception {
		File priv = privateKey(context);
		File pub = publicKey(context);
		if (priv.exists() && pub.exists()) {
			return readFile(pub).trim();
		}
		File dir = sshDir(context);
		if (!dir.isDirectory() && !dir.mkdirs()) {
			throw new IOException("Could not create " + dir);
		}
		Os.chmod(dir.getAbsolutePath(), 0700);

		KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
		generator.initialize(3072);
		KeyPair pair = generator.generateKeyPair();

		// PKCS#8 PEM: read by OpenSSH (built with OpenSSL)
		String pem = "-----BEGIN PRIVATE KEY-----\n"
			+ Base64.encodeToString(pair.getPrivate().getEncoded(), Base64.DEFAULT)
			+ "-----END PRIVATE KEY-----\n";
		writeFile(priv, pem);
		Os.chmod(priv.getAbsolutePath(), 0600);

		RSAPublicKey rsa = (RSAPublicKey) pair.getPublic();
		ByteArrayOutputStream blob = new ByteArrayOutputStream();
		DataOutputStream out = new DataOutputStream(blob);
		writeSshString(out, "ssh-rsa".getBytes(StandardCharsets.US_ASCII));
		writeSshString(out, rsa.getPublicExponent().toByteArray());
		writeSshString(out, rsa.getModulus().toByteArray());
		String publicKey = "ssh-rsa " + Base64.encodeToString(blob.toByteArray(), Base64.NO_WRAP) + " vscode-android";
		writeFile(pub, publicKey + "\n");
		return publicKey;
	}

	private static void writeSshString(DataOutputStream out, byte[] data) throws IOException {
		out.writeInt(data.length);
		out.write(data);
	}

	/**
	 * The shell of the "Termux" terminal profile: SSH to Termux, in the same folder when it
	 * is in the shared storage (Termux can't see the files of this app), or the local bash.
	 */
	/** The script of the "Termux" terminal profile (see {@link #writeShellScript}). */
	static String shellScript(String prefix, String home, String shared, String fallback) {
		String appWorkspaces = home + "/.vsworkspaces";
		return "#!/system/bin/sh\n"
			+ "# Terminal of VS Code in Termux (written by the app, see TermuxBridge.java)\n"
			// The programs of the app's data directory run with the system linker: Android 10+
			// forbids executing them directly
			+ "LINKER=/system/bin/linker64\n"
			+ "SSH=\"" + prefix + "/bin/ssh\"\n"
			+ "KEY=\"$HOME/.ssh/termux_rsa\"\n"
			+ "set -- -i \"$KEY\" -p " + SSH_PORT + " -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new"
			+ " -o UserKnownHostsFile=\"$HOME/.ssh/termux_known_hosts\" -o LogLevel=ERROR -o ServerAliveInterval=30\n"
			+ "if [ -f \"$KEY\" ] && \"$LINKER\" \"$SSH\" \"$@\" -o BatchMode=yes -o ConnectTimeout=3 127.0.0.1 true 2>/dev/null; then\n"
			// The same folder in Termux: ~/.vsworkspaces/<project> for the workspaces
			+ "\tcase \"$PWD\" in\n"
			+ "\t\t" + shared + "|" + shared + "/*) DIR=\"\\$HOME/.vsworkspaces${PWD#" + shared + "}\" ;;\n"
			+ "\t\t" + appWorkspaces + "|" + appWorkspaces + "/*) DIR=\"\\$HOME/.vsworkspaces${PWD#" + appWorkspaces + "}\" ;;\n"
			+ "\t\t" + home + "/storage*) DIR=\"/storage/emulated/0${PWD#" + home + "/storage}\" ;;\n"
			+ "\t\t/storage/*|/sdcard/*) DIR=\"$PWD\" ;;\n"
			+ "\t\t*) DIR=\"\\$HOME/.vsworkspaces\" ;;\n"
			+ "\tesac\n"
			+ "\texec \"$LINKER\" \"$SSH\" \"$@\" -t 127.0.0.1 \"cd \\\"$DIR\\\" 2>/dev/null; exec \\$SHELL -l\"\n"
			+ "fi\n"
			+ "echo \"" + fallback.replace("\"", "'") + "\"\n"
			+ "exec \"$LINKER\" \"" + prefix + "/bin/bash" + "\" -l\n";
	}

	/**
	 * The script of the "Termux" terminal profile of a Termux module: the bash of Termux, with
	 * the environment of Termux (not the one of the app's prefix), started with the system linker.
	 */
	static String moduleShellScript(String termuxVersion) {
		return "#!/system/bin/sh\n"
			+ "# Terminal of VS Code in Termux (VS Code is a Termux module, see TermuxBridge.java)\n"
			+ termuxEnvironment(termuxVersion)
			+ "SHELL=$PREFIX/bin/bash\n"
			+ "[ -x \"$SHELL\" ] || SHELL=$PREFIX/bin/sh\n"
			+ "export SHELL\n"
			+ "exec /system/bin/linker64 \"$SHELL\" -l\n";
	}

	/** Shell commands that set the environment of Termux (also in android/runtime/termux-git.sh). */
	static String termuxEnvironment(String termuxVersion) {
		return "T=" + TERMUX_FILES + "\n"
			+ "unset LD_LIBRARY_PATH LD_PRELOAD SSL_CERT_FILE CURL_CA_BUNDLE GIT_SSL_CAINFO NODE_EXTRA_CA_CERTS NPM_CONFIG_PREFIX npm_config_prefix\n"
			+ "export PREFIX=$T/usr HOME=$T/home TMPDIR=$T/usr/tmp PATH=$T/usr/bin LANG=${LANG:-en_US.UTF-8}\n"
			+ "export TERMUX_VERSION=" + termuxVersion.replaceAll("[^\\w.+-]", "") + " TERMUX__PREFIX=$T/usr TERMUX__ROOTFS=$T TERMUX__HOME=$T/home\n"
			+ "export TERMUX_APP__PACKAGE_NAME=com.termux TERMUX_APP__DATA_DIR=/data/user/0/com.termux TERMUX_APP__LEGACY_DATA_DIR=/data/data/com.termux\n"
			+ "for l in $PREFIX/lib/libtermux-exec-ld-preload.so $PREFIX/lib/libtermux-exec.so; do\n"
			+ "\tif [ -f \"$l\" ]; then export LD_PRELOAD=$l; break; fi\n"
			+ "done\n";
	}

	static void writeShellScript(Context context) throws IOException {
		File prefix = VsDroid.prefix(context);
		String script = isModule(context)
			? moduleShellScript(termuxVersion(context))
			: shellScript(prefix.getAbsolutePath(), VsDroid.home(context).getAbsolutePath(),
				VsDroid.sharedWorkspaces().getAbsolutePath(), context.getString(R.string.termux_unreachable));
		File file = new File(prefix, "bin/termux-shell");
		writeFile(file, script);
		try {
			Os.chmod(file.getAbsolutePath(), 0700);
		} catch (android.system.ErrnoException e) {
			throw new IOException(e);
		}
	}

	private static String readFile(File file) throws IOException {
		try (InputStream in = new FileInputStream(file)) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[4096];
			int read;
			while ((read = in.read(buffer)) != -1) {
				out.write(buffer, 0, read);
			}
			return out.toString("UTF-8");
		}
	}

	private static void writeFile(File file, String content) throws IOException {
		try (OutputStream out = new FileOutputStream(file)) {
			out.write(content.getBytes(StandardCharsets.UTF_8));
		}
	}
}
