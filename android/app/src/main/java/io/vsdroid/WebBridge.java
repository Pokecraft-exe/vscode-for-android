/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Native services for the VS Code page (clipboard, downloads, focus). Once the page has
 * loaded, the bridge script (assets/vsdroid-bridge.js) is injected and a MessagePort is
 * sent with postWebMessage, which only delivers it to the origin of the local server.
 * Framework APIs only (no AndroidX), so that the APK also builds without Gradle.
 */
final class WebBridge {

	interface FocusListener {
		void onEditableFocusChanged(boolean editable);
	}

	private static final String TAG = "VsDroid.Bridge";

	/** Extra of the intent of a notification of the page: its id, to report the click. */
	static final String EXTRA_NOTIFICATION = "io.vsdroid.NOTIFICATION";
	private static final String NOTIFICATION_CHANNEL = "vscode";

	private final Activity activity;
	private WebMessagePort currentPort;
	private final FocusListener focusListener;
	private final Runnable devToolsListener;
	private final VirtualKeyboardListener virtualKeyboardListener;

	interface VirtualKeyboardListener {
		void onVirtualKeyboardModeChanged(String mode);
	}
	private String script;

	WebBridge(Activity activity, FocusListener focusListener, Runnable devToolsListener, VirtualKeyboardListener virtualKeyboardListener) {
		this.activity = activity;
		this.focusListener = focusListener;
		this.devToolsListener = devToolsListener;
		this.virtualKeyboardListener = virtualKeyboardListener;
	}

