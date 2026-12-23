package local.heater;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Finds a Philips CX3120 on any network this phone is part of and keeps talking to it.
 *
 * Runs on its own thread. Field meanings come from
 * https://github.com/mrverrall/philips-heater-coap (MIT) and
 * https://github.com/tinkerologie/ha-philips-airpurifier (Apache-2.0).
 */
final class Heater implements Runnable {
    private static final String POWER = "D03102", MODE_A = "D0310A", MODE_B = "D0310C";
    private static final String TARGET = "D0310E", ROOM = "D03224", HEATING = "D0313F";
    private static final String MODEL = "D01S05", FIRMWARE = "D01S12";
    /** Off timer (0 none, 2 one hour, then one more hour per step) and the minutes it has left. */
    private static final String TIMER = "D03110", TIMER_LEFT = "D03211";
    /** The heating modes, as the heater numbers them. */
    static final int AUTO = 0, HIGH = 65, LOW = 66, MEDIUM = 67, FAN = -127;
    /** Does nothing on the heater except make it send its status. */
    private static final String TICKLE = "D03182";

    private static final String STATUS = "sys/dev/status", CONTROL = "sys/dev/control";
    private static final String SYNC = "sys/dev/sync", INFO = "sys/dev/info";
    private static final int FIRST_STATUS_WAIT = 3000, IDLE_LIMIT = 45000;
    private static final int GROUP = 32;
    private static final byte[] NOTHING = new byte[0];

    /** What the screen needs to know. */
    static final class State {
        boolean connected, on, auto, heating;
        /** One of the mode constants, the timer setting and its minutes left; null when unknown. */
        Integer mode, timer, timerLeft;
        /** Room temperature in tenths of a degree, or null when unknown. */
        Integer room;
        Integer target;
        String model = "", firmware = "", host = "", detail = "";
    }

    interface Listener {
        /** Called on the heater thread. */
        void changed(State state);

        /** Called on the heater thread when a search over all networks found nothing. */
        void notFound();

        /** Called on the heater thread when a command could not be confirmed. */
        void commandFailed();
    }

    private static final class Offline extends Exception {
        Offline(String message) {
            super(message);
        }
    }

    private final Listener listener;
    private final int port;
    private final SecureRandom random = new SecureRandom();
    private final Object lock = new Object();
    private Map<String, Integer> pending;  // guarded by lock
    private volatile boolean stopped, refreshWanted;
    private volatile String fixedHost;

    // Everything below belongs to the heater thread.
    private String host;
    private InetAddress address;
    private DatagramSocket socket;
    private JSONObject status = new JSONObject();
    private boolean connected;
    private String detail = "";
    private long updated;
    private int updates, counter, mid, tickle;
    private final ArrayDeque<String> statusTokens = new ArrayDeque<>();
    private String replyToken;
    private Protocol.Message reply;
    private String blockToken;
    private byte[] blockData = NOTHING;

    Heater(String lastHost, String fixedHost, int port, Listener listener) {
        this.host = lastHost;
        this.fixedHost = fixedHost;
        this.port = port;
        this.listener = listener;
        this.mid = random.nextInt(65536);
    }

    // ------------------------------------------------------------------ used by the screen

    /** Turns heating on, keeping the room at {@code target} degrees. */
    void turnOn(int target) {
        Map<String, Integer> values = new HashMap<>();
        values.put(POWER, 1);
        values.put(MODE_A, 3);
        values.put(MODE_B, 0);
        values.put(TARGET, target);
        submit(values);
    }

    /** Turns the heater on in one of the modes, with a new wanted temperature if one is given. */
    void setMode(int mode, Integer target) {
        Map<String, Integer> values = new HashMap<>();
        values.put(POWER, 1);
        values.put(MODE_A, mode == FAN ? 1 : 3);
        values.put(MODE_B, mode);
        if (target != null) values.put(TARGET, target);
        submit(values);
    }

    void setTimer(int setting) {
        submit(new HashMap<>(Collections.singletonMap(TIMER, setting)));
    }

    void turnOff() {
        submit(new HashMap<>(Collections.singletonMap(POWER, 0)));
    }

    void setTarget(int target) {
        submit(new HashMap<>(Collections.singletonMap(TARGET, target)));
    }

    private void submit(Map<String, Integer> values) {
        synchronized (lock) {
            if (pending == null) pending = new HashMap<>();
            if (values.containsKey(POWER) && values.get(POWER) == 0) {
                pending.remove(MODE_A);
                pending.remove(MODE_B);
                pending.remove(TIMER);
            }
            pending.putAll(values);
        }
    }

    void refresh() {
        refreshWanted = true;
    }

