import java.io.IOException;

/**
 * Client side of the encrypted SignalME protocol (see server/j2me.js).
 */
final class Proto {
    static final class ServerError extends Exception {
        ServerError(String m) { super(m); }
    }

    private final Net net;
    private final String url;
    private final byte[] reqEnc, reqMac, resEnc, resMac;
    private final int launch;
    private int counter;
    private long offset;   // server time - phone time

    Proto(Net net, String url, String key, int launch) {
        this.net = net;
        this.url = url;
        this.launch = launch;
        byte[] master = Crypto.sha256(Util.utf8("signal-j2me-v1:" + key));
        reqEnc = Crypto.hmac(master, Util.utf8("req-enc"));
        reqMac = Crypto.hmac(master, Util.utf8("req-mac"));
        resEnc = Crypto.hmac(master, Util.utf8("res-enc"));
        resMac = Crypto.hmac(master, Util.utf8("res-mac"));
    }

    long serverNow() {
        return System.currentTimeMillis() + offset;
    }

    /** Nonces only have to be unique: launch count | request count | time. */
    private byte[] nonce() {
        int c = ++counter;
        int t = (int) System.currentTimeMillis();
        byte[] n = new byte[12];
        for (int i = 0; i < 4; i++) {
            n[i] = (byte) (launch >>> (8 * i));
            n[4 + i] = (byte) (c >>> (8 * i));
            n[8 + i] = (byte) (t >>> (8 * i));
        }
        return n;
    }

    /** Sends one command and returns the body rows. */
    String[] call(String[] fields) throws IOException, ServerError {
        for (int attempt = 0; attempt < 2; attempt++) {
            StringBuffer pt = new StringBuffer();
            pt.append(System.currentTimeMillis() + offset).append('\n');
            for (int i = 0; i < fields.length; i++) {
                if (i > 0) pt.append('\t');
                pt.append(Util.esc(fields[i]));
            }
            byte[] nonce = nonce();
            byte[] ct = Crypto.chacha20(reqEnc, nonce, Util.utf8(pt.toString()));
            byte[] head = { 1 };
            byte[] tag = Crypto.hmac(reqMac, new byte[][] { head, nonce, ct });
            byte[] body = new byte[1 + 12 + ct.length + 16];
            body[0] = 1;
            System.arraycopy(nonce, 0, body, 1, 12);
            System.arraycopy(ct, 0, body, 13, ct.length);
            System.arraycopy(tag, 0, body, 13 + ct.length, 16);

            byte[] r;
            try {
                r = net.post(url, body);
            } catch (IOException e) {
                if ("HTTP 403".equals(e.getMessage())) throw new ServerError("Wrong key");
                throw e;
            }
            if (r.length < 29 || r[0] != 1) throw new IOException("Broken response");
            byte[] rn = new byte[12];
            System.arraycopy(r, 1, rn, 0, 12);
            byte[] rct = new byte[r.length - 29];
            System.arraycopy(r, 13, rct, 0, rct.length);
            byte[] want = Crypto.hmac(resMac, new byte[][] { head, nonce, rn, rct });
            if (!Crypto.equal16(r, r.length - 16, want)) throw new IOException("Response tampered with?");

            String text = Util.fromUtf8(Crypto.chacha20(resEnc, rn, rct));
            String[] lines = Util.split(text, '\n');
            if (lines.length < 2) throw new IOException("Broken response");
            try {
                offset = Long.parseLong(lines[1]) - System.currentTimeMillis();
            } catch (NumberFormatException e) {
                // keep the old offset
            }
            String status = lines[0];
            if (status.equals("clock")) continue;   // offset is fixed now, try again
            if (!status.equals("ok")) {
                String[] f = Util.fields(status);
                throw new ServerError(f.length > 1 ? f[1] : status);
            }
            String[] rows = new String[lines.length - 2];
            System.arraycopy(lines, 2, rows, 0, rows.length);
            return rows;
        }
        throw new ServerError("Clock mismatch");
    }
}