	/** Injects the bridge in the page that has loaded, if it comes from the given origin. */
	void attach(WebView webView, String origin) {
		webView.evaluateJavascript(script(), ignored -> {
			WebMessagePort[] ports = webView.createWebMessageChannel();
			WebMessagePort port = ports[0];
			currentPort = port;
			port.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
				@Override
				public void onMessage(WebMessagePort p, WebMessage message) {
					handle(p, message.getData());
				}
			});
			webView.postWebMessage(new WebMessage("vsdroid:init", new WebMessagePort[] { ports[1] }), Uri.parse(origin));
		});
	}

	private String script() {
		if (script == null) {
			try (InputStream in = activity.getAssets().open("vsdroid-bridge.js")) {
				java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
				byte[] buffer = new byte[8192];
				int read;
				while ((read = in.read(buffer)) != -1) {
					out.write(buffer, 0, read);
				}
				script = out.toString("UTF-8");
			} catch (Exception e) {
				Log.e(TAG, "Could not read the bridge script", e);
				script = "";
			}
		}
		return script;
	}

	private void handle(WebMessagePort replyProxy, String json) {
		if (json == null) {
			return;
		}
		JSONObject request;
		try {
			request = new JSONObject(json);
		} catch (Exception e) {
			return;
		}
		int id = request.optInt("id", -1);
		String type = request.optString("type");
		try {
			switch (type) {
				case "clipboard.readText": {
					ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
					String text = "";
					if (clipboard.hasPrimaryClip() && clipboard.getPrimaryClip().getItemCount() > 0) {
						CharSequence value = clipboard.getPrimaryClip().getItemAt(0).coerceToText(activity);
						text = value != null ? value.toString() : "";
					}
					reply(replyProxy, id, text, null);
					break;
				}
				case "clipboard.writeText": {
					ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
					clipboard.setPrimaryClip(ClipData.newPlainText("VS Code", request.optString("text")));
					reply(replyProxy, id, null, null);
					break;
				}
				case "download": {
					String name = sanitize(request.optString("name", "download"));
					byte[] data = Base64.decode(request.optString("data"), Base64.DEFAULT);
					new Thread(() -> {
						try {
							String saved = saveToDownloads(name, request.optString("mime", "application/octet-stream"), data);
							activity.runOnUiThread(() -> {
								Toast.makeText(activity, activity.getString(R.string.download_saved, saved), Toast.LENGTH_LONG).show();
								reply(replyProxy, id, saved, null);
							});
						} catch (Exception e) {
							Log.e(TAG, "Download failed", e);
							activity.runOnUiThread(() -> {
								Toast.makeText(activity, activity.getString(R.string.download_failed, e.getMessage()), Toast.LENGTH_LONG).show();
								reply(replyProxy, id, null, String.valueOf(e.getMessage()));
							});
						}
					}, "download").start();
					break;
				}
				case "notification.permission": {
					NotificationManager manager = (NotificationManager) activity.getSystemService(Context.NOTIFICATION_SERVICE);
					reply(replyProxy, id, manager.areNotificationsEnabled() ? "granted" : "denied", null);
					break;
				}
				case "notification.show":
					showNotification(request.optInt("nid"), request.optString("title"), request.optString("body"), request.optBoolean("sticky"));
					reply(replyProxy, id, null, null);
					break;
				case "notification.close":
					((NotificationManager) activity.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(request.optInt("nid"));
					break;
				case "devtools.toggle":
					devToolsListener.run();
					break;
				case "keyboard.virtual":
					virtualKeyboardListener.onVirtualKeyboardModeChanged(request.optString("mode", "auto"));
					break;
				case "focus":
					focusListener.onEditableFocusChanged(request.optBoolean("editable"));
					break;
				default:
					if (id >= 0) {
						reply(replyProxy, id, null, "Unknown request " + type);
					}
			}
		} catch (Exception e) {
			Log.e(TAG, "Request " + type + " failed", e);
			reply(replyProxy, id, null, String.valueOf(e.getMessage()));
		}
	}

	/** A notification of VS Code (Notification API of the page) as an Android notification. */
	private void showNotification(int nid, String title, String body, boolean sticky) {
		NotificationManager manager = (NotificationManager) activity.getSystemService(Context.NOTIFICATION_SERVICE);
		Notification.Builder builder;
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			NotificationChannel channel = new NotificationChannel(NOTIFICATION_CHANNEL,
				activity.getString(R.string.notification_channel_vscode), NotificationManager.IMPORTANCE_HIGH);
			manager.createNotificationChannel(channel);
			builder = new Notification.Builder(activity, NOTIFICATION_CHANNEL);
		} else {
			builder = legacyBuilder();
		}
		Intent intent = new Intent(activity, MainActivity.class)
			.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
			.putExtra(EXTRA_NOTIFICATION, nid);
		int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
		builder
			.setSmallIcon(android.R.drawable.ic_dialog_info)
			.setContentTitle(title)
			.setContentText(body)
			.setStyle(new Notification.BigTextStyle().bigText(body))
			.setContentIntent(PendingIntent.getActivity(activity, nid, intent, flags))
			.setAutoCancel(true)
			.setOngoing(false);
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
			legacyPriority(builder);
		}
		manager.notify(nid, builder.build());
	}

	@SuppressWarnings("deprecation")
	private Notification.Builder legacyBuilder() {
		return new Notification.Builder(activity);
	}

	@SuppressWarnings("deprecation")
	private static void legacyPriority(Notification.Builder builder) {
		builder.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
	}

	/** The user tapped a notification of the page: reports the click to it. */
	void notificationClicked(int nid) {
		WebMessagePort port = currentPort;
		if (port == null) {
			return;
		}
		try {
			port.postMessage(new WebMessage(new JSONObject().put("event", "notification.click").put("nid", nid).toString()));
		} catch (Exception e) {
			Log.w(TAG, "Could not report the click of a notification", e);
		}
	}

	private static void reply(WebMessagePort proxy, int id, Object result, String error) {
		if (id < 0) {
			return;
		}
		try {
			JSONObject response = new JSONObject();
			response.put("id", id);
			if (error != null) {
				response.put("error", error);
			} else {
				response.put("result", result == null ? JSONObject.NULL : result);
			}
			proxy.postMessage(new WebMessage(response.toString()));
		} catch (Exception e) {
			Log.e(TAG, "Could not reply", e);
		}
	}

	private static String sanitize(String name) {
		String clean = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
		return clean.isEmpty() ? "download" : clean;
	}

	/** Saves a file in the shared Downloads folder. Returns its name. */
	String saveToDownloads(String name, String mime, byte[] data) throws Exception {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			ContentValues values = new ContentValues();
			values.put(MediaStore.Downloads.DISPLAY_NAME, name);
			values.put(MediaStore.Downloads.MIME_TYPE, mime);
			values.put(MediaStore.Downloads.IS_PENDING, 1);
			Uri uri = activity.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
			if (uri == null) {
				throw new IllegalStateException("MediaStore refused the file");
			}
			try (OutputStream out = activity.getContentResolver().openOutputStream(uri)) {
				out.write(data);
			}
			values.clear();
			values.put(MediaStore.Downloads.IS_PENDING, 0);
			activity.getContentResolver().update(uri, values, null, null);
			return name;
		}
		File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
		dir.mkdirs();
		File file = new File(dir, name);
		String base = name;
		String extension = "";
		int dot = name.lastIndexOf('.');
		if (dot > 0) {
			base = name.substring(0, dot);
			extension = name.substring(dot);
		}
		for (int i = 1; file.exists(); i++) {
			file = new File(dir, base + " (" + i + ")" + extension);
		}
		try (OutputStream out = new FileOutputStream(file)) {
			out.write(data);
		}
		return file.getName();
	}
}
