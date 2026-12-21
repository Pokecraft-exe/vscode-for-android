/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.text.method.ScrollingMovementMethod;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.RandomAccessFile;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * VS Code for Android tablets: installs the prefix and the server on first launch,
 * starts the server (see {@link ServerService}) and shows the VS Code web client in
 * a full-screen WebView, with tablet integration (extra keys, clipboard, downloads,
 * file uploads, hardware keyboards and mice).
 */
public class MainActivity extends Activity implements ServerService.Listener, ExtraKeysView.Actions {

	private static final String TAG = "VsDroid";
	private static final int REQUEST_FILE_CHOOSER = 1;
	private static final int REQUEST_STORAGE = 2;
	private static final int REQUEST_NOTIFICATIONS = 3;
	private static final int REQUEST_TERMUX = 4;

	private VsWebView webView;
	private ExtraKeysView extraKeys;
	private View overlay;
	private ProgressBar progress;
	private TextView status;
	private TextView logView;
	private Button retryButton;
	private Button logsButton;

	private WebBridge bridge;
	private TermuxBridge termux;
	private ValueCallback<Uri[]> fileChooserCallback;
	private int serverPort = -1;
	private String serverToken;
	private boolean pageLoaded;
	private boolean imeVisible;
	private boolean fullscreen;
	private long lastBackPress;
	private boolean quitRequested;
	/** The page of a window opened by VS Code (WindowActivity), null in the main window. */
	private String windowUrl;
	static final String EXTRA_WINDOW_URL = "io.vsdroid.WINDOW_URL";
	private String pendingFolder;
	private String pendingFile;

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		buildLayout();
		applyVirtualKeyboardMode();

		if (!VsDroid.isSupportedLocation(this)) {
			showError(getString(R.string.unsupported_user, VsDroid.filesDir(this).getPath()), false);
			return;
		}

