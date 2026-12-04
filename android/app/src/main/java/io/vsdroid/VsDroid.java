/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Locations and environment of the Unix prefix of the app.
 *
 * The layout mirrors Termux, whose packages the app bundles (relocated at build
 * time from /data/data/com.termux to /data/data/&lt;applicationId&gt;):
 *
 * <pre>
 * /data/data/&lt;applicationId&gt;/files/
 *     usr/                         $PREFIX: bin/node, bin/bash, bin/git, lib/...
 *     usr/opt/vscode-server/       the VS Code server (reh-web)
 *     home/                        $HOME
 * </pre>
 */
public final class VsDroid {

	/** Port of the server. Fixed, because the browser storage (settings, state) is per origin. */
	public static final int DEFAULT_PORT = 18_765;

	private VsDroid() {
	}

	/** The files directory that the relocated binaries expect. */
	public static File filesDir(Context context) {
		return new File("/data/data/" + context.getPackageName() + "/files");
	}

	public static File prefix(Context context) {
		return new File(filesDir(context), "usr");
	}

	public static File home(Context context) {
		return new File(filesDir(context), "home");
	}

	public static File serverDir(Context context) {
		return new File(prefix(context), "opt/vscode-server");
	}

	public static File serverDataDir(Context context) {
		return new File(home(context), ".vscode-server");
	}

	public static File tmpDir(Context context) {
		return new File(prefix(context), "tmp");
	}

	public static File logFile(Context context) {
		return new File(filesDir(context), "server.log");
	}

	public static File tokenFile(Context context) {
		return new File(filesDir(context), ".vsdroid-token");
	}

	/** Name of the workspaces folder, shared with Termux (~/.vsworkspaces in both apps). */
	public static final String WORKSPACES_NAME = "VSWorkspaces";

	/**
	 * The folder of the projects, in the shared storage: the only place that both this app
	 * and Termux can access (Android isolates the private files of each app).
	 */
	public static File sharedWorkspaces() {
		return new File(android.os.Environment.getExternalStorageDirectory(), WORKSPACES_NAME);
	}

	/** Whether the app can use the shared storage (all files access on Android 11+). */
	public static boolean hasSharedStorage(Context context) {
		if (Build.VERSION.SDK_INT >= 30) {
			return android.os.Environment.isExternalStorageManager();
		}
		return Build.VERSION.SDK_INT < 23
			|| context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED;
	}

	/** The folder that VS Code opens by default: the shared workspaces, or ~/projects without storage access. */
	public static File defaultFolder(Context context) {
		if (TermuxBridge.isModule(context)) {
			// A Termux module: ~/.vsworkspaces of Termux (a real Linux folder, with symlinks...)
			File workspaces = TermuxBridge.termuxWorkspaces();
			if (workspaces.isDirectory() || workspaces.mkdirs()) {
				return workspaces;
			}
		}
		if (hasSharedStorage(context)) {
			File shared = sharedWorkspaces();
			if (shared.isDirectory() || shared.mkdirs()) {
				return shared;
			}
		}
		return new File(home(context), "projects");
	}

	/** An executable shipped in the APK as a native library (see scripts/make-bootstrap.mjs). */
	public static File nativeExecutable(Context context, String libName) {
		return new File(context.getApplicationInfo().nativeLibraryDir, libName);
	}

	/**
	 * The app only works when its files are in /data/data/&lt;applicationId&gt;/files (the
	 * path compiled into the bundled programs), which is not the case for secondary users
	 * and work profiles (/data/user/N/...). Checked with a file written through one path
	 * and read through the other: resolving the paths can be refused by Android.
	 */
	public static boolean isSupportedLocation(Context context) {
		File expected = filesDir(context);
		if (expected.getAbsolutePath().equals(context.getFilesDir().getAbsolutePath())) {
			return true;
		}
		File probe = new File(context.getFilesDir(), ".vsdroid-location-" + android.os.Process.myPid());
		try {
			if (!probe.exists() && !probe.createNewFile()) {
				return false;
			}
			return new File(expected, probe.getName()).exists();
		} catch (Exception e) {
			return false;
		} finally {
			probe.delete();
		}
	}