    void stop() {
        stopped = true;
    }

    // ------------------------------------------------------------------ main loop

    @Override
    public void run() {
        while (!stopped) {
            boolean searching = true;
            try {
                connect();
                searching = false;
                while (!stopped) {
                    Map<String, Integer> values = takePending();
                    if (values != null) {
                        runCommand(values);
                    } else {
                        pump(200);
                    }
                    if (refreshWanted || now() - updated > IDLE_LIMIT) {
                        refreshWanted = false;
                        requestStatus();
                    }
                }
            } catch (Offline | IOException | GeneralSecurityException | RuntimeException e) {
                detail = String.valueOf(e.getMessage());
            }
            connected = false;
            close();
            if (stopped) return;
            boolean dropped = takePending() != null;
            publish();
            if (dropped) listener.commandFailed();
            if (searching) listener.notFound();
            sleep(1000);
        }
    }

    private Map<String, Integer> takePending() {
        synchronized (lock) {
            Map<String, Integer> values = pending;
            pending = null;
            return values;
        }
    }

    private void connect() throws Offline, IOException, GeneralSecurityException {
        long began = now();
        String fixed = fixedHost;
        String found = fixed != null && !fixed.isEmpty() ? fixed : discover(host, localAddresses());
        if (found == null) {
            throw new Offline("no heater on " + localAddresses() + ", searched " + (now() - began) + " ms");
        }
        if (!found.equals(host)) status = new JSONObject();
        host = found;
        address = InetAddress.getByName(found);
        close();
        socket = new DatagramSocket();
        socket.setReceiveBufferSize(1 << 18);
        sync();
        requestStatus();
    }

    private void close() {
        if (socket != null) socket.close();
        socket = null;
        statusTokens.clear();
        replyToken = blockToken = null;
        blockData = NOTHING;
    }

    private void runCommand(Map<String, Integer> values)
            throws Offline, IOException, GeneralSecurityException {
        String model = status.optString(MODEL);
        if (!model.isEmpty() && !model.toUpperCase(java.util.Locale.ROOT).startsWith("CX3")) {
            detail = "wrong model " + model;
            publish();
            listener.commandFailed();
            return;
        }
        boolean confirmed = false;
        try {
            observe();
            pump(200);
            if (writeInOrder(values)) {
                requestStatus();
                // The first reading can still predate the change.
                for (long end = now() + 2500; !(confirmed = matches(values)) && now() < end; ) pump(200);
            }
        } finally {
            if (!confirmed) listener.commandFailed();
        }
        publish();
    }

    /**
     * The heater is known to take the mode and the temperature as separate commands. Auto
     * goes before its temperature; other modes after it, so that they are what stays. The
     * timer comes last, when the heater is on.
     */
    private boolean writeInOrder(Map<String, Integer> values)
            throws Offline, IOException, GeneralSecurityException {
        Map<String, Integer> mode = new HashMap<>(values);
        Integer target = mode.remove(TARGET), timer = mode.remove(TIMER);
        boolean targetFirst = target != null && mode.containsKey(MODE_B) && mode.get(MODE_B) != AUTO;
        if (targetFirst && !write(Collections.singletonMap(TARGET, target), 3)) return false;
        if (!mode.isEmpty() && !write(mode, 3)) return false;
        if (!targetFirst && target != null && !write(Collections.singletonMap(TARGET, target), 3)) return false;
        return timer == null || write(Collections.singletonMap(TIMER, timer), 3);
    }

