package local.heater;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/** One-time setup. */
public final class SettingsActivity extends Activity {
    private EditText name, password, address;
    private Switch own;
    private Ui ui;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        Prefs prefs = new Prefs(this);
        ui = new Ui(this);
        LinearLayout page = ui.page();
        ui.add(page, ui.text(getString(R.string.settings), 28, ui.ink), 4);
        ui.add(page, ui.text(getString(R.string.s_intro), 17, ui.ink), 12);

        Button hotspot = ui.button(getString(R.string.hotspot_button), 20, false);
        hotspot.setOnClickListener(v -> ui.openHotspot());
        ui.add(page, hotspot, 16);

        LinearLayout card = ui.card(page);
        boolean supported = OwnNetwork.supported(this);
        own = new Switch(this);
        own.setText(R.string.s_own);
        own.setTextSize(17);
        own.setTextColor(ui.ink);
        own.setMinHeight(ui.dp(48));
        own.setChecked(supported && prefs.own());
        own.setEnabled(supported);
        ui.add(card, own, 0);
        ui.add(card, ui.text(getString(supported ? R.string.s_own_note : R.string.s_unsupported), 15, ui.dim), 4);

        // Only the app's own network needs a name and password here.
        LinearLayout network = ui.column();
        name = field(network, R.string.s_name, prefs.name());
        password = field(network, R.string.s_password, prefs.password());
        ui.add(card, network, 16);
        network.setVisibility(own.isChecked() ? View.VISIBLE : View.GONE);
        own.setOnCheckedChangeListener((v, on) -> network.setVisibility(on ? View.VISIBLE : View.GONE));
        address = field(card, R.string.s_address, prefs.address());

        Button save = ui.button(getString(R.string.s_save), 20, true);
        save.setOnClickListener(v -> save(prefs));
        ui.add(page, save, 16);

        LinearLayout details = ui.card(page);
        details.addView(ui.text(getString(R.string.s_diagnostics), 17, ui.dim));
        TextView text = ui.text(MainActivity.diagnostics, 15, ui.ink);
        text.setTextIsSelectable(true);
        ui.add(details, text, 8);
        Button copy = ui.button(getString(R.string.s_copy), 17, false);
        copy.setOnClickListener(v -> ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE))
                .setPrimaryClip(ClipData.newPlainText("heater", MainActivity.diagnostics)));
        ui.add(details, copy, 12);
    }

    private EditText field(LinearLayout parent, int label, String value) {
        TextView title = ui.text(getString(label), 15, ui.dim);
        ui.add(parent, title, parent.getChildCount() == 0 ? 0 : 16);
        EditText field = new EditText(this);
        field.setId(View.generateViewId());
        title.setLabelFor(field.getId());
        field.setText(value);
        field.setTextSize(20);
        field.setTextColor(ui.ink);
        field.setMinHeight(ui.dp(48));
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ui.add(parent, field, 0);
        return field;
    }

    private void save(Prefs prefs) {
        String n = name.getText().toString().trim();
        String p = password.getText().toString().trim();
        String a = address.getText().toString().trim();
        boolean app = own.isChecked();
        if (app && (!n.matches("DIRECT-[A-Za-z0-9]{2}[ -~]*") || n.length() > 32)) {
            problem(name, R.string.s_bad_name);
        } else if (app && !p.matches("[A-Za-z0-9]{8,63}")) {
            problem(password, R.string.s_bad_password);
        } else if (!a.isEmpty() && !a.matches("(\\d{1,3}\\.){3}\\d{1,3}")) {
            problem(address, R.string.s_bad_address);
        } else {
            // Hidden fields may hold a half-typed edit, so keep what was saved before.
            prefs.save(app ? n : prefs.name(), app ? p : prefs.password(), app, a);
            finish();
        }
    }

    private void problem(EditText field, int message) {
        field.requestFocus();
        field.setError(getString(message));
    }
}
