/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Runs the VS Code server (Node.js, from the app's prefix) in a foreground service,
 * so that it keeps running (terminals, builds...) while VS Code is in the background.
 */
public final class ServerService extends Service {

	private static final String TAG = "VsDroid.Server";
	private static final String CHANNEL_ID = "server";
	private static final int NOTIFICATION_ID = 1;
	private static final String ACTION_STOP = "io.vsdroid.STOP";

	public enum State { STOPPED, STARTING, RUNNING, FAILED }

	public interface Listener {
		void onServerStateChanged(State state, int port, String token, int exitCode);
	}

	private static final List<Listener> listeners = new CopyOnWriteArrayList<>();
	private static volatile State state = State.STOPPED;
	private static volatile int port = -1;
	private static volatile String token;
	private static volatile int exitCode;

	private final Handler main = new Handler(Looper.getMainLooper());
	private Process process;

	public static void addListener(Listener listener) {
		listeners.add(listener);
		listener.onServerStateChanged(state, port, token, exitCode);
	}

	public static void removeListener(Listener listener) {
		listeners.remove(listener);
	}

	public static State getState() {
		return state;
	}

	public static void start(Context context) {
		Intent intent = new Intent(context, ServerService.class);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			context.startForegroundService(intent);
		} else {
			context.startService(intent);
		}
	}

	public static void stop(Context context) {
		context.stopService(new Intent(context, ServerService.class));
	}

	@Override
	public IBinder onBind(Intent intent) {
		return null;
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		if (intent != null && ACTION_STOP.equals(intent.getAction())) {
			stopSelf();
			return START_NOT_STICKY;
		}
		if (Build.VERSION.SDK_INT >= 34) {
			startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
		} else {
			startForeground(NOTIFICATION_ID, buildNotification());
		}
		if (process == null && state != State.STARTING) {
			new Thread(this::run, "vscode-server").start();
		}
		return START_STICKY;
	}

	@Override
	public void onDestroy() {
		Process p = process;
		process = null;
		if (p != null) {
			// The server and everything it started (extension hosts, terminals, language
			// servers...): stopping only Node.js would leave them running
			int pid = pidOf(p);
			if (pid > 0) {
				killTree(pid);
			} else {
				p.destroy();
			}
		}
		setState(State.STOPPED, port, token, 0);
		super.onDestroy();
	}

	/** VS Code was swiped away from the recent apps: the server stops with it. */
	@Override
	public void onTaskRemoved(Intent rootIntent) {
		// Keeps running (stopped by "Quit" when leaving VS Code, or from the notification)
		super.onTaskRemoved(rootIntent);
	}

	private static int pidOf(Process p) {
		try {
			java.lang.reflect.Field field = p.getClass().getDeclaredField("pid");
			field.setAccessible(true);
			return field.getInt(p);
		} catch (Exception e) {
			return -1;
		}
	}

	/**
	 * Stops a process and its descendants (found with the parent pids of /proc), not the
	 * other processes of the Android user: in a Termux module, it is shared with Termux.
	 */
	private static void killTree(int rootPid) {
		java.util.Map<Integer, List<Integer>> children = new java.util.HashMap<>();
		File[] entries = new File("/proc").listFiles();
		if (entries != null) {
			for (File entry : entries) {
				int pid;
				try {
					pid = Integer.parseInt(entry.getName());
				} catch (NumberFormatException e) {
					continue;
				}
				try {
					// /proc/<pid>/stat: "pid (name) state ppid ...", the name may contain spaces
					String stat = new String(readBytes(new File(entry, "stat")), StandardCharsets.UTF_8);
					String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
					int ppid = Integer.parseInt(fields[1]);
					children.computeIfAbsent(ppid, k -> new ArrayList<>()).add(pid);
				} catch (Exception e) {
					// Process gone, or of another user
				}
			}
		}
		List<Integer> tree = new ArrayList<>();
		java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
		queue.add(rootPid);
		while (!queue.isEmpty()) {
			int pid = queue.poll();
			tree.add(pid);
			List<Integer> descendants = children.get(pid);
			if (descendants != null) {
				queue.addAll(descendants);
			}
		}
		for (int pid : tree) {
			signal(pid, android.system.OsConstants.SIGTERM);
		}
		// Then SIGKILL for the processes that are still there (in the background)
		new Thread(() -> {
			try {
				Thread.sleep(2000);
			} catch (InterruptedException e) {
				return;
			}
			for (int pid : tree) {
				if (new File("/proc/" + pid).exists()) {
					signal(pid, android.system.OsConstants.SIGKILL);
				}
			}
		}, "vscode-server-stop").start();
	}

	private static void signal(int pid, int signal) {
		try {
			android.system.Os.kill(pid, signal);
		} catch (Exception e) {
			// Already gone
		}
	}

	private void run() {
		setState(State.STARTING, -1, null, 0);
		try {
			String serverToken = loadToken();
			int serverPort = VsDroid.DEFAULT_PORT;
			killStaleServer();

			File home = VsDroid.home(this);
			File prefix = VsDroid.prefix(this);
			File server = VsDroid.serverDir(this);

			List<String> command = new ArrayList<>();
			// From the APK: Android 10+ forbids executing the files of the data directory
			command.add(VsDroid.nativeExecutable(this, "libnode.so").getAbsolutePath());
			command.add(new File(server, "out/server-main.js").getAbsolutePath());
			command.add("--host");
			command.add("127.0.0.1");
			command.add("--port");
			command.add(String.valueOf(serverPort));
			command.add("--connection-token-file");
			command.add(VsDroid.tokenFile(this).getAbsolutePath());
			command.add("--server-data-dir");
			command.add(VsDroid.serverDataDir(this).getAbsolutePath());
			command.add("--default-folder");
			command.add(VsDroid.defaultFolder(this).getAbsolutePath());
			command.add("--accept-server-license-terms");
			command.add("--telemetry-level");
			command.add("off");

			File log = VsDroid.logFile(this);
			if (log.exists() && log.length() > 0) {
				log.renameTo(new File(log.getPath() + ".1"));
			}

			ProcessBuilder builder = new ProcessBuilder(command)
				.directory(home)
				.redirectErrorStream(true)
				.redirectOutput(log);
			builder.environment().clear();
			builder.environment().putAll(VsDroid.environment(this));

			Log.i(TAG, "Starting " + command);
			Process started = builder.start();
			process = started;
			writePid(started);

			if (waitForPort(serverPort, 120_000)) {
				setState(State.RUNNING, serverPort, serverToken, 0);
			}

			int code = started.waitFor();
			Log.i(TAG, "Server exited with " + code);
			if (process != null) {
				// Not stopped by onDestroy
				process = null;
				setState(State.FAILED, -1, null, code);
				main.post(this::stopSelf);
			}
		} catch (Exception e) {
			Log.e(TAG, "Server failed", e);
			process = null;
			setState(State.FAILED, -1, null, -1);
			main.post(this::stopSelf);
		}
	}

	private boolean waitForPort(int serverPort, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			Process p = process;
			if (p == null || !isAlive(p)) {
				return false;
			}
			try (Socket socket = new Socket()) {
				socket.connect(new InetSocketAddress("127.0.0.1", serverPort), 500);
				return true;
			} catch (IOException e) {
				Thread.sleep(250);
			}
		}
		return false;
	}

	private static boolean isAlive(Process p) {
		try {
			p.exitValue();
			return false;
		} catch (IllegalThreadStateException e) {
			return true;
		}
	}

	/** The token persists, so that the browser keeps its cookie between launches. */
	private String loadToken() throws IOException {
		File file = VsDroid.tokenFile(this);
		if (file.exists()) {
			String existing = new String(readBytes(file), StandardCharsets.UTF_8).trim();
			if (existing.matches("[0-9a-f]{32,}")) {
				return existing;
			}
		}
		byte[] random = new byte[24];
		new SecureRandom().nextBytes(random);
		StringBuilder hex = new StringBuilder();
		for (byte b : random) {
			hex.append(String.format("%02x", b));
		}
		try (OutputStream out = new FileOutputStream(file)) {
			out.write(hex.toString().getBytes(StandardCharsets.UTF_8));
		}
		try {
			android.system.Os.chmod(file.getAbsolutePath(), 0600);
		} catch (android.system.ErrnoException e) {
			Log.w(TAG, "Could not protect the token file", e);
		}
		return hex.toString();
	}

	private static byte[] readBytes(File file) throws IOException {
		try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
			byte[] data = new byte[(int) file.length()];
			int offset = 0;
			while (offset < data.length) {
				int read = in.read(data, offset, data.length - offset);
				if (read < 0) {
					break;
				}
				offset += read;
			}
			return data;
		}
	}

	private File pidFile() {
		return new File(VsDroid.filesDir(this), ".vsdroid-server.pid");
	}

	private void writePid(Process p) {
		try {
			int pid = pidOf(p);
			if (pid <= 0) {
				return;
			}
			try (OutputStream out = new FileOutputStream(pidFile())) {
				out.write(String.valueOf(pid).getBytes(StandardCharsets.UTF_8));
			}
		} catch (Exception e) {
			Log.w(TAG, "Could not record the server pid", e);
		}
	}

	/** A server left by a previous instance of the app would hold the port. */
	private void killStaleServer() {
		File file = pidFile();
		if (!file.exists()) {
			return;
		}
		try {
			int pid = Integer.parseInt(new String(readBytes(file), StandardCharsets.UTF_8).trim());
			File cmdline = new File("/proc/" + pid + "/cmdline");
			if (cmdline.exists() && new String(readBytes(cmdline), StandardCharsets.UTF_8).contains("server-main.js")) {
				Log.i(TAG, "Stopping the stale server " + pid);
				android.os.Process.killProcess(pid);
				Thread.sleep(500);
			}
		} catch (Exception e) {
			Log.w(TAG, "Could not stop the stale server", e);
		}
		file.delete();
	}

	private void setState(State newState, int newPort, String newToken, int newExitCode) {
		state = newState;
		port = newPort;
		token = newToken;
		exitCode = newExitCode;
		main.post(() -> {
			for (Listener listener : listeners) {
				listener.onServerStateChanged(newState, newPort, newToken, newExitCode);
			}
		});
	}

	@SuppressWarnings("deprecation")
	private Notification.Builder legacyBuilder() {
		return new Notification.Builder(this);
	}

	private Notification buildNotification() {
		NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
		Notification.Builder builder;
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			NotificationChannel channel = new NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW);
			channel.setShowBadge(false);
			nm.createNotificationChannel(channel);
			builder = new Notification.Builder(this, CHANNEL_ID);
		} else {
			builder = legacyBuilder();
		}
		int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
		PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), flags);
		PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ServerService.class).setAction(ACTION_STOP), flags);
		return builder
			.setSmallIcon(android.R.drawable.ic_menu_edit)
			.setContentTitle(getString(R.string.notification_title))
			.setContentText(getString(R.string.notification_text))
			.setContentIntent(open)
			.setOngoing(true)
			.addAction(new Notification.Action.Builder(null, getString(R.string.notification_stop), stop).build())
			.build();
	}
}
