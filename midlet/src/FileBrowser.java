import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.Vector;
import javax.microedition.io.Connector;
import javax.microedition.io.file.FileConnection;
import javax.microedition.io.file.FileSystemRegistry;
import javax.microedition.lcdui.Choice;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.CommandListener;
import javax.microedition.lcdui.Displayable;
import javax.microedition.lcdui.List;

/**
 * Picks a photo to send from the phone's memory
 * or card (JSR-75). Only this class touches the file API, so phones without it still
 * run the rest of the app.
 */
final class FileBrowser implements CommandListener, Runnable {
    /** Where Motorola phones keep pictures: phone memory, then memory card. */
    static final String[] PICTURE_DIRS = {
        "file:///b/mobile/picture/", "file:///phone/mobile/picture/", "file:///c/mobile/picture/",
        "file:///e/mobile/picture/", "file:///b/", "file:///phone/"
    };
    private static final String START = "?";
    /** Picture folder found this session: every Connector.open can cost a permission prompt. */
    static String known;

    private final SignalME app;
    private final Command cBack = new Command("Back", Command.BACK, 1);
    private final Command cPick = new Command("Open", Command.ITEM, 1);
    private final Command cRoots = new Command("All drives", Command.SCREEN, 3);
    final List list;
    private String path;        // null = list of roots, else "file:///root/dir/"
    private Vector entries = new Vector();
    private String pending;

    FileBrowser(SignalME app) {
        this.app = app;
        list = new List("Choose image", Choice.IMPLICIT);
        list.setFitPolicy(Choice.TEXT_WRAP_OFF);
        list.setSelectCommand(cPick);
        list.addCommand(cBack);
        list.addCommand(cRoots);
        list.setCommandListener(this);
    }

    /** Opens the picture folder if there is one, else the list of memories. */
    void start() {
        go(START);
    }

    private void go(String p) {
        pending = p;
        list.deleteAll();
        list.append("Loading ...", null);
        new Thread(this).start();
    }

    public void run() {
        String p = pending;
        Vector v = new Vector();
        try {
            if (p == START) {
                // one open per candidate: check and list in the same connection
                String[] dirs = known != null ? new String[] { known } : PICTURE_DIRS;
                p = null;
                for (int i = 0; i < dirs.length && p == null; i++)
                    if (list(dirs[i], v)) p = dirs[i];
                if (p != null) known = p;
            } else if (p != null && !list(p, v)) {
                throw new IOException("not found");
            }
            if (p == null) {
                Enumeration e = FileSystemRegistry.listRoots();
                while (e.hasMoreElements()) v.addElement(e.nextElement());
            }
        } catch (Throwable t) {
            list.deleteAll();
            list.append("(no access)", null);
            entries = new Vector();
            path = null;
            app.fileError(t, list);
            return;
        }
        // folders first, newest-looking pictures (sorted descending) after
        Vector dirs = new Vector(), files = new Vector();
        for (int i = 0; i < v.size(); i++) {
            String n = (String) v.elementAt(i);
            insertSorted(n.endsWith("/") ? dirs : files, n, !n.endsWith("/"));
        }
        for (int i = 0; i < files.size(); i++) dirs.addElement(files.elementAt(i));
        path = p;
        entries = dirs;
        list.deleteAll();
        list.setTitle(p == null ? "Drives" : shortName(p));
        if (p != null) list.append("[..]", null);
        for (int i = 0; i < dirs.size(); i++) {
            String n = (String) dirs.elementAt(i);
            list.append(n.endsWith("/") ? "[" + n.substring(0, n.length() - 1) + "]" : n, null);
        }
        if (dirs.size() == 0) list.append(p == null ? "(no drives)" : "(no images)", null);
    }

    /** Lists dir into v (pictures and folders); false if it is not there. */
    private boolean list(String dir, Vector v) throws IOException {
        FileConnection fc;
        try {
            fc = (FileConnection) Connector.open(dir, Connector.READ);
        } catch (IllegalArgumentException e) {
            return false;   // unknown root
        }
        try {
            if (!fc.exists() || !fc.isDirectory()) return false;
            Enumeration e = fc.list();
            while (e.hasMoreElements()) {
                String n = (String) e.nextElement();
                if (n.endsWith("/") || isImage(n)) v.addElement(n);
            }
            return true;
        } finally {
            fc.close();
        }
    }

    private static void insertSorted(Vector v, String s, boolean descending) {
        int i = 0;
        String l = s.toLowerCase();
        while (i < v.size()) {
            int cmp = l.compareTo(((String) v.elementAt(i)).toLowerCase());
            if (descending ? cmp > 0 : cmp < 0) break;
            i++;
        }
        v.insertElementAt(s, i);
    }

    private static boolean isImage(String n) {
        String l = n.toLowerCase();
        return l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".png") || l.endsWith(".gif");
    }

    private static String shortName(String p) {
        String s = p.substring(0, p.length() - 1);
        return s.substring(s.lastIndexOf('/') + 1);
    }

    private String parent() {
        if (path == null) return null;
        String s = path.substring(0, path.length() - 1);
        int i = s.lastIndexOf('/');
        String up = s.substring(0, i + 1);
        return up.length() <= "file:///".length() ? null : up;
    }

    public void commandAction(Command c, Displayable d) {
        if (c == cBack) {
            if (path == null) app.closeBrowser();
            else go(parent());
            return;
        }
        if (c == cRoots) {
            go(null);
            return;
        }
        int i = list.getSelectedIndex();
        if (path != null) i--;   // "[..]"
        if (i == -1) {
            go(parent());
            return;
        }
        if (i < 0 || i >= entries.size()) return;
        String n = (String) entries.elementAt(i);
        String base = path == null ? "file:///" : path;
        if (n.endsWith("/")) go(base + n);
        else app.filePicked(base + n);
    }

    /** Opens a picked file for the upload; size goes into size[0]. */
    static InputStream open(String url, long[] size) throws IOException {
        final FileConnection fc = (FileConnection) Connector.open(url, Connector.READ);
        size[0] = fc.fileSize();
        final InputStream in = fc.openInputStream();
        return new InputStream() {
            public int read() throws IOException { return in.read(); }
            public int read(byte[] b, int off, int len) throws IOException { return in.read(b, off, len); }
            public void close() throws IOException {
                try { in.close(); } finally { fc.close(); }
            }
        };
    }
}
