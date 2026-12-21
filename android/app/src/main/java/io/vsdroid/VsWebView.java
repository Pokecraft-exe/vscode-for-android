/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.content.Context;
import android.os.SystemClock;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.webkit.WebView;

/**
 * WebView of the VS Code workbench. Applies the sticky modifiers of the extra keys
 * (Ctrl, Alt, Shift) to the characters typed with the on-screen keyboard, so that
 * Ctrl+S, Ctrl+P, Ctrl+C in the terminal... work without a hardware keyboard.
 */
public final class VsWebView extends WebView {

	/** Source of the sticky modifiers (the extra keys row). */
	public interface Modifiers {
		/** Meta state to apply to the next key, and consumes the one-shot modifiers. */
		int consumeMetaState();

		boolean hasMetaState();
	}

	private Modifiers modifiers;
	/** The input connection of the focused input of the page (see commitText). */
	private InputConnection inputConnection;

	public VsWebView(Context context) {
		super(context);
	}

	public void setModifiers(Modifiers modifiers) {
		this.modifiers = modifiers;
	}

	@Override
	public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
		InputConnection connection = super.onCreateInputConnection(outAttrs);
		if (connection == null) {
			return null;
		}
		// Like Termux: a "visible password" field, so that the keyboards send each character
		// right away instead of composing words (predictions, autocorrection). The composed
		// word was drawn below the line in the terminal until it was committed.
		outAttrs.inputType = android.text.InputType.TYPE_CLASS_TEXT
			| android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
			| EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
		outAttrs.imeOptions |= EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
		inputConnection = new InputConnectionWrapper(connection, true) {
			@Override
			public boolean commitText(CharSequence text, int newCursorPosition) {
				text = replaceLookAlikes(text);
				if (modifiers != null && modifiers.hasMetaState() && text != null && text.length() == 1) {
					sendCharacter(text.charAt(0), modifiers.consumeMetaState());
					return true;
				}
				return super.commitText(text, newCursorPosition);
			}

			@Override
			public boolean setComposingText(CharSequence text, int newCursorPosition) {
				// Some keyboards (Samsung) send the characters as composing text, then commit it
				return super.setComposingText(replaceLookAlikes(text), newCursorPosition);
			}

			@Override
			public boolean sendKeyEvent(KeyEvent event) {
				// Characters sent as a key event of their own (no key code)
				if (event.getAction() == KeyEvent.ACTION_MULTIPLE && event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN
					&& event.getCharacters() != null) {
					return commitText(event.getCharacters(), 1);
				}
				if (modifiers != null && modifiers.hasMetaState() && event.getAction() == KeyEvent.ACTION_DOWN) {
					int meta = modifiers.consumeMetaState();
					sendKey(event.getKeyCode(), meta);
					return true;
				}
				return super.sendKeyEvent(event);
			}
		};
		return inputConnection;
	}

	/**
	 * Types text in the focused input of the page, like the on-screen keyboard (look-alikes
	 * replaced). False when no input has the focus.
	 */
	public boolean commitText(String text) {
		InputConnection connection = inputConnection;
		return connection != null && hasFocus() && connection.commitText(text, 1);
	}

	/**
	 * Some on-screen keyboards type look-alikes of the characters of code and shells: the
	 * "~" key of the Samsung keyboard types the small tilde "˜" (U+02DC), which bash does not
	 * expand to the home folder. They are replaced with the ASCII character.
	 */
	static CharSequence replaceLookAlikes(CharSequence text) {
		if (text == null) {
			return null;
		}
		String value = text.toString();
		String replaced = value
			.replace('\u02DC', '~') // small tilde
			.replace('\u223C', '~') // tilde operator
			.replace('\uFF5E', '~'); // fullwidth tilde
		return replaced.equals(value) ? text : replaced;
	}

	/** Sends a character with the given meta state, as a hardware keyboard would. */
	public void sendCharacter(char c, int metaState) {
		KeyCharacterMap map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
		KeyEvent[] events = map.getEvents(new char[] { Character.toLowerCase(c) });
		if (events == null) {
			return;
		}
		for (KeyEvent event : events) {
			if (event.getKeyCode() == KeyEvent.KEYCODE_SHIFT_LEFT || event.getKeyCode() == KeyEvent.KEYCODE_SHIFT_RIGHT) {
				continue;
			}
			int meta = metaState | (Character.isUpperCase(c) ? KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON : 0);
			dispatchKeyEvent(new KeyEvent(event.getDownTime(), event.getEventTime(), event.getAction(), event.getKeyCode(), 0, meta | event.getMetaState()));
		}
	}

	/** Sends a key press (down and up) with the given meta state. */
	public void sendKey(int keyCode, int metaState) {
		long now = SystemClock.uptimeMillis();
		requestFocus();
		dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState));
		dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState));
	}
}
