/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

// Injected by the Android app in the VS Code page (origin http://127.0.0.1:<port> only).
// Talks to the app through the `vsdroid` WebMessage listener (see WebBridge.java).
(function () {
	'use strict';
	if (window.__vsdroid || typeof vsdroid === 'undefined') {
		return;
	}
	window.__vsdroid = true;

	const bridge = vsdroid;
	let nextId = 1;
	const pending = new Map();

	bridge.onmessage = event => {
		let message;
		try {
			message = JSON.parse(event.data);
		} catch {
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
	};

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

	const originalClick = HTMLAnchorElement.prototype.click;
	HTMLAnchorElement.prototype.click = function () {
		if (this.hasAttribute('download') && /^(blob|data):/.test(this.href)) {
			download(this.href, this.getAttribute('download')).catch(err => console.error('[vsdroid] download failed', err));
			return;
		}
		return originalClick.call(this);
	};

	// --- Tablet integration -------------------------------------------------------------------

	// Lets the app know when a text input has the focus (to show the extra keys)
	document.addEventListener('focusin', () => bridge.postMessage(JSON.stringify({ type: 'focus', editable: isEditable(document.activeElement) })));
	document.addEventListener('focusout', () => setTimeout(() => bridge.postMessage(JSON.stringify({ type: 'focus', editable: isEditable(document.activeElement) })), 0));

	function isEditable(element) {
		return !!element && (element.isContentEditable || element.tagName === 'TEXTAREA' || (element.tagName === 'INPUT' && !/^(button|checkbox|radio|submit|reset|file|color|range)$/.test(element.type)));
	}
})();
