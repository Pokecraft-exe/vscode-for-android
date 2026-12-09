/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.FileObserver;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * "Open with VS Code" from a file manager (any file or folder): the file is opened where it
 * is when the server can read it (a path of the storage, of Termux...), otherwise a copy is
 * opened, written back to the file manager's file when it is saved in VS Code.
 */
final class FileOpener {
	private static final String TAG = "VsDroid";

	/** What to open: a folder, or a file. */
	static final class Target {
		final String path;
		final boolean isFolder;

		Target(String path, boolean isFolder) {
			this.path = path;
			this.isFolder = isFolder;
		}
	}

	/** The copies being edited, written back when saved (kept alive with the app's process). */
	private static final Map<String, FileObserver> observers = new HashMap<>();

	private FileOpener() {
	}

	static boolean isOpenIntent(Intent intent) {
		return intent != null && intent.getData() != null
			&& (Intent.ACTION_VIEW.equals(intent.getAction()) || Intent.ACTION_EDIT.equals(intent.getAction()));
	}

	/** Resolves the file of the intent (reads it when it must be copied: not on the UI thread). */
	static Target resolve(Context context, Intent intent) {
		Uri uri = intent.getData();
		String path = pathOf(context, uri);
		if (path != null) {
			File file = new File(path);
			if (file.isDirectory()) {
				return new Target(file.getAbsolutePath(), true);
			}
			if (file.canRead()) {
				return new Target(file.getAbsolutePath(), false);
			}
		}
		if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
			return null;
		}
		try {
			boolean writable = (intent.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0;
			return new Target(copy(context, uri, writable).getAbsolutePath(), false);
		} catch (IOException | RuntimeException e) {
			Log.w(TAG, "Could not open " + uri, e);
			return null;
		}
	}

	/** The path of a content of the storage or of Termux, if the provider tells it. */
	private static String pathOf(Context context, Uri uri) {
		if (ContentResolver.SCHEME_FILE.equals(uri.getScheme())) {
			return uri.getPath();
		}
		if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
			return null;
		}
		String authority = uri.getAuthority();
		try {
			if (DocumentsContract.isDocumentUri(context, uri)) {
				String id = DocumentsContract.getDocumentId(uri);
				if ("com.android.externalstorage.documents".equals(authority)) {
					// "primary:Download/file.txt", "home:file.txt" (Documents), "1234-ABCD:file.txt" (SD card)
					int colon = id.indexOf(':');
					String volume = colon < 0 ? id : id.substring(0, colon);
					String rest = colon < 0 ? "" : id.substring(colon + 1);
					String root;
					if ("primary".equals(volume)) {
						root = Environment.getExternalStorageDirectory().getPath();
					} else if ("home".equals(volume)) {
						root = Environment.getExternalStorageDirectory().getPath() + "/Documents";
					} else {
						root = "/storage/" + volume;
					}
					return rest.isEmpty() ? root : root + "/" + rest;
				}
				if (id.startsWith("raw:")) {
					// Downloads
					return id.substring(4);
				}
				if (id.startsWith("/")) {
					// Termux (com.termux.documents) and other providers of paths
					return id;
				}
			}
		} catch (RuntimeException e) {
			Log.w(TAG, "Not a document: " + uri, e);
		}
		// Media and many file managers still give the path in the "_data" column
		String data = queryString(context, uri, "_data");
		if (data != null && data.startsWith("/")) {
			return data;
		}
		// File providers of file managers: .../storage/emulated/0/... or .../root/storage/...
		String path = uri.getPath();
		if (path != null) {
			for (String marker : new String[] { "/storage/", "/sdcard/", "/data/data/com.termux/" }) {
				int index = path.indexOf(marker);
				if (index >= 0 && new File(path.substring(index)).exists()) {
					return path.substring(index);
				}
			}
		}
		return null;
	}

	private static String queryString(Context context, Uri uri, String column) {
		try (Cursor cursor = context.getContentResolver().query(uri, new String[] { column }, null, null, null)) {
			if (cursor != null && cursor.moveToFirst()) {
				int index = cursor.getColumnIndex(column);
				return index >= 0 ? cursor.getString(index) : null;
			}
		} catch (RuntimeException e) {
			// The provider doesn't have this column
		}
		return null;
	}

	/** Copies the content to the app's cache, and writes it back when it is saved (if allowed). */
	private static File copy(Context context, Uri uri, boolean writable) throws IOException {
		String name = queryString(context, uri, OpenableColumns.DISPLAY_NAME);
		if (name == null || name.isEmpty()) {
			name = uri.getLastPathSegment() != null ? new File(uri.getLastPathSegment()).getName() : "file";
		}
		String fileName = name.replace('/', '_');
		File dir = new File(context.getCacheDir(), "opened/" + Integer.toHexString(uri.toString().hashCode()));
		if (!dir.isDirectory() && !dir.mkdirs()) {
			throw new IOException("Could not create " + dir);
		}
		File file = new File(dir, fileName);
		// A previous copy (read-only if it could not be saved back)
		file.delete();
		try (InputStream in = context.getContentResolver().openInputStream(uri);
			OutputStream out = new FileOutputStream(file)) {
			if (in == null) {
				throw new IOException("No content: " + uri);
			}
			pipe(in, out);
		}
		if (!writable) {
			file.setWritable(false);
			return file;
		}
		ContentResolver resolver = context.getContentResolver();
		synchronized (observers) {
			FileObserver observer = new FileObserver(dir.getPath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
				@Override
				public void onEvent(int event, String path) {
					if (!fileName.equals(path)) {
						return;
					}
					try (InputStream in = new FileInputStream(file);
						OutputStream out = resolver.openOutputStream(uri, "wt")) {
						if (out != null) {
							pipe(in, out);
						}
					} catch (IOException | RuntimeException e) {
						Log.w(TAG, "Could not save " + uri, e);
					}
				}
			};
			FileObserver previous = observers.put(dir.getPath(), observer);
			if (previous != null) {
				previous.stopWatching();
			}
			observer.startWatching();
		}
		return file;
	}

	private static void pipe(InputStream in, OutputStream out) throws IOException {
		byte[] buffer = new byte[64 * 1024];
		int n;
		while ((n = in.read(buffer)) > 0) {
			out.write(buffer, 0, n);
		}
	}
}
