import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import javax.microedition.io.Connector;
import javax.microedition.io.SocketConnection;

/**
 * One long-lived TCP connection instead of an HTTP request per call: an unsigned MIDlet
 * gets a permission prompt for every Connector.open, so this asks once per connection.
 *
 * Frames (see server/j2me.js): client sends "SME1" once, then per call
 * len(4, big endian) | body; the server answers len(4) | code(1) | body
 * (code 0 = ok, 1 = wrong key, 2 = locked, 3 = server error). len 0 is a keepalive ping.
 * The bodies are the same encrypted messages as over HTTP.
 *
 * If the socket can't be opened, the call goes over HTTP; the socket is tried again later
 * (never again this session if the phone refuses the permission).
 */
final class SocketNet implements Net, Runnable {
    static final int PORT = 8084;
    private static final long PING_AFTER = 45000;    // idle time before a keepalive (mobile NATs forget idle connections)
    private static final long STALL = 60000;         // no byte for this long while waiting = connection dead
    private static final long PING_STALL = 20000;
    private static final long RETRY_SOCKET = 300000; // after a failed connect, use HTTP this long

    private final String address;
    private final HttpNet http = new HttpNet();

    private SocketConnection sc;
    private InputStream in;
    private OutputStream out;
    private volatile long lastIo;
    private volatile long deadline;   // 0 = not waiting for the server
    private volatile boolean closed;
    private long stall = STALL;
    private long socketAfter;         // don't try the socket before this time
    private boolean refused;
    private Thread watch;
    /** For the settings screen: how the last call went out. */
    volatile String state = "not connected yet";

    SocketNet(String httpUrl) {
        address = socketAddress(httpUrl);
    }

    /** http://host[:port]/path -> socket://host:PORT, null if it can't be parsed. */
    static String socketAddress(String url) {
        int s = url.indexOf("://");
        if (s < 0) return null;
        String rest = url.substring(s + 3);
        int e = rest.indexOf('/');
        if (e >= 0) rest = rest.substring(0, e);
        int c = rest.indexOf(':');
        if (c >= 0) rest = rest.substring(0, c);
        return rest.length() == 0 ? null : "socket://" + rest + ":" + PORT;
    }

    public synchronized byte[] post(String url, byte[] body) throws IOException {
        if (address != null && !refused && !closed && (sc != null || System.currentTimeMillis() >= socketAfter)) {
            boolean fresh = sc == null;
            if (fresh) {
                try {
                    connect();
                } catch (SecurityException e) {
                    refused = true;
                    state = "HTTP (persistent connection not allowed)";
                    return http.post(url, body);
                } catch (IOException e) {
                    socketAfter = System.currentTimeMillis() + RETRY_SOCKET;
                    state = "HTTP (persistent connection: " + e.getMessage() + ")";
                    return http.post(url, body);
                }
            }
            try {
                writeFrame(body);
            } catch (IOException e) {
                // a reused connection the network had dropped: nothing reached the server
                drop();
                if (fresh) throw e;
                connect();
                writeFrame(body);
            }
            try {
                return readReply(STALL);
            } catch (IOException e) {
                drop();
                throw e;
            }
        }
        if (state.startsWith("Persistent")) state = "HTTP";
        return http.post(url, body);
    }

    private void connect() throws IOException {
        sc = (SocketConnection) Connector.open(address, Connector.READ_WRITE, true);
        try {
            try { sc.setSocketOption(SocketConnection.DELAY, 0); } catch (Exception e) {}
            try { sc.setSocketOption(SocketConnection.KEEPALIVE, 1); } catch (Exception e) {}
            out = sc.openOutputStream();
            in = sc.openInputStream();
            out.write(new byte[] { 'S', 'M', 'E', '1' });
            out.flush();
        } catch (IOException e) {
            drop();
            throw e;
        }
        lastIo = System.currentTimeMillis();
        state = "Persistent connection";
        if (watch == null) {
            watch = new Thread(this);
            watch.start();
            new Thread(new Runnable() {
                public void run() { pinger(); }
            }).start();
        }
    }

    private void writeFrame(byte[] body) throws IOException {
        byte[] f = new byte[4 + body.length];
        f[0] = (byte) (body.length >>> 24);
        f[1] = (byte) (body.length >>> 16);
        f[2] = (byte) (body.length >>> 8);
        f[3] = (byte) body.length;
        System.arraycopy(body, 0, f, 4, body.length);
        out.write(f);
        out.flush();
        lastIo = System.currentTimeMillis();
    }

    private byte[] readReply(long stall) throws IOException {
        this.stall = stall;
        deadline = System.currentTimeMillis() + stall;
        try {
            byte[] head = new byte[5];
            readFully(head);
            int len = ((head[0] & 0xff) << 24) | ((head[1] & 0xff) << 16) | ((head[2] & 0xff) << 8) | (head[3] & 0xff);
            if (len < 0 || len > 512 * 1024) throw new IOException("Broken response");
            byte[] b = new byte[len];
            readFully(b);
            switch (head[4]) {
                case 0: return b;
                case 1: throw new IOException("HTTP 403");
                case 2: throw new IOException("HTTP 429");
                default: throw new IOException("HTTP 500");
            }
        } finally {
            deadline = 0;
            lastIo = System.currentTimeMillis();
        }
    }

    private void readFully(byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) throw new IOException("Connection closed");
            off += n;
            deadline = System.currentTimeMillis() + stall;   // still moving
        }
    }

    private void drop() {
        InputStream i = in;
        OutputStream o = out;
        SocketConnection s = sc;
        in = null;
        out = null;
        sc = null;
        try { if (i != null) i.close(); } catch (IOException e) {}
        try { if (o != null) o.close(); } catch (IOException e) {}
        try { if (s != null) s.close(); } catch (IOException e) {}
    }

    /** Ends the connection for good (settings changed, app exits). */
    void close() {
        closed = true;
        // unblocks a read in progress; post() then drops the rest under its lock
        try { if (sc != null) sc.close(); } catch (IOException e) {}
        synchronized (this) { drop(); }
    }

    /** Watchdog. Runs outside the lock: post() or a ping may be blocked in a read. */
    public void run() {
        while (!closed) {
            try { Thread.sleep(5000); } catch (InterruptedException e) {}
            long now = System.currentTimeMillis();
            long d = deadline;
            if (d != 0 && now > d) {
                // CLDC sockets have no read timeout: closing makes the stuck read throw
                SocketConnection s = sc;
                try { if (s != null) s.close(); } catch (IOException e) {}
            }
        }
    }

    /** Keepalive on an idle connection; a dead one is dropped, the next call reconnects. */
    private void pinger() {
        while (!closed) {
            try { Thread.sleep(5000); } catch (InterruptedException e) {}
            if (deadline != 0 || System.currentTimeMillis() - lastIo <= PING_AFTER) continue;
            synchronized (this) {
                if (sc == null || closed || System.currentTimeMillis() - lastIo <= PING_AFTER) continue;
                try {
                    writeFrame(new byte[0]);
                    readReply(PING_STALL);
                } catch (IOException e) {
                    drop();
                }
            }
        }
    }
}
