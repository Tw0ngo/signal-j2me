import java.util.Vector;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Graphics;
import javax.microedition.media.Manager;
import javax.microedition.media.Player;
import javax.microedition.media.control.VideoControl;
import javax.microedition.rms.RecordStore;

/**
 * Camera viewfinder (JSR-135). Only this class touches the camera API, so phones
 * without it still run the rest of the app.
 */
final class CameraView extends Canvas implements Runnable {
    private final SignalME app;
    private Player player;
    private VideoControl vc;
    private String status = "Starting camera ...";
    private boolean snapping;

    // Phones name their cameras differently; a front (video call) camera may be one of these.
    private static final String[] LOCATORS = {
        "capture://video", "capture://devcam0", "capture://devcam1", "capture://camera",
        "capture://camera2", "capture://front", "capture://image", "capture://video1",
        "capture://video2", "capture://devcam2"
    };
    /** What the last search saw, for the "Camera info" screen. */
    static String report = "Not searched yet (Find cameras).";
    private static String[] cams;   // locators that worked on this phone, null = not searched yet
    private static int current;     // index into cams, remembered for the next photo

    CameraView(SignalME app) {
        this.app = app;
    }

    /** Starts the viewfinder (searching the cameras first if needed). Runs in its own thread. */
    void start() {
        new Thread(new Runnable() {
            public void run() {
                if (cams == null) cams = load();
                if (cams == null) search();
                if (current >= cams.length) current = 0;
                try {
                    open(cams[current]);
                    status = null;
                } catch (Throwable t) {
                    close();
                    status = "Camera error: " + (t.getMessage() != null ? t.getMessage() : t.toString());
                }
                repaint();
            }
        }).start();
    }

    private void open(String loc) throws Exception {
        player = Manager.createPlayer(loc);
        player.realize();
        vc = (VideoControl) player.getControl("VideoControl");
        vc.initDisplayMode(VideoControl.USE_DIRECT_VIDEO, this);
        try {
            vc.setDisplayLocation(0, 0);
            vc.setDisplaySize(getWidth(), getHeight() - Theme.F.getHeight() - 8);
        } catch (Exception e) {
            // some phones only do their own size
        }
        vc.setVisible(true);
        player.start();
    }

    /**
     * JSR-135 has no list of cameras: use camera.orientations if the phone has it,
     * else try every known name once and keep the ones that open. Saved in RMS.
     */
    private void search() {
        Vector found = new Vector();
        StringBuffer r = new StringBuffer();
        String[] props = { "microedition.platform", "camera.orientations", "supports.video.capture",
            "video.snapshot.encodings", "video.encodings", "microedition.media.version" };
        for (int i = 0; i < props.length; i++)
            r.append(props[i]).append(": ").append(System.getProperty(props[i])).append('\n');
        try {
            String[] ct = Manager.getSupportedContentTypes("capture");
            r.append("capture types:");
            for (int i = 0; i < ct.length; i++) r.append(' ').append(ct[i]);
            r.append('\n');
        } catch (Throwable t) {
            r.append("capture types: ").append(t.toString()).append('\n');
        }
        String or = System.getProperty("camera.orientations");   // e.g. "devcam0:inwards,devcam1:outwards"
        if (or != null) {
            int i = 0;
            while (i < or.length()) {
                int e = or.indexOf(',', i);
                if (e < 0) e = or.length();
                String part = or.substring(i, e).trim();
                int c = part.indexOf(':');
                if (c > 0) found.addElement("capture://" + part.substring(0, c));
                i = e + 1;
            }
        }
        if (found.size() == 0) {
            for (int i = 0; i < LOCATORS.length; i++) {
                status = "Searching cameras " + (i + 1) + "/" + LOCATORS.length + " ...";
                repaint();
                Player p = null;
                String res;
                try {
                    p = Manager.createPlayer(LOCATORS[i]);
                    p.realize();
                    if (p.getControl("VideoControl") != null) {
                        found.addElement(LOCATORS[i]);
                        res = "OK";
                    } else {
                        res = "no VideoControl";
                    }
                } catch (Throwable t) {
                    res = t.getMessage() != null ? t.getMessage() : t.toString();
                } finally {
                    try { if (p != null) p.close(); } catch (Throwable t) {}
                }
                r.append(LOCATORS[i].substring(10)).append(": ").append(res).append('\n');
            }
        }
        report = r.toString();
        if (found.size() == 0) found.addElement(LOCATORS[0]);
        cams = new String[found.size()];
        found.copyInto(cams);
        current = 0;
        save(cams);
    }