    private boolean matches(Map<String, Integer> values) {
        for (Map.Entry<String, Integer> e : values.entrySet()) {
            if (status.has(e.getKey()) && status.optInt(e.getKey(), Integer.MIN_VALUE) != e.getValue()) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ talking to the heater

    private byte[] token() {
        byte[] token = new byte[4];
        random.nextBytes(token);
        return token;
    }

    private String send(int code, String path, int option, byte[] value, byte[] payload) throws IOException {
        byte[] token = token();
        mid = mid + 1 & 0xFFFF;
        byte[] packet = Protocol.encode(Protocol.NON, code, mid, token, path, option, value, payload);
        socket.send(new DatagramPacket(packet, packet.length, address, port));
        return Protocol.hex(token);
    }

    /** Receives at most one packet and files it. */
    private void pump(int timeout) throws IOException {
        byte[] buffer = new byte[65535];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        socket.setSoTimeout(Math.max(timeout, 1));
        Protocol.Message m;
        try {
            socket.receive(packet);
            if (!packet.getAddress().equals(address)) return;
            m = Protocol.decode(buffer, packet.getLength());
        } catch (SocketTimeoutException e) {
            return;
        } catch (IOException e) {  // a stray packet, or "port unreachable" while the heater starts
            sleep(20);
            return;
        }
        boolean known = m.token.equals(replyToken) || m.token.equals(blockToken) || statusTokens.contains(m.token);
        if (m.kind == Protocol.CON || !known && m.kind == Protocol.NON) {
            int answer = known ? Protocol.ACK : Protocol.RST;
            byte[] data = Protocol.encode(answer, 0, m.mid, NOTHING, null, 0, NOTHING, NOTHING);
            socket.send(new DatagramPacket(data, data.length, address, packet.getPort()));
        }
        if (m.token.equals(replyToken)) {
            reply = m;
        } else if (known) {
            collectStatus(m);
        }
    }

    private void collectStatus(Protocol.Message m) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        if (m.token.equals(blockToken)) all.write(blockData);
        blockToken = null;
        all.write(m.payload);
        int block = Protocol.number(m.options.get(Protocol.BLOCK2));
        if ((block & 8) != 0) {  // a long status split into parts: ask for the next one
            blockData = all.toByteArray();
            blockToken = send(Protocol.GET, STATUS, Protocol.BLOCK2,
                    Protocol.bytes((block >> 4) + 1 << 4 | block & 7), NOTHING);
            return;
        }
        try {
            String text = Protocol.decrypt(new String(all.toByteArray(), StandardCharsets.UTF_8));
            JSONObject reported = new JSONObject(text).getJSONObject("state").getJSONObject("reported");
            // Replies to commands carry only some of the fields, so merge.
            for (Iterator<String> keys = reported.keys(); keys.hasNext(); ) {
                String key = keys.next();
                status.put(key, reported.get(key));
            }
        } catch (JSONException | GeneralSecurityException | IOException e) {
            return;  // the heater occasionally sends a damaged status; the next one is fine
        }
        updated = now();
        updates++;
        connected = true;
        detail = "";
        publish();
    }

    private Protocol.Message ask(String path, byte[] payload, int timeout) throws IOException {
        reply = null;
        replyToken = send(Protocol.POST, path, 0, NOTHING, payload);
        for (long end = now() + timeout; reply == null && now() < end && !stopped; ) pump(200);
        replyToken = null;
        return reply;
    }

    private void sync() throws Offline, IOException {
        for (int i = 0; i < 4 && !stopped; i++) {
            Protocol.Message m = ask(SYNC, Protocol.hex(token()).getBytes(StandardCharsets.US_ASCII), 2000);
            if (m != null && m.text().matches("[0-9A-Fa-f]{8}")) {
                counter = (int) Long.parseLong(m.text(), 16);
                return;
            }
        }
        throw new Offline("heater at " + host + " does not answer");
    }

    private void observe() throws IOException {
        while (statusTokens.size() > 3) statusTokens.removeFirst();
        statusTokens.addLast(send(Protocol.GET, STATUS, Protocol.OBSERVE, NOTHING, NOTHING));
    }

    private boolean write(Map<String, Integer> values, int attempts)
            throws Offline, IOException, GeneralSecurityException {
        String text;
        try {
            JSONObject desired = new JSONObject();
            desired.put("CommandType", "app").put("DeviceId", "").put("EnduserId", "");
            for (Map.Entry<String, Integer> e : values.entrySet()) desired.put(e.getKey(), e.getValue());
            text = new JSONObject().put("state", new JSONObject().put("desired", desired)).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        for (int i = 0; i < attempts && !stopped; i++) {
            counter++;
            byte[] payload = Protocol.encrypt(counter, text).getBytes(StandardCharsets.US_ASCII);
            Protocol.Message m = ask(CONTROL, payload, 3000);
            try {
                if (m != null && "success".equals(new JSONObject(m.text()).optString("status"))) return true;
            } catch (JSONException e) {
                // fall through and try again
            }
            sync();
        }
        return false;
    }

    /** Subscribes to the status and waits until one arrives. */
    private void requestStatus() throws Offline, IOException, GeneralSecurityException {
        observe();
        if (waitStatus()) return;
        for (int i = 0; i < 3 && !stopped; i++) {
            // Some firmware only sends its status after something is written.
            observe();
            pump(300);
            tickle ^= 1;
            write(Collections.singletonMap(TICKLE, tickle), 1);
            if (waitStatus()) {
                observe();  // a write ends the previous subscription
                return;
            }
        }
        throw new Offline("heater at " + host + " sends no readings");
    }

    private boolean waitStatus() throws IOException {
        int before = updates;
        for (long end = now() + FIRST_STATUS_WAIT; updates == before && now() < end && !stopped; ) pump(200);
        return updates != before;
    }

    private void publish() {
        State s = new State();
        s.connected = connected;
        s.on = status.optInt(POWER) == 1;
        s.auto = status.optInt(MODE_B, 1) == AUTO;
        s.mode = status.has(MODE_B) ? (Integer) status.optInt(MODE_B) : null;
        s.timer = status.has(TIMER) ? (Integer) status.optInt(TIMER) : null;
        s.timerLeft = status.has(TIMER_LEFT) ? (Integer) status.optInt(TIMER_LEFT) : null;
        int heat = status.optInt(HEATING);
        s.heating = s.on && heat >= 65 && heat <= 67;
        s.room = status.has(ROOM) ? (Integer) status.optInt(ROOM) : null;
        s.target = status.has(TARGET) ? (Integer) status.optInt(TARGET) : null;
        s.model = status.optString(MODEL);
        s.firmware = status.optString(FIRMWARE);
        s.host = host == null ? "" : host;
        s.detail = detail;
        listener.changed(s);
    }

    // ------------------------------------------------------------------ finding the heater

    /** This phone's own addresses on WiFi, hotspot and WiFi Direct networks. */
    static List<String> localAddresses() {
        List<String> found = new ArrayList<>();
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback()
                        || nic.getName().matches("(rmnet|ccmni|pdp|wwan|tun|ppp|v4-|clat|dummy).*")) continue;
                for (InterfaceAddress a : nic.getInterfaceAddresses()) {
                    InetAddress ip = a.getAddress();
                    if (ip instanceof Inet4Address && ip.isSiteLocalAddress()) found.add(ip.getHostAddress());
                }
            }
        } catch (IOException | NullPointerException e) {
            // no usable network right now
        }
        return found;
    }

    /** Asks every address on the given networks whether it is the heater. */
    String discover(String first, Collection<String> own) throws IOException {
        LinkedHashSet<String> targets = new LinkedHashSet<>();
        if (first != null && !first.isEmpty()) targets.add(first);
        for (String ip : own) {
            String prefix = ip.substring(0, ip.lastIndexOf('.') + 1);
            for (int i = 1; i < 255; i++) targets.add(prefix + i);
        }
        targets.removeAll(own);
        if (targets.isEmpty()) return null;
        // Identity first. Some firmware may not answer that, so then try the handshake.
        for (int round = 0; round < 3 && !stopped; round++) {
            String found = askAll(new ArrayList<>(targets), round < 2);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * Sends one question to every address and returns the first heater that answers.
     *
     * Packets to addresses where nothing lives stay in a socket's buffer for seconds, so
     * each small group of addresses gets its own socket and no send ever waits.
     */
    private String askAll(List<String> targets, boolean info) throws IOException {
        List<DatagramChannel> channels = new ArrayList<>();
        try (Selector selector = Selector.open()) {
            for (int i = 0; i < targets.size(); i++) {
                if (i % GROUP == 0) {
                    DatagramChannel channel = DatagramChannel.open();
                    channels.add(channel);
                    channel.configureBlocking(false);
                    channel.register(selector, SelectionKey.OP_READ);
                    sleep(10);
                }
                byte[] payload = info ? NOTHING : Protocol.hex(token()).getBytes(StandardCharsets.US_ASCII);
                byte[] p = Protocol.encode(Protocol.NON, info ? Protocol.GET : Protocol.POST, i + 1,
                        token(), info ? INFO : SYNC, 0, NOTHING, payload);
                try {
                    channels.get(channels.size() - 1).send(ByteBuffer.wrap(p),
                            new InetSocketAddress(InetAddress.getByName(targets.get(i)), port));
                } catch (IOException e) {
                    // that address is not reachable
                }
            }
            ByteBuffer buffer = ByteBuffer.allocate(4096);
            for (long end = now() + 1500; now() < end && !stopped; ) {
                selector.select(Math.max(1, end - now()));
                for (SelectionKey key : selector.selectedKeys()) {
                    try {
                        buffer.clear();
                        InetSocketAddress from =
                                (InetSocketAddress) ((DatagramChannel) key.channel()).receive(buffer);
                        if (from == null) continue;
                        String text = Protocol.decode(buffer.array(), buffer.position()).text();
                        String ip = from.getAddress().getHostAddress();
                        if (text.matches("[0-9A-Fa-f]{8}")) return ip;
                        if (new JSONObject(text).optString("modelid").startsWith("CX3")) return ip;
                    } catch (IOException | JSONException e) {
                        // not the heater
                    }
                }
                selector.selectedKeys().clear();
            }
        } finally {
            for (DatagramChannel channel : channels) channel.close();
        }
        return null;
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    private static void sleep(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
