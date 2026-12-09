/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.Environment;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Installs the prefix and the VS Code server from assets/bootstrap.zip (made by
 * android/scripts/make-bootstrap.mjs) on first launch and after app updates.
 * $HOME is never touched by updates.
 */
public final class BootstrapInstaller {

	private static final String TAG = "VsDroid.Install";
	private static final String ASSET = "bootstrap.zip";
	private static final String VERSION_ASSET = "bootstrap.version";

	public interface Progress {
		void onProgress(int percent);
	}

	private BootstrapInstaller() {
	}

	private static File versionFile(Context context) {
		return new File(VsDroid.filesDir(context), ".vsdroid-version");
	}

	public static String bundledVersion(Context context) throws IOException {
		try (InputStream in = context.getAssets().open(VERSION_ASSET)) {
			return readAll(in).trim();
		}
	}

	public static boolean isInstalled(Context context) {
		try {
			File version = versionFile(context);
			return version.exists()
				&& new File(VsDroid.serverDir(context), "out/server-main.js").exists()
				&& readFile(version).trim().equals(bundledVersion(context));
		} catch (IOException e) {
			return false;
		}
	}

	/** Installs the bootstrap if needed. Runs on a background thread. */
	public static synchronized void install(Context context, Progress progress) throws IOException {
		File files = VsDroid.filesDir(context);
		File prefix = VsDroid.prefix(context);
		File staging = new File(files, "usr-staging");
		File home = VsDroid.home(context);

		if (!isInstalled(context)) {
			Log.i(TAG, "Installing the bootstrap " + bundledVersion(context));
			deleteRecursively(staging);
			mkdirs(staging);

			long total = assetLength(context);
			List<String> symlinks = new ArrayList<>();
			List<String> executables = new ArrayList<>();
			List<String> nativeExecutables = new ArrayList<>();
			byte[] buffer = new byte[256 * 1024];

			try (CountingInputStream counting = new CountingInputStream(context.getAssets().open(ASSET));
				ZipInputStream zip = new ZipInputStream(counting)) {
				ZipEntry entry;
				int lastPercent = -1;
				while ((entry = zip.getNextEntry()) != null) {
					String name = entry.getName();
					if (name.startsWith(".vsdroid/")) {
						if (name.equals(".vsdroid/symlinks.txt")) {
							symlinks = lines(zip);
						} else if (name.equals(".vsdroid/executables.txt")) {
							executables = lines(zip);
						} else if (name.equals(".vsdroid/native-executables.txt")) {
							nativeExecutables = lines(zip);
						}
						continue;
					}
					File target = resolve(staging, name);
					if (target == null) {
						continue;
					}
					if (entry.isDirectory()) {
						mkdirs(target);
					} else {
						mkdirs(target.getParentFile());
						try (OutputStream out = new FileOutputStream(target)) {
							int read;
							while ((read = zip.read(buffer)) != -1) {
								out.write(buffer, 0, read);
							}
						}
					}
					if (total > 0) {
						int percent = (int) Math.min(99, counting.count * 100 / total);
						if (percent != lastPercent) {
							lastPercent = percent;
							progress.onProgress(percent);
						}
					}
				}
			}

			for (String line : symlinks) {
				int tab = line.indexOf('\t');
				if (tab <= 0) {
					continue;
				}
				File link = resolve(staging, line.substring(0, tab));
				if (link == null) {
					continue;
				}
				mkdirs(link.getParentFile());
				try {
					link.delete();
					Os.symlink(line.substring(tab + 1), link.getAbsolutePath());
				} catch (Exception e) {
					Log.w(TAG, "Could not create the symlink " + link, e);
				}
			}

			for (String path : executables) {
				File file = resolve(staging, path);
				if (file != null && file.exists()) {
					try {
						Os.chmod(file.getAbsolutePath(), 0700);
					} catch (Exception e) {
						Log.w(TAG, "Could not chmod " + file, e);
					}
				}
			}

			deleteRecursively(prefix);
			if (!staging.renameTo(prefix)) {
				throw new IOException("Could not move " + staging + " to " + prefix);
			}
			try (OutputStream out = new FileOutputStream(nativeExecutablesFile(context))) {
				for (String line : nativeExecutables) {
					out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
				}
			}
			try (OutputStream out = new FileOutputStream(versionFile(context))) {
				out.write(bundledVersion(context).getBytes(StandardCharsets.UTF_8));
			}
			Log.i(TAG, "Bootstrap installed");
		}

		mkdirs(VsDroid.tmpDir(context));
		// Read by OpenSSL and Node.js (SSL_CERT_DIR), missing from the packages
		mkdirs(new File(VsDroid.prefix(context), "etc/tls/certs"));
		// Every launch: the directory of the native libraries changes when the app is updated
		writeNativeLaunchers(context);
		TermuxBridge.writeShellScript(context);
		setupHome(context, home);
		progress.onProgress(100);
	}

