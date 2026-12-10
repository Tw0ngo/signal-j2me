import java.util.Vector;

/** String helpers missing from CLDC 1.1. */
final class Util {
    private Util() {}

    static String[] split(String s, char sep) {
        Vector v = new Vector();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == sep) {
                v.addElement(s.substring(start, i));
                start = i + 1;
            }
        }
        v.addElement(s.substring(start));
        String[] out = new String[v.size()];
        v.copyInto(out);
        return out;
    }

    /** One protocol row: tab-separated fields, unescaped. */
    static String[] fields(String row) {
        String[] f = split(row, '\t');
        for (int i = 0; i < f.length; i++) f[i] = unesc(f[i]);
        return f;
    }

    static String esc(String s) {
        StringBuffer b = new StringBuffer(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') b.append("\\\\");
            else if (c == '\t') b.append("\\t");
            else if (c == '\n') b.append("\\n");
            else if (c != '\r') b.append(c);
        }
        return b.toString();
    }

    static String unesc(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuffer b = new StringBuffer(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                b.append(n == 'n' ? '\n' : n == 't' ? '\t' : n);
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    static byte[] utf8(String s) {
        byte[] buf = new byte[s.length() * 3];
        int p = 0;
        for (int i = 0; i < s.length(); i++) {
            int c = s.charAt(i);
            if (c < 0x80) {
                buf[p++] = (byte) c;
            } else if (c < 0x800) {
                buf[p++] = (byte) (0xc0 | (c >> 6));
                buf[p++] = (byte) (0x80 | (c & 0x3f));
            } else if (c >= 0xd800 && c <= 0xdfff) {
                buf[p++] = (byte) '?';   // no emoji from the phone keyboard anyway
            } else {
                buf[p++] = (byte) (0xe0 | (c >> 12));
                buf[p++] = (byte) (0x80 | ((c >> 6) & 0x3f));
                buf[p++] = (byte) (0x80 | (c & 0x3f));
            }
        }
        byte[] out = new byte[p];
        System.arraycopy(buf, 0, out, 0, p);
        return out;
    }

    static String fromUtf8(byte[] b) {
        StringBuffer s = new StringBuffer(b.length);
        int i = 0;
        while (i < b.length) {
            int c = b[i++] & 0xff;
            if (c < 0x80) {
                s.append((char) c);
            } else if (c >= 0xc0 && c < 0xe0 && i < b.length) {
                s.append((char) (((c & 0x1f) << 6) | (b[i++] & 0x3f)));
            } else if (c >= 0xe0 && c < 0xf0 && i + 1 < b.length) {
                s.append((char) (((c & 0x0f) << 12) | ((b[i] & 0x3f) << 6) | (b[i + 1] & 0x3f)));
                i += 2;
            } else {
                if (c >= 0xf0) i += 3;
                s.append('?');
            }
        }
        return s.toString();
    }

    /** "ABcd efgh 23" -> "abcdefgh23" */
    static String normalizeKey(String raw) {
        StringBuffer b = new StringBuffer();
        String s = raw.toLowerCase();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) b.append(c);
        }
        return b.toString();
    }

    static boolean validKey(String k) {
        if (k.length() != 26) return false;
        for (int i = 0; i < 26; i++) {
            char c = k.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '2' && c <= '7'))) return false;
        }
        return true;
    }

    static String two(int n) {
        return n < 10 ? "0" + n : String.valueOf(n);
    }

    private static final String B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    static String base64(byte[] b, int off, int len) {
        StringBuffer s = new StringBuffer((len + 2) / 3 * 4);
        for (int i = 0; i < len; i += 3) {
            int n = (b[off + i] & 0xff) << 16;
            if (i + 1 < len) n |= (b[off + i + 1] & 0xff) << 8;
            if (i + 2 < len) n |= b[off + i + 2] & 0xff;
            s.append(B64.charAt((n >> 18) & 63));
            s.append(B64.charAt((n >> 12) & 63));
            s.append(i + 1 < len ? B64.charAt((n >> 6) & 63) : '=');
            s.append(i + 2 < len ? B64.charAt(n & 63) : '=');
        }
        return s.toString();
    }

    static byte[] unbase64(String s) {
        int len = s.length();
        while (len > 0 && s.charAt(len - 1) == '=') len--;
        byte[] out = new byte[len * 3 / 4];
        int p = 0, acc = 0, bits = 0;
        for (int i = 0; i < len; i++) {
            int v = B64.indexOf(s.charAt(i));
            if (v < 0) continue;
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                if (p < out.length) out[p++] = (byte) (acc >> bits);
            }
        }
        if (p == out.length) return out;
        byte[] t = new byte[p];
        System.arraycopy(out, 0, t, 0, p);
        return t;
    }
}