    /** Forgets the saved list and searches again. */
    void rescan() {
        if (snapping) return;
        close();
        cams = null;
        save(null);
        start();
    }

    /** Next camera of the ones found. */
    void switchCamera() {
        if (snapping || cams == null) return;
        if (cams.length < 2) {
            status = "Only 1 camera found (" + cams[0].substring(10) + ")";
            repaint();
            new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(2000); } catch (InterruptedException e) {}
                    if (vc != null) status = null;
                    repaint();
                }
            }).start();
            return;
        }
        close();
        current = (current + 1) % cams.length;
        status = "Switching to " + cams[current].substring(10) + " ...";
        repaint();
        start();
    }

    private static String[] load() {
        RecordStore rs = null;
        try {
            rs = RecordStore.openRecordStore("cam", false);
            String v = new String(rs.getRecord(1), "UTF-8");
            if (v.length() == 0) return null;
            Vector l = new Vector();
            int i = 0;
            while (i <= v.length()) {
                int e = v.indexOf(' ', i);
                if (e < 0) e = v.length();
                if (e > i) l.addElement(v.substring(i, e));
                i = e + 1;
            }
            String[] r = new String[l.size()];
            l.copyInto(r);
            return r.length > 0 ? r : null;
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (rs != null) rs.closeRecordStore(); } catch (Throwable t) {}
        }
    }

    private static void save(String[] l) {
        StringBuffer sb = new StringBuffer();
        for (int i = 0; l != null && i < l.length; i++) sb.append(i > 0 ? " " : "").append(l[i]);
        RecordStore rs = null;
        try {
            byte[] b = sb.toString().getBytes("UTF-8");
            rs = RecordStore.openRecordStore("cam", true);
            if (rs.getNumRecords() == 0) rs.addRecord(b, 0, b.length);
            else rs.setRecord(1, b, 0, b.length);
        } catch (Throwable t) {
            // only a cache
        } finally {
            try { if (rs != null) rs.closeRecordStore(); } catch (Throwable t) {}
        }
    }

    void close() {
        try {
            if (player != null) player.close();
        } catch (Throwable t) {
            // already gone
        }
        player = null;
        vc = null;
    }

    void snap() {
        if (vc == null || snapping) return;
        snapping = true;
        status = "Photo ...";
        repaint();
        new Thread(this).start();
    }

    public void run() {
        byte[] jpg = null;
        String[] tries = { "encoding=jpeg&width=640&height=480", "encoding=jpeg&width=320&height=240", "encoding=jpeg", null };
        for (int i = 0; i < tries.length && jpg == null; i++) {
            try {
                jpg = vc.getSnapshot(tries[i]);
            } catch (Throwable t) {
                // next format
            }
        }
        close();
        snapping = false;
        if (jpg == null) {
            status = "Photo failed";
            repaint();
        }
        app.photoTaken(jpg);
    }

    protected void paint(Graphics g) {
        int w = getWidth(), h = getHeight();
        int fh = Theme.F.getHeight();
        if (vc == null || status != null) {
            g.setColor(0x000000);
            g.fillRect(0, 0, w, h - fh - 8);
        }
        g.setColor(0x202226);
        g.fillRect(0, h - fh - 8, w, fh + 8);
        g.setFont(Theme.F);
        g.setColor(Theme.WHITE);
        g.drawString(status != null ? status : "FIRE photo  # " + cams[current].substring(10) + " (" + (current + 1) + "/" + cams.length + ")", w / 2, h - fh - 4, Theme.TC);
    }

    protected void keyPressed(int key) {
        int ga = getGameAction(key);
        if (key == KEY_POUND || ga == LEFT || ga == RIGHT) switchCamera();
        else if (ga == FIRE) snap();
    }
}
