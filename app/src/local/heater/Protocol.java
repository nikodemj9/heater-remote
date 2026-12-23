package local.heater;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The heater's message format: CoAP packets carrying encrypted JSON.
 *
 * Worked out from https://github.com/tinkerologie/philips-airctrl (Apache-2.0).
 */
final class Protocol {
    static final int GET = 1, POST = 2;
    static final int CON = 0, NON = 1, ACK = 2, RST = 3;
    static final int OBSERVE = 6, PATH = 11, BLOCK2 = 23;

    private Protocol() {}

    static final class Message {
        int kind, code, mid;
        String token = "";
        final Map<Integer, byte[]> options = new HashMap<>();
        byte[] payload = new byte[0];

        String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------ encryption

    static String encrypt(int counter, String text) throws GeneralSecurityException {
        String key = String.format(Locale.ROOT, "%08X", counter);
        byte[] secret = cipher(Cipher.ENCRYPT_MODE, key).doFinal(text.getBytes(StandardCharsets.UTF_8));
        String body = key + hex(secret);
        return body + digest("SHA-256", body);
    }

    static String decrypt(String message) throws GeneralSecurityException, IOException {
        if (message.length() < 8 + 32 + 64) throw new IOException("status too short");
        String body = message.substring(0, message.length() - 64);
        if (!digest("SHA-256", body).equals(message.substring(body.length()))) {
            throw new IOException("damaged status");
        }
        byte[] plain = cipher(Cipher.DECRYPT_MODE, body.substring(0, 8)).doFinal(unhex(body.substring(8)));
        return new String(plain, StandardCharsets.UTF_8);
    }

    private static Cipher cipher(int mode, String key) throws GeneralSecurityException {
        byte[] material = digest("MD5", "JiangPan" + key).getBytes(StandardCharsets.US_ASCII);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(mode, new SecretKeySpec(material, 0, 16, "AES"), new IvParameterSpec(material, 16, 16));
        return cipher;
    }

    private static String digest(String algorithm, String text) throws GeneralSecurityException {
        return hex(MessageDigest.getInstance(algorithm).digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    static String hex(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 2);
        for (byte b : data) {
            out.append(Character.toUpperCase(Character.forDigit(b >> 4 & 15, 16)));
            out.append(Character.toUpperCase(Character.forDigit(b & 15, 16)));
        }
        return out.toString();
    }

    private static byte[] unhex(String text) throws IOException {
        if (text.length() % 2 != 0) throw new IOException("bad hex");
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int high = Character.digit(text.charAt(2 * i), 16), low = Character.digit(text.charAt(2 * i + 1), 16);
            if (high < 0 || low < 0) throw new IOException("bad hex");
            out[i] = (byte) (high << 4 | low);
        }
        return out;
    }

    // ------------------------------------------------------------------ CoAP

    /** Builds a packet. {@code option} may be 0 for none; it is OBSERVE or BLOCK2 otherwise. */
    static byte[] encode(int kind, int code, int mid, byte[] token, String path, int option,
                         byte[] optionValue, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x40 | kind << 4 | token.length);
        out.write(code);
        out.write(mid >> 8);
        out.write(mid);
        out.write(token, 0, token.length);
        int previous = 0;
        if (option == OBSERVE) previous = option(out, previous, option, optionValue);
        if (path != null) {
            for (String part : path.split("/")) {
                previous = option(out, previous, PATH, part.getBytes(StandardCharsets.UTF_8));
            }
        }
        if (option == BLOCK2) option(out, previous, option, optionValue);
        if (payload.length > 0) {
            out.write(0xFF);
            out.write(payload, 0, payload.length);
        }
        return out.toByteArray();
    }

    /** All options used here have numbers and lengths small enough for the one-byte forms. */
    private static int option(ByteArrayOutputStream out, int previous, int number, byte[] value) {
        out.write((number - previous) << 4 | value.length);
        out.write(value, 0, value.length);
        return number;
    }

    static Message decode(byte[] data, int size) throws IOException {
        try {
            if (size < 4 || (data[0] >> 6 & 3) != 1) throw new IOException("not CoAP");
            Message m = new Message();
            int tokenLength = data[0] & 15;
            m.kind = data[0] >> 4 & 3;
            m.code = data[1] & 255;
            m.mid = (data[2] & 255) << 8 | data[3] & 255;
            m.token = hex(copy(data, 4, tokenLength, size));
            int pos = 4 + tokenLength, number = 0;
            while (pos < size) {
                int head = data[pos++] & 255;
                if (head == 255) {
                    m.payload = copy(data, pos, size - pos, size);
                    break;
                }
                int[] lengths = {head >> 4, head & 15};
                for (int i = 0; i < 2; i++) {
                    if (lengths[i] == 13) {
                        lengths[i] = (data[pos++] & 255) + 13;
                    } else if (lengths[i] == 14) {
                        lengths[i] = ((data[pos] & 255) << 8 | data[pos + 1] & 255) + 269;
                        pos += 2;
                    } else if (lengths[i] == 15) {
                        throw new IOException("bad option");
                    }
                }
                number += lengths[0];
                m.options.put(number, copy(data, pos, lengths[1], size));
                pos += lengths[1];
            }
            return m;
        } catch (IndexOutOfBoundsException e) {
            throw new IOException("truncated CoAP");
        }
    }

    private static byte[] copy(byte[] data, int from, int length, int size) throws IOException {
        if (from + length > size) throw new IOException("truncated CoAP");
        byte[] out = new byte[length];
        System.arraycopy(data, from, out, 0, length);
        return out;
    }

    static int number(byte[] value) {
        int out = 0;
        if (value != null) for (byte b : value) out = out << 8 | b & 255;
        return out;
    }

    static byte[] bytes(int value) {
        if (value == 0) return new byte[0];
        if (value < 256) return new byte[] {(byte) value};
        if (value < 65536) return new byte[] {(byte) (value >> 8), (byte) value};
        return new byte[] {(byte) (value >> 16), (byte) (value >> 8), (byte) value};
    }
}
