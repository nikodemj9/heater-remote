package local.heater;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

/**
 * A small WiFi network created by this app, which the heater joins like any other.
 *
 * It is a WiFi Direct group. Android lets an app choose its name and password (from
 * Android 10), and it works without a SIM card, mobile data or the hotspot settings.
 */
final class OwnNetwork {
    enum Status { OFF, STARTING, ON, FAILED }

    private static final int ATTEMPTS = 4;

    private final Context context;
    private final Runnable changed;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WifiP2pManager manager;
    private WifiP2pManager.Channel channel;
    private Status status = Status.OFF;
    private int session;
    private String detail = "";

    OwnNetwork(Context context, Runnable changed) {
        this.context = context;
        this.changed = changed;
    }

    static boolean supported(Context context) {
        return Build.VERSION.SDK_INT >= 29
                && context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT);
    }

    static String[] permissions() {
        return Build.VERSION.SDK_INT >= 33
                ? new String[] {Manifest.permission.NEARBY_WIFI_DEVICES}
                : new String[] {Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION};
    }

    static boolean permitted(Context context) {
        return context.checkSelfPermission(permissions()[0]) == PackageManager.PERMISSION_GRANTED;
    }

    Status status() {
        return status;
    }

    String detail() {
        return status + (detail.isEmpty() ? "" : " (" + detail + ")");
    }

    void start(String name, String password) {
        if (status == Status.STARTING || status == Status.ON) return;
        manager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        channel = manager == null ? null : manager.initialize(context, Looper.getMainLooper(), () -> {
            channel = null;
            set(Status.OFF, "channel lost");
        });
        if (channel == null) {
            set(Status.FAILED, "no WiFi Direct");
            return;
        }
        int current = ++session;
        set(Status.STARTING, "");
        // A group left over from an earlier run would block the new one.
        manager.removeGroup(channel, listener(
                () -> handler.postDelayed(() -> create(current, name, password, 1), 500),
                reason -> create(current, name, password, 1)));
    }

    @SuppressLint("MissingPermission")
    private void create(int current, String name, String password, int attempt) {
        if (current != session || channel == null) return;
        try {
            WifiP2pConfig config = new WifiP2pConfig.Builder()
                    .setNetworkName(name)
                    .setPassphrase(password)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                    .build();
            manager.createGroup(channel, config, listener(
                    () -> {
                        if (current == session) set(Status.ON, "");
                    },
                    reason -> {
                        if (current != session) return;
                        if (attempt < ATTEMPTS && reason != WifiP2pManager.P2P_UNSUPPORTED) {
                            handler.postDelayed(() -> create(current, name, password, attempt + 1), 1500);
                        } else {
                            set(Status.FAILED, "error " + reason);
                        }
                    }));
        } catch (RuntimeException e) {  // missing permission or a name Android rejects
            set(Status.FAILED, String.valueOf(e.getMessage()));
        }
    }

    /** Notices when Android has taken the network down, for example after WiFi was switched off. */
    @SuppressLint("MissingPermission")
    void check() {
        if (status != Status.ON || channel == null) return;
        int current = session;
        try {
            manager.requestGroupInfo(channel, group -> {
                if (current != session || status != Status.ON) return;
                if (group == null || !group.isGroupOwner()) {
                    stop();
                    changed.run();
                } else {
                    detail = group.getClientList().size() + " joined";
                }
            });
        } catch (SecurityException e) {
            stop();
        }
    }

    void stop() {
        session++;
        if (channel != null) {
            WifiP2pManager.Channel closing = channel;
            channel = null;
            if (status != Status.OFF) {
                manager.removeGroup(closing, listener(closing::close, reason -> closing.close()));
            } else {
                closing.close();
            }
        }
        status = Status.OFF;
        detail = "";
    }

    private void set(Status status, String detail) {
        this.status = status;
        this.detail = detail;
        changed.run();
    }

    private interface Failure {
        void run(int reason);
    }

    private static WifiP2pManager.ActionListener listener(Runnable success, Failure failure) {
        return new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                success.run();
            }

            @Override
            public void onFailure(int reason) {
                failure.run(reason);
            }
        };
    }
}
