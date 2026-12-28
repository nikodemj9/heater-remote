package local.heater;

import android.content.Context;
import android.content.SharedPreferences;

/** Saved setup. */
final class Prefs {
    private final SharedPreferences store;

    Prefs(Context context) {
        store = context.getSharedPreferences("heater", Context.MODE_PRIVATE);
    }

    boolean ready() {
        return store.getBoolean("ready", false);
    }

    String address() {
        return store.getString("address", "");
    }

    String lastHost() {
        return store.getString("host", null);
    }

    /** Changes whenever the connection has to be made again. */
    String connection() {
        return ready() + "|" + address();
    }

    void save(String address) {
        store.edit().putString("address", address).putBoolean("ready", true).apply();
    }

    void connectedTo(String host) {
        store.edit().putString("host", host).putBoolean("ready", true).apply();
    }
}
