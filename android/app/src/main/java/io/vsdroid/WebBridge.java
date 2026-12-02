/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.Set;

/**
 * Native services for the VS Code page (clipboard, downloads, focus), exposed with a
 * WebMessage listener restricted to the origin of the local server. The page side is
 * assets/vsdroid-bridge.js.
 */
final class WebBridge implements WebViewCompat.WebMessageListener {

	interface FocusListener {
		void onEditableFocusChanged(boolean editable);
	}

	private static final String TAG = "VsDroid.Bridge";

	private final Activity activity;
	private final FocusListener focusListener;
	private String script;

	WebBridge(Activity activity, FocusListener focusListener) {
		this.activity = activity;
		this.focusListener = focusListener;
	}

	/** Installs the bridge for the given origin. Returns false if the WebView is too old. */
	boolean install(WebView webView, String origin) {
		if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
			Log.w(TAG, "WebMessageListener is not supported: update Android System WebView");
			return false;
		}
		Set<String> origins = Collections.singleton(origin);
		WebViewCompat.addWebMessageListener(webView, "vsdroid", origins, this);
		if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
			WebViewCompat.addDocumentStartJavaScript(webView, script(), origins);
		}
		return true;
	}

	/** For WebViews without DOCUMENT_START_SCRIPT: injected when the page has loaded. */
	String script() {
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

	@Override
	public void onPostMessage(WebView view, WebMessageCompat message, Uri sourceOrigin, boolean isMainFrame, JavaScriptReplyProxy replyProxy) {
		if (!isMainFrame || message.getData() == null) {
			return;
		}
		JSONObject request;
		try {
			request = new JSONObject(message.getData());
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

	private static void reply(JavaScriptReplyProxy proxy, int id, Object result, String error) {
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
			proxy.postMessage(response.toString());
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
