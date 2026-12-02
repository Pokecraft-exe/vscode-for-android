/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Serves the content of VS Code webviews (markdown preview, extension webviews...)
 * from the local server instead of https://&lt;hash&gt;.vscode-cdn.net, so that they
 * work offline. The webviews keep their own secure origin per webview: only the
 * network request is answered by the app.
 */
final class WebviewContent {

	private static final String CDN_SUFFIX = ".vscode-cdn.net";
	private static final String PRE_PATH = "/out/vs/workbench/contrib/webview/browser/pre/";

	private WebviewContent() {
	}

	static WebResourceResponse intercept(Context context, Uri url) {
		String host = url.getHost();
		String path = url.getPath();
		if (host == null || path == null || !"https".equals(url.getScheme()) || !host.endsWith(CDN_SUFFIX)) {
			return null;
		}
		int index = path.indexOf(PRE_PATH);
		if (index < 0) {
			return null;
		}
		String relative = path.substring(index + PRE_PATH.length());
		if (relative.isEmpty() || relative.contains("..") || relative.contains("/")) {
			return notFound();
		}
		File pre = new File(VsDroid.serverDir(context), PRE_PATH.substring(1));
		File file = new File(pre, relative);
		if (!file.isFile()) {
			return notFound();
		}
		try {
			Map<String, String> headers = new HashMap<>();
			headers.put("Cache-Control", "no-cache");
			headers.put("Access-Control-Allow-Origin", "*");
			if (relative.equals("service-worker.js")) {
				headers.put("Service-Worker-Allowed", "/");
			}
			return new WebResourceResponse(mimeType(relative), "utf-8", 200, "OK", headers, new FileInputStream(file));
		} catch (Exception e) {
			return notFound();
		}
	}

	private static WebResourceResponse notFound() {
		return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), new ByteArrayInputStream(new byte[0]));
	}

	private static String mimeType(String name) {
		if (name.endsWith(".html")) {
			return "text/html";
		} else if (name.endsWith(".js")) {
			return "application/javascript";
		} else if (name.endsWith(".css")) {
			return "text/css";
		} else if (name.endsWith(".svg")) {
			return "image/svg+xml";
		} else if (name.endsWith(".json")) {
			return "application/json";
		}
		return "application/octet-stream";
	}
}