		windowUrl = getIntent().getStringExtra(EXTRA_WINDOW_URL);
		if (windowUrl != null) {
			// Another window of VS Code (File > New Window...): the server is already running
			startServer();
			return;
		}
		openFromIntent(getIntent());
		requestStoragePermission();
		install();
	}

	/**
	 * Opens a workbench page (New Window, Open Folder in a new window...) in a window of its
	 * own: a new task, next to this one in split screen or as another window in DeX.
	 */
	private void openWindow(Uri uri) {
		Intent intent = new Intent(this, WindowActivity.class)
			.putExtra(EXTRA_WINDOW_URL, uri.toString())
			.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
				| Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
		startActivity(intent);
	}

	/** The page of this window, on the current port of the server (it changes on restarts). */
	private String windowUrlForServer() {
		Uri uri = Uri.parse(windowUrl);
		Uri.Builder builder = uri.buildUpon().encodedAuthority("127.0.0.1:" + serverPort).clearQuery();
		for (String name : uri.getQueryParameterNames()) {
			if (!"tkn".equals(name)) {
				builder.appendQueryParameter(name, uri.getQueryParameter(name));
			}
		}
		return builder.appendQueryParameter("tkn", serverToken).build().toString();
	}

	@Override
	protected void onNewIntent(Intent intent) {
		super.onNewIntent(intent);
		int notification = intent.getIntExtra(WebBridge.EXTRA_NOTIFICATION, 0);
		if (notification != 0 && bridge != null) {
			// A notification of VS Code was tapped (an agent finished...): VS Code shows what it is about
			bridge.notificationClicked(notification);
			return;
		}
		openFromIntent(intent);
	}

	/**
	 * "Open with VS Code" from a file manager: a folder is opened as the workspace (the
	 * workbench is reloaded), a file in an editor of the current window.
	 */
	private void openFromIntent(Intent intent) {
		if (!FileOpener.isOpenIntent(intent)) {
			return;
		}
		new Thread(() -> {
			FileOpener.Target target = FileOpener.resolve(this, intent);
			runOnUiThread(() -> {
				if (target == null) {
					Toast.makeText(this, R.string.open_file_failed, Toast.LENGTH_LONG).show();
					return;
				}
				String folder = target.isFolder ? target.path : (pageLoaded ? currentFolder() : pendingFolder);
				String file = target.isFolder ? null : target.path;
				if (file != null && pageLoaded && serverPort > 0) {
					openInWorkbench(file);
				} else if (serverPort > 0 && webView != null) {
					loadWorkbench(folder, file);
				} else {
					pendingFolder = folder;
					pendingFile = file;
				}
			});
		}, "open-file").start();
	}

	/**
	 * Opens a file in an editor of the loaded workbench (vscodeOpenFile, see
	 * src/vs/code/browser/workbench/workbench.ts), or reloads it with the file (older server).
	 */
	private void openInWorkbench(String file) {
		String uri = remoteUri(file);
		String script = "typeof vscodeOpenFile === 'function' ? (vscodeOpenFile(" + org.json.JSONObject.quote(uri) + "), true) : false";
		webView.evaluateJavascript(script, result -> {
			if (!"true".equals(result)) {
				loadWorkbench(currentFolder(), file);
			}
		});
	}

	/** The URI of a file of the server in the workbench. */
	private String remoteUri(String file) {
		return new Uri.Builder().scheme("vscode-remote").encodedAuthority("127.0.0.1:" + serverPort)
			.path(file).build().toString();
	}

	/** The folder of the loaded workbench (the "folder" parameter of its URL). */
	private String currentFolder() {
		String url = webView != null ? webView.getUrl() : null;
		return url != null ? Uri.parse(url).getQueryParameter("folder") : null;
	}

	@Override
	protected void onDestroy() {
		ServerService.removeListener(this);
		if (isFinishing() && quitRequested) {
			// "Quit" in the dialog of the back button: the server stops too. Otherwise (window
			// closed, removed from the recent apps...) it keeps running, stopped from its
			// notification, so that VS Code opens again where it was
			ServerService.stop(this);
		}
		if (webView != null) {
			webView.destroy();
		}
		super.onDestroy();
	}

	// --- Layout ------------------------------------------------------------------------------

	private void buildLayout() {
		LinearLayout root = new LinearLayout(this);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setBackgroundColor(getColor(R.color.background));

		FrameLayout content = new FrameLayout(this);
		root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

		webView = new VsWebView(this);
		webView.setBackgroundColor(getColor(R.color.background));
		content.addView(webView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
		setupWebView();

		overlay = buildOverlay();
		content.addView(overlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

		extraKeys = new ExtraKeysView(this, webView, this);
		extraKeys.setVisibility(View.GONE);
		root.addView(extraKeys, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		webView.setModifiers(extraKeys);

		// The on-screen keyboard is visible when it hides a part of the window (adjustResize)
		root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
			Rect visible = new Rect();
			root.getWindowVisibleDisplayFrame(visible);
			int screenHeight = root.getRootView().getHeight();
			boolean visibleNow = screenHeight > 0 && screenHeight - visible.bottom > screenHeight * 0.15;
			if (visibleNow != imeVisible) {
				imeVisible = visibleNow;
				updateExtraKeys();
			}
			if (visibleNow && isVirtualKeyboardBlocked()) {
				hideKeyboard();
			}
		});

		setContentView(root);
	}

	private View buildOverlay() {
		LinearLayout box = new LinearLayout(this);
		box.setOrientation(LinearLayout.VERTICAL);
		box.setGravity(Gravity.CENTER);
		box.setBackgroundColor(getColor(R.color.background));
		int padding = dp(32);
		box.setPadding(padding, padding, padding, padding);

		TextView title = new TextView(this);
		title.setText(R.string.app_name);
		title.setTextColor(Color.WHITE);
		title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
		title.setGravity(Gravity.CENTER);
		box.addView(title);

		progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
		progress.setIndeterminate(true);
		progress.setMax(100);
		LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(dp(360), ViewGroup.LayoutParams.WRAP_CONTENT);
		progressParams.topMargin = dp(24);
		box.addView(progress, progressParams);

		status = new TextView(this);
		status.setTextColor(0xFFCCCCCC);
		status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
		status.setGravity(Gravity.CENTER);
		LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		statusParams.topMargin = dp(16);
		box.addView(status, statusParams);

		LinearLayout buttons = new LinearLayout(this);
		buttons.setOrientation(LinearLayout.HORIZONTAL);
		buttons.setGravity(Gravity.CENTER);
		retryButton = new Button(this);
		retryButton.setText(R.string.retry);
		retryButton.setVisibility(View.GONE);
		retryButton.setOnClickListener(v -> retry());
		buttons.addView(retryButton);
		logsButton = new Button(this);
		logsButton.setText(R.string.show_logs);
		logsButton.setVisibility(View.GONE);
		logsButton.setOnClickListener(v -> showLogs());
		buttons.addView(logsButton);
		LinearLayout.LayoutParams buttonsParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		buttonsParams.topMargin = dp(16);
		box.addView(buttons, buttonsParams);

		logView = new TextView(this);
		logView.setTypeface(Typeface.MONOSPACE);
		logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
		logView.setTextColor(0xFFAAAAAA);
		logView.setMovementMethod(new ScrollingMovementMethod());
		logView.setVisibility(View.GONE);
		logView.setTextIsSelectable(true);
		LinearLayout.LayoutParams logParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
		logParams.topMargin = dp(16);
		box.addView(logView, logParams);
		return box;
	}

	private void setupWebView() {
		WebSettings settings = webView.getSettings();
		settings.setJavaScriptEnabled(true);
		settings.setDomStorageEnabled(true);
		settings.setDatabaseEnabled(true);
		settings.setMediaPlaybackRequiresUserGesture(false);
		settings.setAllowFileAccess(false);
		settings.setAllowContentAccess(false);
		settings.setSupportZoom(false);
		settings.setBuiltInZoomControls(false);
		settings.setDisplayZoomControls(false);
		settings.setUseWideViewPort(true);
		settings.setLoadWithOverviewMode(false);
		// VS Code has its own zoom (Ctrl +/-): the system font scale would break the layout
		settings.setTextZoom(100);
		settings.setJavaScriptCanOpenWindowsAutomatically(true);
		// New windows (window.open: external links, the GitHub sign-in page...) are created and
		// then handed to the browser (see onCreateWindow). Without them, window.open navigated
		// the page of VS Code itself: it started to unload and closed its connection to the
		// server before the navigation was redirected to the browser, which left it disconnected.
		settings.setSupportMultipleWindows(true);
		settings.setOffscreenPreRaster(true);
		settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
		// A desktop-like user agent: tablets get the full workbench, not a mobile layout
		// (VSCodeAndroid: the workbench shows the developer tools of the app, see workbench.ts)
		settings.setUserAgentString(settings.getUserAgentString().replace(" Mobile", "").replace("; wv)", ")") + " VSCodeAndroid");

		CookieManager.getInstance().setAcceptCookie(true);
		CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
		// Chrome DevTools from a computer (chrome://inspect, with adb): VS Code and its webviews
		WebView.setWebContentsDebuggingEnabled(true);

		webView.setFocusable(true);
		webView.setFocusableInTouchMode(true);
		webView.setOverScrollMode(View.OVER_SCROLL_NEVER);

		webView.setWebViewClient(new WebViewClient() {
			@Override
			public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
				return openExternallyIfNeeded(request.getUrl());
			}

			@Override
			public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
				WebResourceResponse secretKey = SecretKeyEndpoint.intercept(MainActivity.this, request, serverPort);
				if (secretKey != null) {
					return secretKey;
				}
				return WebviewContent.intercept(MainActivity.this, request.getUrl());
			}

			@Override
			public void onPageFinished(WebView view, String url) {
				if (bridge != null && isServerUrl(Uri.parse(url))) {
					bridge.attach(view, "http://127.0.0.1:" + serverPort);
				}
				if (isServerUrl(Uri.parse(url))) {
					pageLoaded = true;
					overlay.setVisibility(View.GONE);
				}
			}

			@Override
			public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
				if (request.isForMainFrame()) {
					Log.w(TAG, "Page error: " + error.getDescription());
					pageLoaded = false;
					showStatus(getString(R.string.starting_server), true);
					view.postDelayed(() -> {
						if (ServerService.getState() == ServerService.State.RUNNING && serverPort > 0) {
							if (windowUrl != null) {
								webView.loadUrl(windowUrlForServer());
							} else {
								loadWorkbench(currentFolder(), null);
							}
						}
					}, 1500);
				}
			}

			@Override
			public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
				Log.e(TAG, "The WebView renderer is gone, restarting the activity");
				recreate();
				return true;
			}
		});

		webView.setWebChromeClient(new WebChromeClient() {
			@Override
			public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, android.os.Message resultMsg) {
				// A throwaway WebView that only catches the address of the new window
				WebView popup = new WebView(MainActivity.this);
				popup.setWebViewClient(new WebViewClient() {
					private boolean handled;

					private boolean handle(WebView popupView, Uri uri) {
						if (handled || uri == null || "about".equals(uri.getScheme())) {
							return false;
						}
						handled = true;
						if (isServerUrl(uri)) {
							// window.open of the workbench: a new window, the page stays as it is
							openWindow(uri);
						} else {
							openExternallyIfNeeded(uri);
						}
						popupView.post(popupView::destroy);
						return true;
					}

					@Override
					public boolean shouldOverrideUrlLoading(WebView popupView, WebResourceRequest request) {
						return handle(popupView, request.getUrl());
					}

					@Override
					public void onPageStarted(WebView popupView, String url, android.graphics.Bitmap favicon) {
						if (handle(popupView, Uri.parse(url))) {
							popupView.stopLoading();
						}
					}
				});
				WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
				transport.setWebView(popup);
				resultMsg.sendToTarget();
				return true;
			}

			@Override
			public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
				if (fileChooserCallback != null) {
					fileChooserCallback.onReceiveValue(null);
				}
				fileChooserCallback = callback;
				Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
				intent.addCategory(Intent.CATEGORY_OPENABLE);
				intent.setType("*/*");
				intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
				try {
					startActivityForResult(intent, REQUEST_FILE_CHOOSER);
				} catch (ActivityNotFoundException e) {
					fileChooserCallback = null;
					return false;
				}
				return true;
			}

			@Override
			public boolean onConsoleMessage(ConsoleMessage message) {
				if (BuildConfig.DEBUG || message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
					Log.d(TAG + ".Console", message.message() + " (" + message.sourceId() + ":" + message.lineNumber() + ")");
				}
				return true;
			}
		});

		webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
			String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
			if (url.startsWith("blob:") || url.startsWith("data:")) {
				webView.evaluateJavascript("window.__vsdroidDownload && window.__vsdroidDownload(" + jsString(url) + ", " + jsString(name) + ")", null);
				return;
			}
			try {
				DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
				request.addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url));
				request.addRequestHeader("User-Agent", userAgent);
				request.setMimeType(mimeType);
				request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
				request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
				((DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(request);
			} catch (Exception e) {
				Toast.makeText(this, getString(R.string.download_failed, e.getMessage()), Toast.LENGTH_LONG).show();
			}
		});

		// Webview content (markdown preview, extensions) is served locally, also when
		// it is requested by the service worker of the webviews
		ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient() {
			@Override
			public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
				return WebviewContent.intercept(MainActivity.this, request.getUrl());
			}
		});
	}

	private static String jsString(String value) {
		return org.json.JSONObject.quote(value);
	}

	private boolean isServerUrl(Uri uri) {
		String host = uri.getHost();
		return serverPort > 0 && uri.getPort() == serverPort && ("127.0.0.1".equals(host) || "localhost".equals(host));
	}

	/** Links to other sites (and to other local servers) open in the browser. */
	private boolean openExternallyIfNeeded(Uri uri) {
		if (isServerUrl(uri)) {
			return false;
		}
		String scheme = uri.getScheme();
		if ("about".equals(scheme) || "javascript".equals(scheme) || "blob".equals(scheme) || "data".equals(scheme)) {
			return false;
		}
		try {
			startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
		} catch (ActivityNotFoundException e) {
			Log.w(TAG, "No application for " + uri);
		}
		return true;
	}

	// --- Install and server -----------------------------------------------------------------

	private void install() {
		showStatus(getString(R.string.installing), true);
		new Thread(() -> {
			try {
				boolean firstInstall = !BootstrapInstaller.isInstalled(this);
				BootstrapInstaller.install(this, percent -> runOnUiThread(() -> {
					if (firstInstall) {
						progress.setIndeterminate(false);
						progress.setProgress(percent);
						status.setText(getString(R.string.installing_progress, percent));
					}
				}));
				runOnUiThread(this::startServer);
			} catch (Exception e) {
				Log.e(TAG, "Installation failed", e);
				runOnUiThread(() -> showError(getString(R.string.install_failed, e.getMessage()), true));
			}
		}, "install").start();
	}

	private void startServer() {
		showStatus(getString(R.string.starting_server), true);
		ServerService.addListener(this);
		ServerService.start(this);
	}

	private void retry() {
		retryButton.setVisibility(View.GONE);
		logsButton.setVisibility(View.GONE);
		logView.setVisibility(View.GONE);
		install();
	}

	@Override
	public void onServerStateChanged(ServerService.State state, int port, String token, int exitCode) {
		switch (state) {
			case RUNNING:
				boolean changed = port != serverPort || !token.equals(serverToken);
				serverPort = port;
				serverToken = token;
				if (bridge == null) {
					bridge = new WebBridge(this, editable -> updateExtraKeys(), this::toggleDevTools, this::setVirtualKeyboardMode);
				}
				if (windowUrl != null) {
					if (!pageLoaded || changed) {
						webView.loadUrl(windowUrlForServer());
					}
					break;
				}
				if (!pageLoaded || changed || pendingFolder != null || pendingFile != null) {
					loadWorkbench(pendingFolder, pendingFile);
					pendingFolder = null;
					pendingFile = null;
				}
				if (termux == null) {
					// The terminal runs in Termux: offer to install or set it up, or start its SSH server
					termux = new TermuxBridge(this);
					termux.onAppStarted(REQUEST_TERMUX);
				}
				break;
			case STARTING:
				if (!pageLoaded) {
					showStatus(getString(R.string.starting_server), true);
				}
				break;
			case FAILED:
				pageLoaded = false;
				showError(exitCode >= 0 ? getString(R.string.server_stopped, exitCode) : getString(R.string.server_failed), true);
				break;
			case STOPPED:
				break;
		}
	}

	private void loadWorkbench(String folder, String file) {
		// Secrets (GitHub sign-in...) kept encrypted across restarts, see SecretKeyEndpoint
		SecretKeyEndpoint.setCookie(serverPort);
		StringBuilder url = new StringBuilder("http://127.0.0.1:").append(serverPort).append("/?tkn=").append(serverToken);
		if (folder != null) {
			try {
				url.append("&folder=").append(URLEncoder.encode(folder, "UTF-8"));
			} catch (Exception ignored) {
				// UTF-8 is always supported
			}
		}
		if (file != null) {
			// Opened by the workbench (environmentService#filesToOpenOrCreate), on the server
			String uri = remoteUri(file);
			String payload = "[[\"openFile\"," + org.json.JSONObject.quote(uri) + "]]";
			try {
				url.append("&payload=").append(URLEncoder.encode(payload, "UTF-8"));
			} catch (Exception ignored) {
				// UTF-8 is always supported
			}
		}
		webView.loadUrl(url.toString());
	}

	private void showStatus(String message, boolean indeterminate) {
		overlay.setVisibility(View.VISIBLE);
		progress.setVisibility(View.VISIBLE);
		progress.setIndeterminate(indeterminate);
		status.setText(message);
	}

	private void showError(String message, boolean canRetry) {
		overlay.setVisibility(View.VISIBLE);
		progress.setVisibility(View.GONE);
		status.setText(message);
		retryButton.setVisibility(canRetry ? View.VISIBLE : View.GONE);
		logsButton.setVisibility(canRetry ? View.VISIBLE : View.GONE);
	}

	private void showLogs() {
		logView.setVisibility(View.VISIBLE);
		logView.setText(tail(VsDroid.logFile(this), 32 * 1024));
	}

	private static String tail(File file, int maxBytes) {
		if (!file.exists()) {
			return "(no log)";
		}
		try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
			long start = Math.max(0, raf.length() - maxBytes);
			raf.seek(start);
			byte[] data = new byte[(int) (raf.length() - start)];
			raf.readFully(data);
			return new String(data, StandardCharsets.UTF_8);
		} catch (Exception e) {
			return e.toString();
		}
	}

	// --- Keyboard, back button, fullscreen ---------------------------------------------------

	private boolean hasHardwareKeyboard() {
		Configuration config = getResources().getConfiguration();
		return config.keyboard != Configuration.KEYBOARD_NOKEYS && config.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
	}

	private void updateExtraKeys() {
		if (extraKeys == null) {
			return;
		}
		boolean show = imeVisible && !hasHardwareKeyboard() && overlay.getVisibility() != View.VISIBLE;
		extraKeys.setVisibility(show ? View.VISIBLE : View.GONE);
	}

	@Override
	public void onConfigurationChanged(Configuration newConfig) {
		super.onConfigurationChanged(newConfig);
		// A physical keyboard was connected or disconnected
		applyVirtualKeyboardMode();
		updateExtraKeys();
	}

	/** Setting android.virtualKeyboard of VS Code (see workbench.ts), kept for the next launches. */
	private void setVirtualKeyboardMode(String mode) {
		getSharedPreferences("settings", MODE_PRIVATE).edit().putString("virtualKeyboard", mode).apply();
		applyVirtualKeyboardMode();
	}

	/** auto: hidden while a physical keyboard is connected; never: always hidden; always: Android decides. */
	private boolean isVirtualKeyboardBlocked() {
		String mode = getSharedPreferences("settings", MODE_PRIVATE).getString("virtualKeyboard", "auto");
		return "never".equals(mode) || ("auto".equals(mode) && hasHardwareKeyboard());
	}

	/**
	 * The page asks Android for the keyboard when an input gets the focus: it is hidden as soon
	 * as it shows (see the layout listener), without resizing the page meanwhile. The input
	 * method stays connected, so the physical keyboard types like before (accents...).
	 */
	private void applyVirtualKeyboardMode() {
		boolean blocked = isVirtualKeyboardBlocked();
		getWindow().setSoftInputMode((blocked ? WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
			: WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
		if (blocked && imeVisible) {
			hideKeyboard();
		}
	}

	@Override
	public void hideKeyboard() {
		if (webView == null) {
			return;
		}
		InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
		imm.hideSoftInputFromWindow(webView.getWindowToken(), 0);
	}

	@Override
	@SuppressWarnings("deprecation")
	public void toggleFullscreen() {
		fullscreen = !fullscreen;
		View decor = getWindow().getDecorView();
		if (fullscreen) {
			decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
				| View.SYSTEM_UI_FLAG_FULLSCREEN
				| View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
				| View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
			getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
		} else {
			decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
			getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
		}
	}

	@Override
	public boolean dispatchKeyEvent(KeyEvent event) {
		// F11 toggles the full screen like on desktop
		if (event.getKeyCode() == KeyEvent.KEYCODE_F11 && event.getAction() == KeyEvent.ACTION_UP) {
			toggleFullscreen();
			return true;
		}
		if (handleDeadKey(event)) {
			return true;
		}
		return super.dispatchKeyEvent(shortcutByLetter(event));
	}

	/** Accent of a dead key of a physical keyboard (AltGr+2 = ~ on AZERTY), waiting for the next key. */
	private int pendingAccent;
	/** Key code whose release is swallowed (its press was handled by handleDeadKey). */
	private int swallowedKeyUp = KeyEvent.KEYCODE_UNKNOWN;

	/**
	 * Dead keys of physical keyboards (~ ^ ` ´ ¨): composed here and typed as text. The page
	 * composed them itself with the look-alike spacing characters ("˜", U+02DC instead of "~"),
	 * which code and shells don't understand. Accent + space types the ASCII character, accent +
	 * letter the accented letter (ñ, ê), accent + another key both characters.
	 */
	private boolean handleDeadKey(KeyEvent event) {
		if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD || webView == null) {
			return false;
		}
		if (event.getAction() == KeyEvent.ACTION_UP) {
			if (event.getKeyCode() == swallowedKeyUp) {
				swallowedKeyUp = KeyEvent.KEYCODE_UNKNOWN;
				return true;
			}
			return false;
		}
		if (event.getAction() != KeyEvent.ACTION_DOWN) {
			return false;
		}
		int c = event.getUnicodeChar();
		if ((c & KeyCharacterMap.COMBINING_ACCENT) != 0) {
			int accent = c & KeyCharacterMap.COMBINING_ACCENT_MASK;
			swallowedKeyUp = event.getKeyCode();
			if (pendingAccent == accent) {
				// The dead key twice: the character itself
				pendingAccent = 0;
				webView.commitText(spacingAccent(accent));
			} else {
				pendingAccent = accent;
			}
			return true;
		}
		if (pendingAccent == 0 || KeyEvent.isModifierKey(event.getKeyCode())) {
			return false;
		}
		int accent = pendingAccent;
		pendingAccent = 0;
		if (c == 0 || event.isCtrlPressed() || event.isMetaPressed()) {
			// Escape, arrows, shortcuts...: the accent is dropped
			return false;
		}
		String text;
		int composed = KeyEvent.getDeadChar(accent, c);
		if (c == ' ') {
			text = spacingAccent(accent);
		} else if (composed != 0) {
			text = String.valueOf((char) composed);
		} else {
			text = spacingAccent(accent) + (char) c;
		}
		if (webView.commitText(text)) {
			swallowedKeyUp = event.getKeyCode();
			return true;
		}
		return false;
	}

	private static String spacingAccent(int accent) {
		switch (accent) {
			case 0x0303: return "~";
			case 0x0302: return "^";
			case 0x0300: return "`";
			case 0x0301: return "\u00B4";
			case 0x0308: return "\u00A8";
			default: return String.valueOf((char) accent);
		}
	}

	/**
	 * VS Code reads the shortcuts from the position of the keys, with the US layout (set in
	 * the machine settings: the web workbench can't read the layout of Android). Shortcuts of
	 * physical keyboards with another layout (AZERTY, QWERTZ...) are sent as the key of the
	 * same letter on a US keyboard, so that Ctrl + the key labeled A is Ctrl+A, like the
	 * shortcuts of the on-screen keyboard (see VsWebView#sendCharacter).
	 */
	private static KeyEvent shortcutByLetter(KeyEvent event) {
		int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON | KeyEvent.META_META_ON;
		if ((event.getMetaState() & modifiers) == 0 || event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) {
			return event;
		}
		int character = event.getUnicodeChar(0);
		if (character < 'a' || character > 'z') {
			return event;
		}
		int keyCode = KeyEvent.KEYCODE_A + (character - 'a');
		if (keyCode == event.getKeyCode()) {
			return event;
		}
		// No scan code: the browser takes the key position (KeyboardEvent.code) from the key
		// code. The device of the on-screen keyboard (its layout is QWERTY): the browser takes
		// the character (KeyboardEvent.key) from the layout of the device, which must match the
		// key code, otherwise VS Code reads the character of the other layout at this position
		// (Ctrl+Z read as Ctrl+W on AZERTY, which closes the editor)
		return new KeyEvent(event.getDownTime(), event.getEventTime(), event.getAction(), keyCode, event.getRepeatCount(),
			event.getMetaState(), event.getDeviceId(), 0, event.getFlags(), event.getSource());
	}

	@Override
	@SuppressWarnings("deprecation")
	public void onBackPressed() {
		if (overlay.getVisibility() == View.VISIBLE || !pageLoaded) {
			super.onBackPressed();
			return;
		}
		// Back closes menus, dialogs, the find widget... like Escape. Twice to close VS Code.
		long now = SystemClock.uptimeMillis();
		if (now - lastBackPress < 1500) {
			if (windowUrl != null) {
				// Another window: closes it, the server keeps running for the other ones
				finishAndRemoveTask();
			} else {
				askToClose();
			}
			return;
		}
		lastBackPress = now;
		webView.sendKey(KeyEvent.KEYCODE_ESCAPE, 0);
		Toast.makeText(this, R.string.press_back_again, Toast.LENGTH_SHORT).show();
	}

	/**
	 * Developer tools of the page: Eruda (assets/eruda.js, see android/scripts/build-apk.sh),
	 * loaded on first use. Pages of webviews (extensions...) are in other frames: they are
	 * inspected with chrome://inspect from a computer (adb), see onCreate.
	 */
	private void toggleDevTools() {
		String source;
		try (java.io.InputStream in = getAssets().open("eruda.js")) {
			java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
			byte[] buffer = new byte[64 * 1024];
			int read;
			while ((read = in.read(buffer)) != -1) {
				out.write(buffer, 0, read);
			}
			source = out.toString("UTF-8");
		} catch (java.io.IOException e) {
			Toast.makeText(this, R.string.devtools_missing, Toast.LENGTH_LONG).show();
			return;
		}
		// evaluateJavascript is not subject to the Content Security Policy of the workbench
		String script = "(function () {"
			+ "if (!window.eruda) {" + source + "\n;eruda.init({ tool: ['console', 'elements', 'network', 'resources', 'sources', 'info'] }); window.__vsdroidDevTools = false; }"
			+ "window.__vsdroidDevTools = !window.__vsdroidDevTools;"
			+ "if (window.__vsdroidDevTools) { eruda.show(); } else { eruda.hide(); }"
			+ "})()";
		webView.evaluateJavascript(script, null);
	}

	/** Quit VS Code (and stop its server), or keep it running in the background. */
	private void askToClose() {
		new android.app.AlertDialog.Builder(this)
			.setTitle(R.string.close_title)
			.setMessage(R.string.close_message)
			.setPositiveButton(R.string.close_quit, (dialog, which) -> {
				quitRequested = true;
				finishAndRemoveTask();
			})
			.setNeutralButton(R.string.close_keep, (dialog, which) -> moveTaskToBack(true))
			.setNegativeButton(android.R.string.cancel, null)
			.show();
	}

	// --- Permissions and activity results -------------------------------------------------

	/**
	 * Asks once for the notifications (Android 13+: the notification of the server) and
	 * for the access to the shared storage (~/storage): "All files access" on Android 11+.
	 */
	private void requestStoragePermission() {
		android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
		if (Build.VERSION.SDK_INT >= 33
			&& checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
			&& !prefs.getBoolean("notificationsAsked", false)) {
			prefs.edit().putBoolean("notificationsAsked", true).apply();
			requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQUEST_NOTIFICATIONS);
		}
		// A Termux module keeps the projects in ~/.vsworkspaces of Termux: no need for the
		// shared storage (Termux gives access to it with termux-setup-storage, in ~/storage)
		if (prefs.getBoolean("storageAsked", false) || TermuxBridge.isModule(this)) {
			return;
		}
		if (Build.VERSION.SDK_INT >= 30) {
			if (!Environment.isExternalStorageManager()) {
				prefs.edit().putBoolean("storageAsked", true).apply();
				Toast.makeText(this, R.string.storage_permission, Toast.LENGTH_LONG).show();
				try {
					startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
						Uri.parse("package:" + getPackageName())));
				} catch (ActivityNotFoundException e) {
					Log.w(TAG, "No settings screen for the all files access", e);
				}
			}
		} else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
			&& checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
			prefs.edit().putBoolean("storageAsked", true).apply();
			Toast.makeText(this, R.string.storage_permission, Toast.LENGTH_LONG).show();
			requestPermissions(new String[] { Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE }, REQUEST_STORAGE);
		}
	}


	@Override
	public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults);
		if (requestCode == REQUEST_TERMUX && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED && termux != null) {
			try {
				termux.startSshServer(TermuxBridge.ensureKey(this));
			} catch (Exception e) {
				Log.w(TAG, "Could not start the SSH server of Termux", e);
			}
		}
	}

	@Override
	protected void onActivityResult(int requestCode, int resultCode, Intent data) {
		super.onActivityResult(requestCode, resultCode, data);
		if (requestCode == REQUEST_FILE_CHOOSER && fileChooserCallback != null) {
			Uri[] result = null;
			if (resultCode == RESULT_OK && data != null) {
				if (data.getClipData() != null) {
					result = new Uri[data.getClipData().getItemCount()];
					for (int i = 0; i < result.length; i++) {
						result[i] = data.getClipData().getItemAt(i).getUri();
					}
				} else if (data.getData() != null) {
					result = new Uri[] { data.getData() };
				}
			}
			fileChooserCallback.onReceiveValue(result);
			fileChooserCallback = null;
		}
	}

	private int dp(int value) {
		return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
	}
}
