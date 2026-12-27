package com.raythurnvoid.onlywhispers;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.PixelFormat;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Another app for the tests, in its own process. Its fields lose the focus when the keyboard goes away, as in some chat
 * apps (HeliBoard report 1772). It is Java, because the test app has no Kotlin library of its own.
 * Extra "delay": how many ms after the keyboard went away. "keep": the field keeps its focus. "hide": the app also closes
 * the keyboard then, as Compose and React Native do. "block": the app opens a window then that allows no keyboard.
 * Extra "focus": the first field has the focus at the start, without a keyboard.
 * Extra "overlay": shows false digits over all other apps, at this height. It needs the right to do this.
 */
public class LostFocusActivity extends Activity {
    private boolean visible = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.TOP);
        root.setPadding(40, 200, 40, 0);
        // Something else must be able to take the focus.
        root.setFocusableInTouchMode(true);
        for (String name : new String[] {"first", "second"}) {
            EditText field = new EditText(this);
            field.setHint(name);
            field.setContentDescription(name);
            field.setOnFocusChangeListener((view, focus) -> Log.i("LostFocus", name + (focus ? " has focus" : " lost focus")));
            field.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
                public void onTextChanged(CharSequence text, int start, int before, int count) {}
                public void afterTextChanged(Editable text) {
                    Log.i("LostFocus", name + " has text");
                }
            });
            root.addView(field, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 200));
        }
        setContentView(root);
        root.requestFocus();
        if (getIntent().getBooleanExtra("focus", false)) {
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            root.getChildAt(0).requestFocus();
        }
        int overlay = getIntent().getIntExtra("overlay", 0);
        if (overlay > 0) {
            TextView digits = new TextView(this);
            digits.setText("000 000");
            digits.setTextSize(48);
            digits.setBackgroundColor(0xffffee00);
            WindowManager.LayoutParams place = new WindowManager.LayoutParams(
                    900, 200, 90, overlay, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.OPAQUE);
            place.gravity = Gravity.TOP | Gravity.LEFT;
            getApplicationContext().getSystemService(WindowManager.class).addView(digits, place);
        }
        boolean block = getIntent().getBooleanExtra("block", false);
        long delay = getIntent().getIntExtra("delay", 0);
        boolean keep = getIntent().getBooleanExtra("keep", false);
        boolean hide = getIntent().getBooleanExtra("hide", false);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            boolean now = insets.isVisible(WindowInsets.Type.ime());
            if (now != visible) Log.i("LostFocus", now ? "keyboard visible" : "keyboard away");
            if (visible && !now && !keep) root.postDelayed(() -> {
                // A field that lost its focus does not close the keyboard again.
                if (!(getCurrentFocus() instanceof EditText)) return;
                root.requestFocus();
                if (block) {
                    AlertDialog dialog = new AlertDialog.Builder(this).setMessage("no keyboard here").create();
                    dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
                    dialog.show();
                    Log.i("LostFocus", "window without a keyboard");
                }
                if (hide) getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
            }, delay);
            visible = now;
            return insets;
        });
    }
}