	private static File nativeExecutablesFile(Context context) {
		return new File(VsDroid.filesDir(context), ".vsdroid-native-executables");
	}

	/**
	 * Android 10+ forbids executing the files of the app's data directory, so Node.js and
	 * ripgrep are shipped in the APK as native libraries (see scripts/make-bootstrap.mjs).
	 * At their path in the prefix goes a script that runs them: scripts are run by the
	 * system shell (through termux-exec in the processes of the prefix).
	 */
	private static void writeNativeLaunchers(Context context) throws IOException {
		File list = nativeExecutablesFile(context);
		if (!list.exists()) {
			return;
		}
		List<String> entries;
		try (InputStream in = new java.io.FileInputStream(list)) {
			entries = lines(in);
		}
		File staging = VsDroid.prefix(context);
		for (String line : entries) {
			int tab = line.indexOf('\t');
			if (tab <= 0) {
				continue;
			}
			File launcher = resolve(staging, line.substring(0, tab));
			if (launcher == null) {
				continue;
			}
			File executable = VsDroid.nativeExecutable(context, line.substring(tab + 1));
			String script = "#!/system/bin/sh\nexec \"" + executable.getAbsolutePath() + "\" \"$@\"\n";
			mkdirs(launcher.getParentFile());
			try (OutputStream out = new FileOutputStream(launcher)) {
				out.write(script.getBytes(StandardCharsets.UTF_8));
			}
			try {
				Os.chmod(launcher.getAbsolutePath(), 0700);
			} catch (Exception e) {
				Log.w(TAG, "Could not chmod " + launcher, e);
			}
		}
	}

	/** First-launch content of $HOME. Existing files are never overwritten. */
	private static void setupHome(Context context, File home) throws IOException {
		mkdirs(home);
		mkdirs(new File(home, "projects"));
		mkdirs(new File(home, ".npm-global"));

		writeIfMissing(new File(home, ".bashrc"),
			"# ~/.bashrc of VS Code for Android\n"
				+ "export PS1='\\[\\e[32m\\]\\w\\[\\e[0m\\] \\$ '\n"
				+ "alias ls='ls --color=auto'\n"
				+ "alias ll='ls -alF'\n"
				+ "alias grep='grep --color=auto'\n");
		writeIfMissing(new File(home, ".bash_profile"), "[ -f ~/.bashrc ] && . ~/.bashrc\n");
		writeIfMissing(new File(home, ".gitconfig"),
			// The workspaces are in the shared storage, which has no file modes nor symlinks
			"[init]\n\tdefaultBranch = main\n[core]\n\tfileMode = false\n\tsymlinks = false\n");
		writeIfMissing(new File(home, ".npmrc"), "prefix=" + new File(home, ".npm-global").getAbsolutePath() + "\n");

		updateMachineSettings(context);

		// ~/.vsworkspaces -> the workspaces in the shared storage (the same link exists in Termux)
		// (in a Termux module, -> ~/.vsworkspaces of Termux)
		File workspaces = new File(home, ".vsworkspaces");
		String workspacesTarget = (TermuxBridge.isModule(context) ? TermuxBridge.termuxWorkspaces() : VsDroid.sharedWorkspaces()).getAbsolutePath();
		String currentTarget = null;
		try {
			currentTarget = Os.readlink(workspaces.getAbsolutePath());
		} catch (Exception e) {
			// Not a link
		}
		if (!workspaces.exists() || (currentTarget != null && !currentTarget.equals(workspacesTarget))) {
			try {
				workspaces.delete(); // a dangling link, or a link to the other folder
				Os.symlink(workspacesTarget, workspaces.getAbsolutePath());
			} catch (Exception e) {
				Log.w(TAG, "Could not link ~/.vsworkspaces", e);
			}
		}

		// ~/storage -> shared storage (like termux-setup-storage)
		File storage = new File(home, "storage");
		if (!storage.exists()) {
			try {
				Os.symlink(Environment.getExternalStorageDirectory().getAbsolutePath(), storage.getAbsolutePath());
			} catch (Exception e) {
				Log.w(TAG, "Could not link ~/storage", e);
			}
		}
	}