	/** Environment of the processes of the prefix (server, terminals, tasks...). */
	public static Map<String, String> environment(Context context) {
		String prefix = prefix(context).getAbsolutePath();
		String home = home(context).getAbsolutePath();
		String files = filesDir(context).getAbsolutePath();

		Map<String, String> env = new HashMap<>();
		// Keep the variables of Android that the system tools need
		for (String name : new String[] {
			"ANDROID_ART_ROOT", "ANDROID_ASSETS", "ANDROID_BOOTLOGO", "ANDROID_DATA", "ANDROID_I18N_ROOT",
			"ANDROID_ROOT", "ANDROID_RUNTIME_ROOT", "ANDROID_STORAGE", "ANDROID_TZDATA_ROOT", "ASEC_MOUNTPOINT",
			"BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "EXTERNAL_STORAGE", "SYSTEMSERVERCLASSPATH"
		}) {
			String value = System.getenv(name);
			if (value != null) {
				env.put(name, value);
			}
		}

		// A Termux module (see TermuxBridge#isModule) uses the home of Termux: "~" is then the
		// same folder in VS Code (dialogs, extensions) as in its terminal. The files of the app
		// (data of VS Code, SSH key...) are still in its own home, used by absolute paths.
		env.put("HOME", TermuxBridge.isModule(context) ? TermuxBridge.TERMUX_FILES + "/home" : home);
		env.put("PREFIX", prefix);
		env.put("TMPDIR", tmpDir(context).getAbsolutePath());
		env.put("PATH", home + "/.local/bin:" + home + "/.npm-global/bin:" + prefix + "/bin:/system/bin:/system/xbin");
		env.put("LD_LIBRARY_PATH", prefix + "/lib");
		env.put("SHELL", prefix + "/bin/bash");
		env.put("TERM", "xterm-256color");
		env.put("COLORTERM", "truecolor");
		env.put("LANG", "en_US.UTF-8");
		env.put("USER", "vscode");
		env.put("TZ", java.util.TimeZone.getDefault().getID());

		// Termux compatibility (termux-exec, scripts of the packages)
		env.put("TERMUX_VERSION", "0.118.0");
		env.put("TERMUX__PREFIX", prefix);
		env.put("TERMUX__ROOTFS", files);
		env.put("TERMUX__HOME", home);
		env.put("TERMUX_APP__PACKAGE_NAME", context.getPackageName());
		// termux-exec runs the programs of these directories with the system linker
		// (/system/bin/linker64 <program>) on Android 10+, which forbids executing them
		env.put("TERMUX_APP__DATA_DIR", context.getApplicationInfo().dataDir);
		env.put("TERMUX_APP__LEGACY_DATA_DIR", "/data/data/" + context.getPackageName());
		File termuxExec = firstExisting(
			new File(prefix, "lib/libtermux-exec-ld-preload.so"),
			new File(prefix, "lib/libtermux-exec.so"));
		if (termuxExec != null) {
			// Makes "#!/usr/bin/env node" and friends work, like in Termux
			env.put("LD_PRELOAD", termuxExec.getAbsolutePath());
		}

		// TLS certificates of the prefix (git, curl, node...)
		String certs = prefix + "/etc/tls/cert.pem";
		env.put("SSL_CERT_FILE", certs);
		// OpenSSL (and Node.js) also look for a directory of certificates, which the packages
		// don't have: an empty one is created (see BootstrapInstaller), the certificates are in certs
		env.put("SSL_CERT_DIR", prefix + "/etc/tls/certs");
		env.put("CURL_CA_BUNDLE", certs);
		env.put("GIT_SSL_CAINFO", certs);
		env.put("NODE_EXTRA_CA_CERTS", certs);

		// npm installs global packages in $HOME: the prefix is replaced on updates
		env.put("NPM_CONFIG_PREFIX", home + "/.npm-global");
		env.put("npm_config_prefix", home + "/.npm-global");

		env.put("VSCODE_ANDROID", "1");
		env.put("VSCODE_ANDROID_ARCH", BuildConfig.VSCODE_ARCH);
		env.put("VSCODE_ANDROID_DEVICE", Build.MANUFACTURER + " " + Build.MODEL);
		env.put("VSCODE_ANDROID_SDK", String.valueOf(Build.VERSION.SDK_INT));
		String language = Locale.getDefault().toLanguageTag();
		env.put("VSCODE_ANDROID_LOCALE", language);
		return env;
	}

	private static File firstExisting(File... files) {
		for (File file : files) {
			if (file.exists()) {
				return file;
			}
		}
		return null;
	}
}
