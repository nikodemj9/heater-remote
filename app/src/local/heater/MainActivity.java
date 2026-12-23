package local.heater;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.Locale;

/** The only screen used day to day: room temperature, wanted temperature, on and off. */
public final class MainActivity extends Activity {
    static final int PORT = 5683;
    /** Comfortable room range. The heater itself would accept 1 to 37. */
    private static final int MIN = 10, MAX = 28, DEFAULT_TARGET = 21;
    private static final long SEND_DELAY = 900, SEND_LIMIT = 20_000;
    private static final long LONG_SEARCH = 150_000, BACKGROUND_LIMIT = 10 * 60_000;

    /** Shown on the setup screen to help with problems. */
    static volatile String diagnostics = "";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable shutdown = this::stopHeater, sendTarget = this::sendTarget;
    private final Runnable sendTimeout = this::commandFailed, tick = this::tick;

    private Ui ui;
    private Prefs prefs;
    private OwnNetwork network;
    private Heater heater;
    private String heaterConfig;
    private Heater.State state = new Heater.State();
    private boolean visible, searched, permissionAsked, askedByButton, failed;
    private long searchingSince, askedAt;
    private int session;
    private Integer wantedTarget;
    private Boolean wantedOn;

    private View controls, guide;
    private TextView room, target, activity, guideTitle, guideText;
    private ProgressBar progress;
    private Button lower, raise, power, guideButton;
    private Runnable guideAction;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = new Prefs(this);
        network = new OwnNetwork(getApplicationContext(), this::render);
        build();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        handler.removeCallbacks(shutdown);
        if (heater != null && !prefs.connection().equals(heaterConfig)) stopHeater();
        if (heater == null) {
            startHeater();
        } else {
            heater.refresh();
            if (!state.connected) searchingSince = SystemClock.elapsedRealtime();
        }
        tick();
    }

    @Override
    protected void onStop() {
        super.onStop();
        visible = false;
        handler.removeCallbacks(tick);
        // Stay connected for a while, so that coming back is instant.
        handler.postDelayed(shutdown, BACKGROUND_LIMIT);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        stopHeater();
    }

    // ------------------------------------------------------------------ connection

    private void startHeater() {
        int current = ++session;
        heaterConfig = prefs.connection();
        state = new Heater.State();
        searched = false;
        wantedOn = null;
        wantedTarget = null;
        searchingSince = SystemClock.elapsedRealtime();
        Heater.Listener listener = new Heater.Listener() {
            private void post(Runnable action) {
                handler.post(() -> {
                    if (heater != null && session == current) action.run();  // not from an earlier one
                });
            }

            @Override
            public void changed(Heater.State s) {
                post(() -> show(s));
            }

            @Override
            public void notFound() {
                post(() -> {
                    searched = true;
                    ensureNetwork();
                    render();
                });
            }

            @Override
            public void commandFailed() {
                post(MainActivity.this::commandFailed);
            }
        };
        heater = new Heater(prefs.lastHost(), prefs.address(), PORT, listener);
        new Thread(heater, "heater").start();
    }

    private void stopHeater() {
        if (heater != null) heater.stop();
        heater = null;
        network.stop();
    }

    /** The heater is on none of the phone's networks, so create the one it knows. */
    private void ensureNetwork() {
        if (!usesOwnNetwork() || !visible || !wifiOn()) return;
        network.check();
        if (network.status() == OwnNetwork.Status.ON || network.status() == OwnNetwork.Status.STARTING) return;
        if (OwnNetwork.permitted(this)) {
            network.start(prefs.name(), prefs.password());
        } else if (!permissionAsked) {
            askPermission();
        }
    }

    private boolean usesOwnNetwork() {
        return prefs.ready() && prefs.own() && OwnNetwork.supported(this);
    }

    private boolean wifiOn() {
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        return wifi != null && wifi.isWifiEnabled();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            ensureNetwork();
        } else if (askedByButton && SystemClock.elapsedRealtime() - askedAt < 700) {
            // Android refused without showing the question, so only the settings page is left.
            open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        }
        render();
    }

    private void askPermission() {
        askedByButton = permissionAsked;  // the first time, the app asks by itself
        permissionAsked = true;
        askedAt = SystemClock.elapsedRealtime();
        requestPermissions(OwnNetwork.permissions(), 1);
    }

    // ------------------------------------------------------------------ commands

    private void step(int change) {
        Integer now = shownTarget();
        wantedTarget = Math.max(MIN, Math.min(MAX, (now == null ? DEFAULT_TARGET : now) + change));
        failed = false;
        handler.removeCallbacks(sendTarget);
        handler.postDelayed(sendTarget, SEND_DELAY);
        startTimeout();
        render();
    }

    private void sendTarget() {
        if (heater == null || wantedTarget == null) return;
        boolean on = wantedOn != null ? wantedOn : state.on;
        if (on) {
            heater.turnOn(wantedTarget);  // also leaves the constant modes set on the heater itself
        } else {
            heater.setTarget(wantedTarget);
        }
    }

    private void togglePower() {
        if (heater == null) return;
        wantedOn = !(wantedOn != null ? wantedOn : state.on);
        failed = false;
        handler.removeCallbacks(sendTarget);
        if (wantedOn) {
            Integer now = shownTarget();
            wantedTarget = Math.max(MIN, Math.min(MAX, now == null ? DEFAULT_TARGET : now));
            heater.turnOn(wantedTarget);
        } else {
            wantedTarget = null;
            heater.turnOff();
        }
        startTimeout();
        render();
    }

    private void startTimeout() {
        handler.removeCallbacks(sendTimeout);
        handler.postDelayed(sendTimeout, SEND_LIMIT);
    }

    private void commandFailed() {
        if (wantedOn == null && wantedTarget == null) return;
        handler.removeCallbacks(sendTimeout);
        handler.removeCallbacks(sendTarget);
        wantedOn = null;
        wantedTarget = null;
        failed = true;
        render();
    }

    private Integer shownTarget() {
        return wantedTarget != null ? wantedTarget : state.target;
    }

    // ------------------------------------------------------------------ screen

    private void show(Heater.State s) {
        if (s.connected && !state.connected) prefs.connectedTo(s.host);
        if (!s.connected && state.connected) searchingSince = SystemClock.elapsedRealtime();
        state = s;
        if (wantedOn != null && wantedOn == s.on && (!s.on || s.auto)) wantedOn = null;
        if (wantedTarget != null && wantedTarget.equals(s.target) && wantedOn == null
                && (!s.on || s.auto)) {
            wantedTarget = null;
            handler.removeCallbacks(sendTarget);
        }
        if (wantedOn == null && wantedTarget == null) handler.removeCallbacks(sendTimeout);
        render();
    }

    private void tick() {
        render();
        handler.postDelayed(tick, 1000);
    }

    private void render() {
        updateDiagnostics();
        controls.setVisibility(state.connected ? View.VISIBLE : View.GONE);
        guide.setVisibility(state.connected ? View.GONE : View.VISIBLE);
        if (state.connected) {
            renderControls();
        } else {
            renderGuide();
        }
    }

    private void renderControls() {
        room.setText(state.room == null ? "–"
                : String.format(Locale.getDefault(), "%.1f°", state.room / 10f));
        Integer shown = shownTarget();
        target.setText(shown == null ? "–" : shown + "°");
        lower.setEnabled(shown == null || shown > MIN);
        raise.setEnabled(shown == null || shown < MAX);
        lower.setAlpha(lower.isEnabled() ? 1f : .35f);
        raise.setAlpha(raise.isEnabled() ? 1f : .35f);

        boolean on = wantedOn != null ? wantedOn : state.on;
        String label = getString(on ? R.string.turn_off : R.string.turn_on);
        if (!label.contentEquals(power.getText())) {
            power.setText(label);
            ui.fill(power, !on);
        }
        int message = wantedOn != null || wantedTarget != null ? R.string.sending
                : failed ? R.string.failed
                : !state.on ? R.string.is_off
                : !state.auto ? R.string.is_manual
                : state.heating ? R.string.is_heating : R.string.is_warm;
        setText(activity, message);
        activity.setTextColor(message == R.string.is_heating || message == R.string.failed ? ui.hot : ui.ink);
    }

    private void renderGuide() {
        boolean own = usesOwnNetwork();
        boolean waiting = false;
        if (!prefs.ready()) {
            guide(R.string.setup_title, R.string.setup_text, R.string.setup_button, this::openSetup);
        } else if (own && !wifiOn()) {
            guide(R.string.wifi_title, R.string.wifi_text, R.string.wifi_button, this::openWifi);
        } else if (own && searched && !OwnNetwork.permitted(this)) {
            guide(R.string.permission_title, R.string.permission_text, R.string.permission_button,
                    this::askPermission);
        } else if (searched && (own ? network.status() == OwnNetwork.Status.FAILED
                : Heater.localAddresses().isEmpty())) {
            guide(R.string.hotspot_title, R.string.hotspot_text, R.string.hotspot_button, this::openHotspot);
        } else {
            waiting = true;
            boolean late = SystemClock.elapsedRealtime() - searchingSince > LONG_SEARCH;
            guide(late ? R.string.long_title : R.string.search_title,
                    late ? R.string.long_text : R.string.search_text, 0, null);
        }
        progress.setVisibility(waiting ? View.VISIBLE : View.GONE);
    }

    private void guide(int title, int text, int button, Runnable action) {
        setText(guideTitle, title);
        setText(guideText, text);
        guideButton.setVisibility(button == 0 ? View.GONE : View.VISIBLE);
        if (button != 0) setText(guideButton, button);
        guideAction = action;
    }

    /** Changing a text only when needed keeps the screen reader from repeating it. */
    private void setText(TextView view, int text) {
        String value = getString(text);
        if (!value.contentEquals(view.getText())) view.setText(value);
    }

    private void updateDiagnostics() {
        diagnostics = "App 1.0, Android " + Build.VERSION.RELEASE + ", " + Build.MANUFACTURER + " " + Build.MODEL
                + "\nHeater: " + (state.connected ? "connected" : "not connected") + " " + state.host
                + "\nModel: " + state.model + ", firmware " + state.firmware
                + "\nOwn network: " + (usesOwnNetwork() ? network.detail() : "not used")
                + "\nPhone addresses: " + Heater.localAddresses()
                + "\nLast problem: " + (state.detail.isEmpty() ? "none" : state.detail);
    }

    private void openSetup() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    private void openWifi() {
        open(new Intent(Build.VERSION.SDK_INT >= 29 ? Settings.Panel.ACTION_WIFI : Settings.ACTION_WIFI_SETTINGS));
    }

    private void openHotspot() {
        // There is no official shortcut to this page, but almost every phone has this one.
        Intent direct = new Intent("android.settings.TETHER_SETTINGS");
        Intent classic = new Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings");
        if (!open(direct) && !open(classic)) open(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
    }

    private boolean open(Intent intent) {
        try {
            startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    private void build() {
        ui = new Ui(this);
        LinearLayout page = ui.page();

        LinearLayout main = ui.column();
        controls = main;
        LinearLayout roomCard = ui.card(main);
        roomCard.addView(ui.text(getString(R.string.room), 20, ui.dim));
        room = ui.figure(84);
        ui.add(roomCard, room, 6);
        activity = ui.text("", 20, ui.ink);
        activity.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(roomCard, activity, 8);

        LinearLayout targetCard = ui.card(main);
        targetCard.addView(ui.text(getString(R.string.target), 20, ui.dim));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        lower = stepButton("−", R.string.lower, -1);
        raise = stepButton("+", R.string.raise, 1);
        target = ui.figure(64);
        target.setGravity(Gravity.CENTER);
        target.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        row.addView(lower, new LinearLayout.LayoutParams(ui.dp(88), ui.dp(88)));
        row.addView(target, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(raise, new LinearLayout.LayoutParams(ui.dp(88), ui.dp(88)));
        ui.add(targetCard, row, 10);

        power = ui.button("", 28, true);
        power.setMinHeight(ui.dp(92));
        power.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            togglePower();
        });
        ui.add(main, power, 16);
        ui.add(page, main, 0);

        LinearLayout help = ui.column();
        guide = help;
        LinearLayout helpCard = ui.card(help);
        progress = new ProgressBar(this);
        helpCard.addView(progress, new LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)));
        guideTitle = ui.text("", 28, ui.ink);
        guideTitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(helpCard, guideTitle, 12);
        guideText = ui.text("", 22, ui.ink);
        ui.add(helpCard, guideText, 16);
        guideButton = ui.button("", 24, true);
        guideButton.setMinHeight(ui.dp(80));
        guideButton.setOnClickListener(v -> {
            if (guideAction != null) guideAction.run();
        });
        ui.add(helpCard, guideButton, 24);
        ui.add(page, help, 0);

        View space = new View(this);
        page.addView(space, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView setup = ui.text(getString(R.string.settings), 16, ui.dim);
        setup.setGravity(Gravity.CENTER);
        setup.setMinHeight(ui.dp(48));
        setup.setOnClickListener(v -> openSetup());
        LinearLayout.LayoutParams bottom = new LinearLayout.LayoutParams(-2, -2);
        bottom.gravity = Gravity.CENTER_HORIZONTAL;
        bottom.topMargin = ui.dp(16);
        setup.setPadding(ui.dp(24), 0, ui.dp(24), 0);
        page.addView(setup, bottom);
    }

    private Button stepButton(String sign, int description, int change) {
        Button button = ui.button(sign, 40, false);
        button.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 44);
        button.setPadding(0, 0, 0, ui.dp(4));
        button.setIncludeFontPadding(false);
        button.setContentDescription(getString(description));
        button.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            step(change);
        });
        return button;
    }
}
