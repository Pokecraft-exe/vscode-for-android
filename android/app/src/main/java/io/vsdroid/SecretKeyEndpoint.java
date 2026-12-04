/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.content.Context;
import android.net.Uri;
import android.system.Os;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;

/**
 * Lets VS Code keep its secrets (GitHub sign-in...) across restarts.
 *
 * Without the "vscode-secret-key-path" cookie, the web workbench keeps the secrets in memory
 * only (see src/vs/code/browser/workbench/workbench.ts). With it, it stores them in the browser
 * storage, encrypted with AES-GCM keys derived from a 256-bit key that it fetches with a POST to
 * that path. The app answers that request itself (the server has no such endpoint): the key is
 * in a private file of the app, apart from the encrypted secrets of the WebView.
 */
final class SecretKeyEndpoint {

	static final String PATH = "/vsdroid/secret-key";
	private static final String TAG = "VsDroid.Secrets";
	private static final int KEY_BYTES = 32;

	private SecretKeyEndpoint() {
	}

	/** Sets the cookie that makes the workbench store its secrets encrypted. Call before loading it. */
	static void setCookie(int port) {
		CookieManager cookies = CookieManager.getInstance();
		cookies.setCookie("http://127.0.0.1:" + port, "vscode-secret-key-path=" + PATH + "; Path=/; Max-Age=315360000");
		cookies.flush();
	}

	/** Answers the POST of the workbench for the key, on the origin of the server. */
	static WebResourceResponse intercept(Context context, WebResourceRequest request, int port) {
		Uri url = request.getUrl();
		if (port <= 0 || url.getPort() != port || !"127.0.0.1".equals(url.getHost()) || !PATH.equals(url.getPath())
			|| !"POST".equalsIgnoreCase(request.getMethod())) {
			return null;
		}
		Map<String, String> headers = new HashMap<>();
		headers.put("Cache-Control", "no-store");
		try {
			return new WebResourceResponse("application/octet-stream", null, 200, "OK", headers, new ByteArrayInputStream(key(context)));
		} catch (Exception e) {
			Log.e(TAG, "Could not read the secret key", e);
			return new WebResourceResponse("text/plain", "utf-8", 500, "Internal Server Error", headers, new ByteArrayInputStream(new byte[0]));
		}
	}

	private static synchronized byte[] key(Context context) throws Exception {
		File file = new File(context.getFilesDir(), ".vsdroid-secret-key");
		if (file.length() == KEY_BYTES) {
			byte[] key = new byte[KEY_BYTES];
			try (InputStream in = new FileInputStream(file)) {
				int offset = 0;
				while (offset < KEY_BYTES) {
					int read = in.read(key, offset, KEY_BYTES - offset);
					if (read < 0) {
						throw new IllegalStateException("Truncated key");
					}
					offset += read;
				}
			}
			return key;
		}
		byte[] key = new byte[KEY_BYTES];
		new SecureRandom().nextBytes(key);
		try (OutputStream out = new FileOutputStream(file)) {
			out.write(key);
		}
		Os.chmod(file.getAbsolutePath(), 0600);
		return key;
	}
}