	/**
	 * The remote (machine) settings of VS Code. On each launch, the app sets the ones that
	 * depend on its installation (the directory of the native libraries changes with each
	 * update); the defaults for tablets are only added when missing.
	 *
	 * Android 10+ forbids executing the files of the app's data directory: the terminal
	 * profiles run the system shell or the system linker, and git is a script of the APK
	 * (lib/<abi>/libtermuxgit.so, see android/runtime/termux-git.sh).
	 */
	private static void updateMachineSettings(Context context) throws IOException {
		File file = new File(VsDroid.serverDataDir(context), "data/Machine/settings.json");
		org.json.JSONObject settings;
		try {
			settings = file.exists() ? new org.json.JSONObject(readFile(file)) : new org.json.JSONObject();
		} catch (org.json.JSONException e) {
			// Edited by hand (with comments...): leave it alone
			Log.w(TAG, "Not updating " + file + ": " + e.getMessage());
			return;
		}
		String prefix = VsDroid.prefix(context).getAbsolutePath();
		try {
			org.json.JSONObject profiles = settings.optJSONObject("terminal.integrated.profiles.linux");
			if (profiles == null) {
				profiles = new org.json.JSONObject();
			}
			profiles.put("Termux", new org.json.JSONObject()
				.put("path", "/system/bin/sh")
				.put("args", new org.json.JSONArray().put(prefix + "/bin/termux-shell"))
				.put("icon", "terminal-linux"));
			profiles.put("bash", new org.json.JSONObject()
				.put("path", "/system/bin/linker64")
				.put("args", new org.json.JSONArray().put(prefix + "/bin/bash").put("-l"))
				.put("icon", "terminal-bash"));
			profiles.put("sh", new org.json.JSONObject().put("path", "/system/bin/sh").put("icon", "terminal"));
			settings.put("terminal.integrated.profiles.linux", profiles);
			settings.put("git.path", VsDroid.nativeExecutable(context, "libtermuxgit.so").getAbsolutePath());
			// C/C++: the clangd extension (Open VSX: llvm-vs-code-extensions.vscode-clangd) with
			// the clangd of Termux (see android/runtime/termux-clangd.sh). Its own download of
			// clangd is built for the C library of Linux, which Android doesn't have.
			settings.put("clangd.path", VsDroid.nativeExecutable(context, "libtermuxclangd.so").getAbsolutePath());
			settings.put("clangd.checkUpdates", false);

			// The app sends the shortcuts as the keys of a US keyboard (MainActivity#shortcutByLetter):
			// the web workbench would otherwise guess the layout from the language of the device
			settings.put("keyboard.layout", "us");
			// ...and from their key code only (KeyboardEvent.keyCode, the key code of Android):
			// the position (KeyboardEvent.code) and the character (KeyboardEvent.key) that the
			// browser gives follow the layout of the physical keyboard (Ctrl+Z read as Ctrl+W
			// on AZERTY, which closes the editor)
			settings.put("keyboard.dispatch", "keyCode");

			// GitHub sign-in (also for Copilot): this build has no client secret for the
			// browser sign-in, and the device code sign-in (a code to enter on
			// github.com/login/device) only works in the extension host of the server, not in
			// the one of the browser where the extension runs by default in the web workbench
			org.json.JSONObject extensionKinds = settings.optJSONObject("remote.extensionKind");
			if (extensionKinds == null) {
				extensionKinds = new org.json.JSONObject();
			}
			extensionKinds.put("vscode.github-authentication", new org.json.JSONArray().put("workspace"));
			settings.put("remote.extensionKind", extensionKinds);
			settings.put("github-authentication.preferDeviceCodeFlow", true);

			// Chat: the Copilot SDK harness (Agent Host) needs native runtimes of the Copilot SDK
			// that are not published for Android (@microsoft/copilot-sdk-<platform>-<arch>, built
			// for the C libraries of Linux): new chats use the local harness, the agent mode of
			// the Copilot Chat extension, which runs in the extension host
			settings.put("chat.defaultToCopilotHarness", false);
			settings.put("chat.editor.preferCopilotHarness", false);

			// The web workbench defaults to a light theme: dark by default, as long as the
			// theme is not set here (choosing a theme writes it here, where it is defined)
			putIfMissing(settings, "workbench.colorTheme", "Dark 2026");

			putIfMissing(settings, "terminal.integrated.defaultProfile.linux", "Termux");
			putIfMissing(settings, "terminal.integrated.fontSize", 15);
			putIfMissing(settings, "editor.fontSize", 15);
			putIfMissing(settings, "editor.lineHeight", 1.5);
			putIfMissing(settings, "files.watcherExclude", new org.json.JSONObject()
				.put("**/node_modules/**", true).put("**/.git/objects/**", true));
		} catch (org.json.JSONException e) {
			throw new IOException(e);
		}
		File dir = file.getParentFile();
		if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
			throw new IOException("Could not create " + dir);
		}
		try (OutputStream out = new FileOutputStream(file)) {
			String json;
			try {
				json = settings.toString(1).replace("\\/", "/");
			} catch (org.json.JSONException e) {
				throw new IOException(e);
			}
			out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
		}
	}

	private static void putIfMissing(org.json.JSONObject object, String key, Object value) throws org.json.JSONException {
		if (!object.has(key)) {
			object.put(key, value);
		}
	}

	private static void writeIfMissing(File file, String content) throws IOException {
		if (file.exists()) {
			return;
		}
		mkdirs(file.getParentFile());
		try (OutputStream out = new FileOutputStream(file)) {
			out.write(content.getBytes(StandardCharsets.UTF_8));
		}
	}

	/** Resolves a path of the zip ("usr/...") in the staging directory, refusing path traversal. */
	private static File resolve(File staging, String name) throws IOException {
		if (!name.startsWith("usr/") && !name.equals("usr")) {
			return null;
		}
		String relative = name.equals("usr") ? "" : name.substring("usr/".length());
		for (String segment : relative.split("/")) {
			if (segment.equals("..")) {
				throw new IOException("Invalid path in the bootstrap: " + name);
			}
		}
		return relative.isEmpty() ? staging : new File(staging, relative);
	}

	private static String readFile(File file) throws IOException {
		try (InputStream in = new java.io.FileInputStream(file)) {
			return readAll(in);
		}
	}

	private static long assetLength(Context context) {
		try (AssetFileDescriptor fd = context.getAssets().openFd(ASSET)) {
			return fd.getLength();
		} catch (IOException e) {
			return -1;
		}
	}

	private static List<String> lines(InputStream in) throws IOException {
		List<String> lines = new ArrayList<>();
		BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
		String line;
		while ((line = reader.readLine()) != null) {
			if (!line.isEmpty()) {
				lines.add(line);
			}
		}
		return lines;
	}

	private static String readAll(InputStream in) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buffer = new byte[8192];
		int read;
		while ((read = in.read(buffer)) != -1) {
			out.write(buffer, 0, read);
		}
		return out.toString("UTF-8");
	}

	private static void mkdirs(File dir) throws IOException {
		if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
			throw new IOException("Could not create " + dir);
		}
	}

	/** Deletes a directory without following symlinks. */
	static void deleteRecursively(File file) {
		if (file == null) {
			return;
		}
		try {
			if (OsConstants.S_ISDIR(Os.lstat(file.getAbsolutePath()).st_mode)) {
				File[] children = file.listFiles();
				if (children != null) {
					for (File child : children) {
						deleteRecursively(child);
					}
				}
			}
		} catch (Exception e) {
			Log.w(TAG, "Could not list " + file, e);
		}
		file.delete();
	}

	private static final class CountingInputStream extends FilterInputStream {
		long count;

		CountingInputStream(InputStream in) {
			super(in);
		}

		@Override
		public int read() throws IOException {
			int b = super.read();
			if (b != -1) {
				count++;
			}
			return b;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			int read = super.read(b, off, len);
			if (read > 0) {
				count += read;
			}
			return read;
		}

		@Override
		public long skip(long n) throws IOException {
			long skipped = super.skip(n);
			count += skipped;
			return skipped;
		}
	}
}
