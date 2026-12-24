package local.heater;

import android.content.Context;
import android.content.SharedPreferences;
import java.security.SecureRandom;

/** Saved setup. */
final class Prefs {
    private final SharedPreferences store;

    Prefs(Context context) {
        store = context.getSharedPreferences("heater", Context.MODE_PRIVATE);
        if (!store.contains("password")) {
            String letters = "abcdefghjkmnpqrstuvwxyz23456789";  // without look-alikes
            SecureRandom random = new SecureRandom();
            StringBuilder password = new StringBuilder();
            for (int i = 0; i < 10; i++) password.append(letters.charAt(random.nextInt(letters.length())));
            store.edit().putString("password", password.toString()).apply();
        }
    }

    boolean ready() {
        return store.getBoolean("ready", false);
    }

    boolean own() {
        return store.getBoolean("own", false);
    }

    /** Android requires names of app-made networks to start with DIRECT- and two characters. */
    String name() {
        return store.getString("name", "DIRECT-GR-Heater");
    }

    String password() {
        return store.getString("password", "");
    }

    String address() {
        return store.getString("address", "");
    }

    String lastHost() {
        return store.getString("host", null);
    }

    /** Changes whenever the connection has to be made again. */
    String connection() {
        return ready() + "|" + own() + "|" + name() + "|" + password() + "|" + address();
    }

    void save(String name, String password, boolean own, String address) {
        store.edit().putString("name", name).putString("password", password).putBoolean("own", own)
                .putString("address", address).putBoolean("ready", true).apply();
    }

    void connectedTo(String host) {
        store.edit().putString("host", host).putBoolean("ready", true).apply();
    }
}
