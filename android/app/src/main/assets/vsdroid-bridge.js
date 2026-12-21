/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

// Injected by the Android app in the VS Code page (origin http://127.0.0.1:<port> only).
// The app then sends a MessagePort with postWebMessage (restricted to that origin):
// all the requests go through it (see WebBridge.java).
(function () {
	'use strict';
	if (window.__vsdroid) {
		return;
	}
	window.__vsdroid = true;

	let port;
	const queue = [];
	let nextId = 1;
	const pending = new Map();

	const bridge = {
		postMessage(message) {
			if (port) {
				port.postMessage(message);
			} else {
				queue.push(message);
			}
		}
	};

	window.addEventListener('message', event => {
		if (event.data !== 'vsdroid:init' || !event.ports || !event.ports[0] || port) {
			return;
		}
		event.stopImmediatePropagation();
		port = event.ports[0];
		port.onmessage = onMessage;
		for (const message of queue.splice(0)) {
			port.postMessage(message);
		}
	}, true);

	function onMessage(event) {
		let message;
		try {
			message = JSON.parse(event.data);
		} catch {
			return;
		}
		if (message.event) {
			onEvent(message);
			return;
		}
		const request = pending.get(message.id);
		if (request) {
			pending.delete(message.id);
			if (message.error) {
				request.reject(new DOMException(message.error, 'NotAllowedError'));
			} else {
				request.resolve(message.result);
			}
		}
	}

	function call(type, payload) {
		return new Promise((resolve, reject) => {
			const id = nextId++;
			pending.set(id, { resolve, reject });
			bridge.postMessage(JSON.stringify({ id, type, ...payload }));
		});
	}

	// --- Clipboard: Android WebView does not grant clipboard-read to pages ---------------

	if (navigator.clipboard) {
		const clipboard = navigator.clipboard;
		const original = {
			readText: clipboard.readText?.bind(clipboard),
			writeText: clipboard.writeText?.bind(clipboard),
			read: clipboard.read?.bind(clipboard),
			write: clipboard.write?.bind(clipboard),
		};
		clipboard.readText = () => call('clipboard.readText', {});
		clipboard.writeText = text => call('clipboard.writeText', { text: String(text) });
		clipboard.read = async () => {
			const text = await clipboard.readText();
			return [new ClipboardItem({ 'text/plain': new Blob([text], { type: 'text/plain' }) })];
		};
		clipboard.write = async items => {
			for (const item of items) {
				if (item.types.includes('text/plain')) {
					const blob = await item.getType('text/plain');
					return clipboard.writeText(await blob.text());
				}
			}
			if (original.write) {
				return original.write(items);
			}
		};
	}

	// --- Downloads: WebView can't download blob: and data: URLs by itself -------------------

	function blobToBase64(blob) {
		return new Promise((resolve, reject) => {
			const reader = new FileReader();
			reader.onload = () => resolve(String(reader.result).replace(/^data:[^,]*,/, ''));
			reader.onerror = () => reject(reader.error);
			reader.readAsDataURL(blob);
		});
	}

	async function download(url, name) {
		const response = await fetch(url);
		const blob = await response.blob();
		const data = await blobToBase64(blob);
		await call('download', { name: name || 'download', mime: blob.type || 'application/octet-stream', data });
	}

	window.__vsdroidDownload = download;

	// Developer: Toggle Developer Tools (see src/vs/code/browser/workbench/workbench.ts): the app
	// shows Eruda, developer tools in the page (elements, console, network, storage...)
	window.vscodeToggleDevTools = () => bridge.postMessage(JSON.stringify({ type: 'devtools.toggle' }));

	// Setting android.virtualKeyboard (auto, never, always): when the app hides the on-screen
	// keyboard. The workbench may have read it before this script was injected.
	window.vscodeSetVirtualKeyboard = mode => bridge.postMessage(JSON.stringify({ type: 'keyboard.virtual', mode }));
	if (typeof window.__vscodeVirtualKeyboard === 'string') {
		window.vscodeSetVirtualKeyboard(window.__vscodeVirtualKeyboard);
	}

	const originalClick = HTMLAnchorElement.prototype.click;
	HTMLAnchorElement.prototype.click = function () {
		if (this.hasAttribute('download') && /^(blob|data):/.test(this.href)) {
			download(this.href, this.getAttribute('download')).catch(err => console.error('[vsdroid] download failed', err));
			return;
		}
		return originalClick.call(this);
	};

	// --- Notifications: Android WebView has no Notification API -----------------------------

	// VS Code shows system notifications (an agent finished or needs a confirmation...) with the
	// Notification API: the app shows them as Android notifications (see WebBridge.java)
	const notifications = new Map();
	// Unique across reloads of the page: the Android notifications outlive it
	let nextNotificationId = Math.floor(Math.random() * 1e6) * 1000 + 1;

	function onEvent(message) {
		const notification = notifications.get(message.nid);
		if (!notification) {
			return;
		}
		if (message.event === 'notification.click' || message.event === 'notification.close') {
			notifications.delete(message.nid);
		}
		notification._fire(message.event.replace('notification.', ''));
	}

	class AndroidNotification extends EventTarget {
		static permission = 'default';

		static requestPermission(callback) {
			const result = call('notification.permission', {}).then(permission => {
				AndroidNotification.permission = permission;
				return permission;
			}, () => 'denied');
			if (typeof callback === 'function') {
				result.then(callback);
			}
			return result;
		}

		constructor(title, options = {}) {
			super();
			this.title = String(title);
			this.body = options.body ? String(options.body) : '';
			this.tag = options.tag || '';
			this.data = options.data;
			this.onclick = this.onclose = this.onerror = this.onshow = null;
			this._id = nextNotificationId++;
			notifications.set(this._id, this);
			call('notification.show', { nid: this._id, title: this.title, body: this.body, sticky: !!options.requireInteraction })
				.then(() => this._fire('show'), () => {
					notifications.delete(this._id);
					this._fire('error');
				});
		}

		close() {
			if (notifications.delete(this._id)) {
				bridge.postMessage(JSON.stringify({ type: 'notification.close', nid: this._id }));
				this._fire('close');
			}
		}

		_fire(type) {
			const event = new Event(type);
			this.dispatchEvent(event);
			const handler = this['on' + type];
			if (typeof handler === 'function') {
				handler.call(this, event);
			}
		}
	}
	window.Notification = AndroidNotification;
	AndroidNotification.requestPermission();

	// --- Look-alike characters of on-screen keyboards -----------------------------------------

	// The "~" key of some keyboards (Samsung) types the small tilde "˜" (U+02DC), which bash
	// does not expand: replaced with "~" in the text typed in fields (the terminal included),
	// whichever way the keyboard sends it (see also VsWebView#replaceLookAlikes)
	const lookAlikes = /[\u02DC\u223C\uFF5E]/g;
	document.addEventListener('beforeinput', event => {
		const data = event.data;
		if (typeof data !== 'string' || !lookAlikes.test(data)) {
			return;
		}
		lookAlikes.lastIndex = 0;
		if (event.inputType === 'insertText' || event.inputType === 'insertCompositionText' || event.inputType === 'insertReplacementText') {
			event.preventDefault();
			document.execCommand('insertText', false, data.replace(lookAlikes, '~'));
		}
	}, true);

	// --- Tablet integration -------------------------------------------------------------------

	// Lets the app know when a text input has the focus (to show the extra keys)
	document.addEventListener('focusin', () => bridge.postMessage(JSON.stringify({ type: 'focus', editable: isEditable(document.activeElement) })));
	document.addEventListener('focusout', () => setTimeout(() => bridge.postMessage(JSON.stringify({ type: 'focus', editable: isEditable(document.activeElement) })), 0));

	function isEditable(element) {
		return !!element && (element.isContentEditable || element.tagName === 'TEXTAREA' || (element.tagName === 'INPUT' && !/^(button|checkbox|radio|submit|reset|file|color|range)$/.test(element.type)));
	}
})();
