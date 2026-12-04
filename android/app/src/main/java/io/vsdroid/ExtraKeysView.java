/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

package io.vsdroid;

import android.content.Context;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Row of keys shown above the on-screen keyboard (like Termux): Esc, Tab, sticky
 * Ctrl/Alt/Shift, arrows... Tap a modifier for the next key, double-tap to lock it.
 * Arrow keys repeat while pressed.
 */
public final class ExtraKeysView extends HorizontalScrollView implements VsWebView.Modifiers {

	public interface Actions {
		void hideKeyboard();

		void toggleFullscreen();
	}

	private enum Modifier {
		CTRL(KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON),
		ALT(KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON),
		SHIFT(KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON);

		final int meta;

		Modifier(int meta) {
			this.meta = meta;
		}
	}

	private static final long DOUBLE_TAP_MS = 350;
	private static final long REPEAT_DELAY_MS = 400;
	private static final long REPEAT_INTERVAL_MS = 60;

	private final VsWebView webView;
	private final Actions actions;
	private final boolean[] active = new boolean[Modifier.values().length];
	private final boolean[] locked = new boolean[Modifier.values().length];
	private final long[] lastTap = new long[Modifier.values().length];
	private final TextView[] modifierViews = new TextView[Modifier.values().length];

	public ExtraKeysView(Context context, VsWebView webView, Actions actions) {
		super(context);
		this.webView = webView;
		this.actions = actions;
		setHorizontalScrollBarEnabled(false);
		setBackgroundColor(context.getColor(R.color.extra_keys_background));

		LinearLayout row = new LinearLayout(context);
		row.setOrientation(LinearLayout.HORIZONTAL);
		addView(row);

		addKey(row, "ESC", () -> send(KeyEvent.KEYCODE_ESCAPE), false);
		addKey(row, "TAB", () -> send(KeyEvent.KEYCODE_TAB), false);
		addModifier(row, "CTRL", Modifier.CTRL);
		addModifier(row, "ALT", Modifier.ALT);
		addModifier(row, "SHIFT", Modifier.SHIFT);
		addKey(row, "←", () -> send(KeyEvent.KEYCODE_DPAD_LEFT), true);
		addKey(row, "↑", () -> send(KeyEvent.KEYCODE_DPAD_UP), true);
		addKey(row, "↓", () -> send(KeyEvent.KEYCODE_DPAD_DOWN), true);
		addKey(row, "→", () -> send(KeyEvent.KEYCODE_DPAD_RIGHT), true);
		addKey(row, "HOME", () -> send(KeyEvent.KEYCODE_MOVE_HOME), false);
		addKey(row, "END", () -> send(KeyEvent.KEYCODE_MOVE_END), false);
		addKey(row, "PGUP", () -> send(KeyEvent.KEYCODE_PAGE_UP), true);
		addKey(row, "PGDN", () -> send(KeyEvent.KEYCODE_PAGE_DOWN), true);
		addKey(row, "DEL", () -> send(KeyEvent.KEYCODE_FORWARD_DEL), true);
		// Characters of the shell that the on-screen keyboards hide, or replace with look-alikes
		// (the "~" of some keyboards is the small tilde "˜")
		for (char c : new char[] { '~', '/', '|', '-' }) {
			addKey(row, String.valueOf(c), () -> webView.sendCharacter(c, consumeMetaState()), false);
		}
		// Command palette (Ctrl+Shift+P), quick open (Ctrl+P), terminal (Ctrl+`)
		addKey(row, "⌘", () -> webView.sendKey(KeyEvent.KEYCODE_P, Modifier.CTRL.meta | Modifier.SHIFT.meta), false);
		addKey(row, "📄", () -> webView.sendKey(KeyEvent.KEYCODE_P, Modifier.CTRL.meta), false);
		addKey(row, ">_", () -> webView.sendKey(KeyEvent.KEYCODE_GRAVE, Modifier.CTRL.meta), false);
		addKey(row, "⛶", actions::toggleFullscreen, false);
		addKey(row, "⌨", actions::hideKeyboard, false);
	}

	private void send(int keyCode) {
		webView.sendKey(keyCode, consumeMetaState());
	}

	@Override
	public boolean hasMetaState() {
		for (boolean a : active) {
			if (a) {
				return true;
			}
		}
		return false;
	}

	@Override
	public int consumeMetaState() {
		int meta = 0;
		for (Modifier modifier : Modifier.values()) {
			int i = modifier.ordinal();
			if (active[i]) {
				meta |= modifier.meta;
				if (!locked[i]) {
					active[i] = false;
				}
			}
		}
		refresh();
		return meta;
	}

	private void addModifier(LinearLayout row, String label, Modifier modifier) {
		TextView view = createKey(label);
		int i = modifier.ordinal();
		modifierViews[i] = view;
		view.setOnClickListener(v -> {
			v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
			long now = SystemClock.uptimeMillis();
			if (active[i] && !locked[i] && now - lastTap[i] < DOUBLE_TAP_MS) {
				locked[i] = true;
			} else if (active[i]) {
				active[i] = false;
				locked[i] = false;
			} else {
				active[i] = true;
			}
			lastTap[i] = now;
			refresh();
		});
		row.addView(view);
	}

	private void addKey(LinearLayout row, String label, Runnable action, boolean repeat) {
		TextView view = createKey(label);
		if (repeat) {
			Runnable[] repeater = new Runnable[1];
			repeater[0] = () -> {
				action.run();
				view.postDelayed(repeater[0], REPEAT_INTERVAL_MS);
			};
			view.setOnTouchListener((v, event) -> {
				switch (event.getActionMasked()) {
					case MotionEvent.ACTION_DOWN:
						v.setPressed(true);
						v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
						action.run();
						v.postDelayed(repeater[0], REPEAT_DELAY_MS);
						return true;
					case MotionEvent.ACTION_UP:
					case MotionEvent.ACTION_CANCEL:
						v.setPressed(false);
						v.removeCallbacks(repeater[0]);
						return true;
					default:
						return true;
				}
			});
		} else {
			view.setOnClickListener(v -> {
				v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
				action.run();
			});
		}
		row.addView(view);
	}

	private TextView createKey(String label) {
		TextView view = new TextView(getContext());
		view.setText(label);
		view.setTextColor(getContext().getColor(R.color.extra_keys_text));
		view.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
		view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
		view.setGravity(Gravity.CENTER);
		int padding = dp(14);
		view.setPadding(padding, dp(10), padding, dp(10));
		view.setMinWidth(dp(52));
		TypedValue outValue = new TypedValue();
		getContext().getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outValue, true);
		view.setBackgroundResource(outValue.resourceId);
		view.setFocusable(false);
		return view;
	}

	private void refresh() {
		for (Modifier modifier : Modifier.values()) {
			int i = modifier.ordinal();
			TextView view = modifierViews[i];
			if (view == null) {
				continue;
			}
			view.setTextColor(getContext().getColor(active[i] ? R.color.extra_keys_active : R.color.extra_keys_text));
			view.setPaintFlags(locked[i] ? view.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG : view.getPaintFlags() & ~android.graphics.Paint.UNDERLINE_TEXT_FLAG);
		}
	}

	private int dp(int value) {
		return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
	}

	@Override
	protected void onVisibilityChanged(View changedView, int visibility) {
		super.onVisibilityChanged(changedView, visibility);
		if (visibility != VISIBLE) {
			for (int i = 0; i < active.length; i++) {
				active[i] = locked[i] && active[i];
			}
			refresh();
		}
	}
}
