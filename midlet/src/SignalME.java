import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Hashtable;
import java.util.Timer;
import java.util.TimerTask;
import java.util.Vector;
import javax.microedition.lcdui.Alert;
import javax.microedition.lcdui.AlertType;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Choice;
import javax.microedition.lcdui.ChoiceGroup;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.CommandListener;
import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Displayable;
import javax.microedition.lcdui.Form;
import javax.microedition.lcdui.Image;
import javax.microedition.lcdui.List;
import javax.microedition.lcdui.StringItem;
import javax.microedition.lcdui.TextBox;
import javax.microedition.lcdui.TextField;
import javax.microedition.midlet.MIDlet;
import javax.microedition.rms.RecordStore;

/**
 * Signal client for MIDP 2.0 phones (tested on a Motorola Razr V3xx), talking to the SignalME server's
 * encrypted J2ME API. One worker thread does all networking, one request at a time:
 * user actions first, then photos/avatars, then polling for new messages.
 */
public class SignalME extends MIDlet implements CommandListener, Runnable {
    /** JAD/manifest attribute with a preset server URL (set by build.sh); none = user enters it. */
    private static final String URL_PROPERTY = "SignalME-URL";
    private static final int[] INTERVALS = { 0, 30, 60, 120, 300 };
    private static final String[] INTERVAL_LABELS = { "Off", "30 s", "1 min", "2 min", "5 min" };
    private static final int CHUNK = 12 * 1024;
    private static final int MAX_UPLOAD = 3 * 1024 * 1024;

    private static final int T_START = 1, T_CHATS = 2, T_OPEN = 3, T_OLDER = 4, T_SEND = 5,
            T_FIND = 6, T_POLL = 7, T_MARK = 8, T_IMG = 9, T_AVATAR = 10, T_FULL = 11, T_UPLOAD = 12, T_SAVE = 13;

    private Display display;
    private boolean started;

    // settings (RMS)
    private String url = "";
    private String key = "";
    private int interval = 2;
    private int alerts = 1;   // bit 0 vibrate, bit 1 sound
    private int launch;
    private String saveDir = "";   // no longer used, kept for the stored settings format
    private boolean persistent = true;   // one TCP connection instead of HTTP per call
    private SocketNet socketNet;
    private Alert saveAlert;       // "exit so the browser can open the photo?"
    private Proto proto;
    private AvatarStore avatarStore;

    // state the views read
    final Vector chats = new Vector();
    volatile boolean busy;
    boolean offline;
    int tick;
    String headline;
    private String toast;
    private long toastUntil, headlineUntil;

    // screens
    private ChatListView listView;
    private ChatView chatView;
    private ImageView imageView;
    private ImageView preview;
    private CameraView camera;
    private FileBrowser browser;
    private TextBox compose, captionBox, findBox;
    private List findList;
    private Form settings;
    private TextField fUrl, fKey;
    private ChoiceGroup fInterval, fAlerts, fNet;
    private Vector findIds = new Vector();

    // a photo waiting for "send": camera bytes or a file URL
    private Object pendingPhoto;
    private final Hashtable retryData = new Hashtable();   // Msg -> Object[] { src, caption }

    private final Command cNew = new Command("New chat", Command.SCREEN, 1);
    private final Command cRefresh = new Command("Reload", Command.SCREEN, 4);
    private final Command cSettings = new Command("Settings", Command.SCREEN, 5);
    private final Command cExit = new Command("Exit", Command.EXIT, 9);
    private final Command cWrite = new Command("Write", Command.SCREEN, 1);
    private final Command cPhoto = new Command("Take photo", Command.SCREEN, 2);
    private final Command cGallery = new Command("Send image", Command.SCREEN, 3);
    private final Command cBack = new Command("Back", Command.BACK, 1);
    private final Command cSend = new Command("Send", Command.OK, 1);
    private final Command cCancel = new Command("Cancel", Command.BACK, 2);
    private final Command cSearch = new Command("Search", Command.OK, 1);
    private final Command cOpen = new Command("Open", Command.ITEM, 1);
    private final Command cSave = new Command("Save", Command.OK, 1);
    private final Command cSnap = new Command("Photo", Command.OK, 1);
    private final Command cSendPhoto = new Command("Send", Command.OK, 1);
    private final Command cCaption = new Command("Add caption", Command.SCREEN, 2);
    private final Command cDiscard = new Command("Discard", Command.BACK, 1);
    private final Command cSwitchCam = new Command("Switch camera", Command.SCREEN, 2);
    private final Command cRescanCam = new Command("Find cameras", Command.SCREEN, 3);
    private final Command cCamInfo = new Command("Camera info", Command.SCREEN, 4);
    private final Command cSavePhoto = new Command("Save", Command.SCREEN, 2);

    // worker
    private final Vector queue = new Vector();
    private final Vector background = new Vector();
    private volatile boolean running;
    private String bootId = "";
    private String seq = "0";
    private long nextPoll;

    // ==================== lifecycle ====================

    protected void startApp() {
        if (started) return;
        started = true;
        display = Display.getDisplay(this);
        loadSettings();
        avatarStore = new AvatarStore();

        listView = new ChatListView(this);
        listView.addCommand(cNew);
        listView.addCommand(cRefresh);
        listView.addCommand(cSettings);
        listView.addCommand(cExit);
        listView.setCommandListener(this);

        running = true;
        new Thread(this).start();
        new Timer().schedule(new TimerTask() {
            public void run() { animate(); }
        }, 400, 400);

        if (Util.validKey(key) && url.length() > 0) {
            newProto();
            display.setCurrent(listView);
            enqueue(T_START, null, null, null);
        } else {
            showSettings();
        }
    }

    protected void pauseApp() {}

    private void newProto() {
        if (socketNet != null) socketNet.close();
        socketNet = persistent ? new SocketNet(url) : null;
        proto = new Proto(socketNet != null ? (Net) socketNet : new HttpNet(), url, key, launch);
    }

    protected void destroyApp(boolean unconditional) {
        running = false;
        if (camera != null) camera.close();
        if (socketNet != null) socketNet.close();
        synchronized (queue) { queue.notify(); }
    }

    private void animate() {
        long now = System.currentTimeMillis();
        boolean repaint = busy;
        if (busy) tick++;
        if (toast != null && now > toastUntil) {
            toast = null;
            repaint = true;
        }
        if (headline != null && now > headlineUntil) {
            headline = null;
            repaint = true;
        }
        if (repaint) {
            Displayable d = display.getCurrent();
            if (d instanceof Canvas) ((Canvas) d).repaint();
        }
    }

    // ==================== things the views ask for ====================

    long now() {
        return proto != null ? proto.serverNow() : System.currentTimeMillis();
    }

    String toastText() {
        return toast;
    }

    void showToast(String s) {
        toast = s;
        toastUntil = System.currentTimeMillis() + 3500;
        Displayable d = display.getCurrent();
        if (d instanceof Canvas) ((Canvas) d).repaint();
    }

    boolean canCamera() {
        return System.getProperty("microedition.media.version") != null
                || "true".equals(System.getProperty("supports.video.capture"))
                || getAppProperty("X-Test-Camera") != null;
    }

    private boolean canFiles() {
        return System.getProperty("microedition.io.file.FileConnection.version") != null;
    }

    Image avatarOf(String c) {
        Chat ch = chat(c);
        return ch != null ? ch.avatar : null;
    }

    void requestAvatar(Chat ch) {
        ch.avRequested = true;
        enqueueBg(T_AVATAR, ch, null, null);
    }

    void requestImage(ChatView v, Msg m, int w, int h) {
        enqueueBg(T_IMG, v, m, new int[] { w, h });
    }

    void openChat(String c, String name) {
        Chat ch = chat(c);
        if (ch != null && ch.unread > 0) {
            ch.unread = 0;
        }
        chatView = new ChatView(this, c, name);
        chatView.addCommand(cWrite);
        chatView.addCommand(cBack);
        if (canCamera()) chatView.addCommand(cPhoto);
        if (canFiles()) chatView.addCommand(cGallery);
        chatView.addCommand(cRefresh);
        chatView.setCommandListener(this);
        display.setCurrent(chatView);
        enqueue(T_OPEN, chatView, null, null);
    }

    void loadOlder(ChatView v) {
        v.loadingOlder = true;
        v.changed();
        enqueue(T_OLDER, v, null, null);
    }

    void compose() {
        if (chatView == null) return;
        compose = new TextBox("To " + Theme.clean(chatView.name), "", 1000, TextField.ANY);
        compose.addCommand(cSend);
        compose.addCommand(cCancel);
        compose.setCommandListener(this);
        display.setCurrent(compose);
    }

    void retry(ChatView v, Msg m) {
        Object[] data = (Object[]) retryData.get(m);
        m.state = Msg.SENDING;
        m.progress = null;
        v.changed();
        if (data != null) enqueue(T_UPLOAD, v, m, data);
        else enqueue(T_SEND, v, m, null);
    }

    void openImage(ChatView v, Msg m) {
        String who = m.mine ? "You" : m.who.length() > 0 ? m.who : Theme.clean(v.name);
        imageView = new ImageView(this, who + ", " + Theme.time(m.ts), m);
        imageView.note = "Loading photo ...";
        imageView.addCommand(cBack);
        imageView.addCommand(cSavePhoto);
        imageView.setCommandListener(this);
        display.setCurrent(imageView);
        enqueue(T_FULL, v, imageView, null);
    }

    void imageKey(ImageView v, int gameAction) {
        if (v == preview) {
            if (gameAction == Canvas.FIRE) sendPhoto(null);
        } else if (gameAction == Canvas.FIRE || gameAction == Canvas.LEFT) {
            closeImage();
        }
    }

    private void closeImage() {
        imageView = null;
        display.setCurrent(chatView != null ? (Displayable) chatView : listView);
    }

    void takePhoto() {
        camera = new CameraView(this);
        camera.addCommand(cSnap);
        camera.addCommand(cSwitchCam);
        camera.addCommand(cRescanCam);
        camera.addCommand(cCamInfo);
        camera.addCommand(cCancel);
        camera.setCommandListener(this);
        display.setCurrent(camera);
        camera.start();
    }

    /** From the camera thread. */
    void photoTaken(byte[] jpg) {
        camera = null;
        if (jpg == null) {
            showToast("Photo failed");
            display.setCurrent(chatView);
            return;
        }
        pendingPhoto = jpg;
        preview = new ImageView(this, "Send photo?", null);
        try {
            preview.setImage(Image.createImage(jpg, 0, jpg.length), (jpg.length / 1024) + " KB");
        } catch (Throwable t) {
            preview.setImage(null, "Photo, " + (jpg.length / 1024) + " KB");
        }
        preview.addCommand(cSendPhoto);
        preview.addCommand(cCaption);
        preview.addCommand(cDiscard);
        preview.setCommandListener(this);
        display.setCurrent(preview);
    }

    void filePicked(String fileUrl) {
        pendingPhoto = fileUrl;
        browser = null;
        askCaption();
    }

    void closeBrowser() {
        browser = null;
        if (imageView != null) display.setCurrent(imageView);
        else display.setCurrent(chatView != null ? (Displayable) chatView : listView);
    }

    /** File access failed: the whole message, plus what usually helps on Motorola phones. */
    void fileError(Throwable t, Displayable back) {
        String msg = t.getMessage() != null ? t.getMessage() : t.toString();
        if (t instanceof SecurityException || msg.indexOf("javax.microedition") >= 0) {
            msg = "File access not allowed (" + msg + ").\n\nThis phone does not let unsigned apps "
                + "access files. You can still send pictures with the in-app camera.";
        }
        Alert a = new Alert("File access", msg, null, AlertType.ERROR);
        a.setTimeout(Alert.FOREVER);
        display.setCurrent(a, back != null ? back : (Displayable) listView);
    }

    private void askCaption() {
        captionBox = new TextBox("Caption (optional)", "", 500, TextField.ANY);
        captionBox.addCommand(cSendPhoto);
        captionBox.addCommand(cCancel);
        captionBox.setCommandListener(this);
        display.setCurrent(captionBox);
    }

    private void sendPhoto(String caption) {
        if (pendingPhoto == null || chatView == null) return;
        Msg m = new Msg(now(), "Me", caption == null ? "" : caption.trim(), "0:i:4:3");
        m.state = Msg.SENDING;
        m.progress = "0%";
        Object[] data = new Object[] { pendingPhoto, m.text };
        retryData.put(m, data);
        pendingPhoto = null;
        preview = null;
        captionBox = null;
        chatView.append(m);
        display.setCurrent(chatView);
        enqueue(T_UPLOAD, chatView, m, data);
    }

    // ==================== settings ====================

    private void loadSettings() {
        String preset = getAppProperty(URL_PROPERTY);
        if (preset != null) url = preset.trim();
        try {
            RecordStore rs = RecordStore.openRecordStore("cfg", true);
            if (rs.getNumRecords() > 0) {
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(rs.getRecord(1)));
                url = in.readUTF();
                key = in.readUTF();
                interval = in.readInt();
                alerts = in.readInt();
                launch = in.readInt();
                try { saveDir = in.readUTF(); } catch (IOException e) { saveDir = ""; }
                try { persistent = in.readBoolean(); } catch (IOException e) { persistent = true; }
            }
            rs.closeRecordStore();
        } catch (Exception e) {
            // first start or damaged store: defaults
        }
        if (interval < 0 || interval >= INTERVALS.length) interval = 2;
        // emulator tests: preset via the JAD (never set in the published JAD)
        String tk = getAppProperty("X-Test-Key"), tu = getAppProperty("X-Test-URL");
        if (key.length() == 0 && tk != null) key = tk;
        if (tu != null) url = tu;
        launch++;   // part of every nonce, so it must be stored before the first request
        saveSettings();
    }

    private void saveSettings() {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bo);
            out.writeUTF(url);
            out.writeUTF(key);
            out.writeInt(interval);
            out.writeInt(alerts);
            out.writeInt(launch);
            out.writeUTF(saveDir);
            out.writeBoolean(persistent);
            byte[] b = bo.toByteArray();
            RecordStore rs = RecordStore.openRecordStore("cfg", true);
            if (rs.getNumRecords() == 0) rs.addRecord(b, 0, b.length);
            else rs.setRecord(1, b, 0, b.length);
            rs.closeRecordStore();
        } catch (Exception e) {
            // nothing sensible to do on a full store
        }
    }

    private void showSettings() {
        settings = new Form("Settings");
        fUrl = new TextField("Server-URL", url, 120, TextField.URL);
        fKey = new TextField("Key (26 characters)", key, 40, TextField.ANY | TextField.NON_PREDICTIVE);
        fInterval = new ChoiceGroup("Check for new messages", Choice.EXCLUSIVE, INTERVAL_LABELS, null);
        fInterval.setSelectedIndex(interval, true);
        fAlerts = new ChoiceGroup("On new message", Choice.MULTIPLE, new String[] { "Vibrate", "Sound" }, null);
        fAlerts.setSelectedIndex(0, (alerts & 1) != 0);
        fAlerts.setSelectedIndex(1, (alerts & 2) != 0);
        settings.append(fUrl);
        settings.append(fKey);
        settings.append(fInterval);
        settings.append(fAlerts);
        fNet = new ChoiceGroup("Connection", Choice.MULTIPLE, new String[] { "Persistent connection (fewer prompts)" }, null);
        fNet.setSelectedIndex(0, persistent);
        settings.append(fNet);
        if (proto != null) settings.append(new StringItem("Currently: ", socketNet != null ? socketNet.state : "HTTP"));
        settings.addCommand(cSave);
        settings.addCommand(proto != null ? cCancel : cExit);
        settings.setCommandListener(this);
        display.setCurrent(settings);
    }

    private void saveSettingsForm() {
        String k = Util.normalizeKey(fKey.getString());
        String u = fUrl.getString().trim();
        if (!Util.validKey(k)) {
            error("The key must be 26 characters long (a-z, 2-7).", settings);
            return;
        }
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            error("The URL must start with http://", settings);
            return;
        }
        boolean p = fNet.isSelected(0);
        boolean changed = !k.equals(key) || !u.equals(url) || proto == null || p != persistent;
        persistent = p;
        key = k;
        url = u;
        interval = fInterval.getSelectedIndex();
        alerts = (fAlerts.isSelected(0) ? 1 : 0) | (fAlerts.isSelected(1) ? 2 : 0);
        saveSettings();
        settings = null;
        display.setCurrent(listView);
        if (changed) {
            newProto();
            bootId = "";
            enqueue(T_START, null, null, null);
        } else {
            synchronized (queue) { queue.notify(); }
        }
    }

    // ==================== commands ====================

    public void commandAction(Command c, Displayable d) {
        // commands that work the same on every screen
        if (c == cExit) {
            destroyApp(true);
            notifyDestroyed();
        } else if (c == cSettings) {
            showSettings();
        } else if (c == cSave) {
            saveSettingsForm();
        // everything else depends on the screen it came from
        } else if (d == settings) {
            onSettingsCommand(c);
        } else if (d == listView) {
            onChatListCommand(c);
        } else if (d == findBox || d == findList) {
            onFindCommand(c, d);
        } else if (d == chatView) {
            onChatCommand(c);
        } else if (d == compose) {
            onComposeCommand(c);
        } else if (d == imageView || d == saveAlert) {
            onImageCommand(c, d);
        } else if (d == camera || d == preview || d == captionBox) {
            onPhotoCommand(c, d);
        }
    }

    private void onSettingsCommand(Command c) {
        if (c == cCancel) {
            settings = null;
            display.setCurrent(listView);
        }
    }

    private void onChatListCommand(Command c) {
        if (c == cRefresh) {
            enqueue(T_CHATS, null, null, null);
        } else if (c == cNew) {
            findBox = new TextBox("Name or number", "", 30, TextField.ANY);
            findBox.addCommand(cSearch);
            findBox.addCommand(cCancel);
            findBox.setCommandListener(this);
            display.setCurrent(findBox);
        }
    }

    private void onFindCommand(Command c, Displayable d) {
        if (d == findBox && c == cSearch) {
            enqueue(T_FIND, findBox.getString(), null, null);
        } else if (d == findBox && c == cCancel) {
            display.setCurrent(listView);
        } else if (d == findList && c == cOpen) {
            int i = findList.getSelectedIndex();
            if (i >= 0 && i < findIds.size()) openChat((String) findIds.elementAt(i), findList.getString(i));
        } else if (d == findList && c == cBack) {
            display.setCurrent(findBox);
        }
    }

    private void onChatCommand(Command c) {
        if (c == cBack) {
            if (chatView != null) listView.select(chatView.c);
            chatView = null;
            display.setCurrent(listView);
            enqueue(T_CHATS, Boolean.TRUE, null, null);
        } else if (c == cWrite) {
            compose();
        } else if (c == cPhoto) {
            takePhoto();
        } else if (c == cGallery) {
            browser = new FileBrowser(this);
            display.setCurrent(browser.list);
            browser.start();
        } else if (c == cRefresh) {
            enqueue(T_OPEN, chatView, null, null);
        }
    }

    private void onComposeCommand(Command c) {
        if (c == cSend) {
            String text = compose.getString().trim();
            if (text.length() > 0 && chatView != null) {
                Msg m = new Msg(now(), "Me", text, null);
                m.state = Msg.SENDING;
                chatView.append(m);
                enqueue(T_SEND, chatView, m, null);
            }
            compose = null;
            display.setCurrent(chatView != null ? (Displayable) chatView : listView);
        } else if (c == cCancel) {
            display.setCurrent(chatView != null ? (Displayable) chatView : listView);
        }
    }

    private void onImageCommand(Command c, Displayable d) {
        if (d == imageView && c == cBack) {
            closeImage();
        } else if (d == imageView && c == cSavePhoto) {
            if (imageView.msg != null && chatView != null) enqueue(T_SAVE, chatView, imageView.msg, null);
        } else if (d == saveAlert && c == cCancel) {
            // withdraw the queued browser request
            try { platformRequest(""); } catch (Throwable t) {}
            saveAlert = null;
            if (imageView != null) display.setCurrent(imageView);
            else display.setCurrent(chatView != null ? (Displayable) chatView : listView);
        }
    }

    private void onPhotoCommand(Command c, Displayable d) {
        if (d == camera) {
            if (c == cRescanCam) {
                camera.rescan();
            } else if (c == cCamInfo) {
                Alert a = new Alert("Camera info", CameraView.report, null, AlertType.INFO);
                a.setTimeout(Alert.FOREVER);
                display.setCurrent(a, camera);
            } else if (c == cSwitchCam) {
                camera.switchCamera();
            } else if (c == cSnap) {
                camera.snap();
            } else if (c == cCancel) {
                camera.close();
                camera = null;
                display.setCurrent(chatView);
            }
        } else if (d == preview) {
            if (c == cSendPhoto) {
                sendPhoto(null);
            } else if (c == cCaption) {
                askCaption();
            } else if (c == cDiscard) {
                pendingPhoto = null;
                preview = null;
                display.setCurrent(chatView);
            }
        } else if (d == captionBox) {
            if (c == cSendPhoto) {
                sendPhoto(captionBox.getString());
            } else if (c == cCancel) {
                if (pendingPhoto instanceof byte[] && preview != null) display.setCurrent(preview);
                else {
                    pendingPhoto = null;
                    display.setCurrent(chatView);
                }
            }
        }
    }

    // ==================== worker ====================

    private void enqueue(int type, Object a, Object b, Object c) {
        synchronized (queue) {
            queue.addElement(new Object[] { new Integer(type), a, b, c });
            queue.notify();
        }
    }

    private void enqueueBg(int type, Object a, Object b, Object c) {
        synchronized (queue) {
            if (background.size() > 30) background.removeElementAt(0);
            background.addElement(new Object[] { new Integer(type), a, b, c });
            queue.notify();
        }
    }

    public void run() {
        while (running) {
            Object[] task = null;
            synchronized (queue) {
                while (running && queue.isEmpty() && background.isEmpty()) {
                    long wait = 0;
                    if (proto != null && INTERVALS[interval] > 0) {
                        wait = nextPoll - System.currentTimeMillis();
                        if (wait <= 0) break;
                    }
                    try { queue.wait(wait); } catch (InterruptedException e) {}
                }
                if (!running) return;
                if (!queue.isEmpty()) {
                    task = (Object[]) queue.elementAt(0);
                    queue.removeElementAt(0);
                } else if (!background.isEmpty()) {
                    // newest first: what was requested last is what is on screen now
                    task = (Object[]) background.lastElement();
                    background.removeElementAt(background.size() - 1);
                }
            }
            if (task == null) task = new Object[] { new Integer(T_POLL), null, null, null };
            execute(task);
        }
    }

    private void execute(Object[] t) {
        int type = ((Integer) t[0]).intValue();
        boolean quiet = type == T_POLL || type == T_MARK || type == T_IMG || type == T_AVATAR
                || type == T_SEND || type == T_UPLOAD || (type == T_CHATS && t[1] != null);
        Displayable back = display.getCurrent();
        if (!quiet) setBusy(true);
        try {
            if (proto == null) return;
            switch (type) {
                case T_START: doStart(); break;
                case T_CHATS: doChats(); break;
                case T_OPEN: doOpen((ChatView) t[1]); break;
                case T_OLDER: doOlder((ChatView) t[1]); break;
                case T_SEND: doSend((ChatView) t[1], (Msg) t[2]); break;
                case T_FIND: doFind((String) t[1]); break;
                case T_POLL: doPoll(); break;
                case T_MARK: proto.call(new String[] { "mark", (String) t[1] }); break;
                case T_IMG: doImage((ChatView) t[1], (Msg) t[2], (int[]) t[3]); break;
                case T_AVATAR: doAvatar((Chat) t[1]); break;
                case T_FULL: doFull((ChatView) t[1], (ImageView) t[2]); break;
                case T_UPLOAD: doUpload((ChatView) t[1], (Msg) t[2], (Object[]) t[3]); break;
                case T_SAVE: doSave((ChatView) t[1], (Msg) t[2]); break;
            }
            setOffline(false);
        } catch (Proto.ServerError e) {
            failed(t, type, e.getMessage(), quiet, back);
        } catch (IOException e) {
            setOffline(true);
            failed(t, type, "No connection", quiet, back);
        } catch (SecurityException e) {
            if (type == T_SAVE || type == T_UPLOAD) {
                failed(t, type == T_SAVE ? T_SAVE : type, "no file access", true, back);
                fileError(e, back);
            } else {
                failed(t, type, "Network access denied", quiet, back);
            }
        } catch (OutOfMemoryError e) {
            failed(t, type, "Out of memory", quiet, back);
        } catch (Throwable e) {
            failed(t, type, e.toString(), quiet, back);
        } finally {
            if (!quiet) setBusy(false);
            nextPoll = System.currentTimeMillis() + INTERVALS[interval] * 1000L;
        }
    }

    private void failed(Object[] t, int type, String msg, boolean quiet, Displayable back) {
        if (type == T_SEND || type == T_UPLOAD) {
            Msg m = (Msg) t[2];
            m.state = Msg.FAILED;
            m.progress = null;
            ((ChatView) t[1]).changed();
            showToast("Not sent: " + msg);
        } else if (type == T_IMG) {
            ((Msg) t[2]).imgFailed = true;
            ((ChatView) t[1]).changed();
        } else if (type == T_FULL) {
            ((ImageView) t[2]).setImage(null, msg);
        } else if (type == T_SAVE) {
            if (imageView != null) imageView.setImage(imageView.img, "Not saved: " + msg);
            else showToast("Not saved: " + msg);
        } else if (type == T_OLDER) {
            ((ChatView) t[1]).loadingOlder = false;
            ((ChatView) t[1]).changed();
            showToast(msg);
        } else if (!quiet) {
            if (back instanceof Canvas) showToast(msg);
            else error(msg, back);
        }
    }

    private void setBusy(boolean on) {
        busy = on;
        Displayable d = display.getCurrent();
        if (d instanceof Canvas) ((Canvas) d).repaint();
    }

    private void setOffline(boolean off) {
        if (off == offline) return;
        offline = off;
        Displayable d = display.getCurrent();
        if (d instanceof Canvas) ((Canvas) d).repaint();
    }

    private void error(String msg, Displayable back) {
        Alert a = new Alert("Error", msg, null, AlertType.ERROR);
        a.setTimeout(Alert.FOREVER);
        if (back == null || back instanceof Alert) back = listView;
        display.setCurrent(a, back);
    }

    // ==================== tasks ====================

    private void doStart() throws Exception {
        String[] f = Util.fields(proto.call(new String[] { "hello" })[0]);
        bootId = f[0];
        seq = f[1];
        doChats();
    }

    private void doChats() throws Exception {
        String[] rows = proto.call(new String[] { "chats", "0" });
        Vector fresh = new Vector();
        for (int i = 1; i < rows.length; i++) {
            String[] f = Util.fields(rows[i]);
            if (f.length < 6) continue;
            Chat ch = new Chat();
            ch.c = f[0];
            ch.unread = parseInt(f[1]);
            ch.ts = parseLong(f[2]);
            ch.name = f[3];
            ch.preview = f[4];
            ch.avHash = f[5];
            Chat old = chat(ch.c);
            if (old != null && old.avHash.equals(ch.avHash)) {
                ch.avatar = old.avatar;
                ch.avRequested = old.avRequested;
            }
            if (chatView != null && ch.c.equals(chatView.c)) ch.unread = 0;
            fresh.addElement(ch);
        }
        String selected = listView.selected() != null ? listView.selected().c : null;
        synchronized (chats) {
            chats.removeAllElements();
            for (int i = 0; i < fresh.size(); i++) chats.addElement(fresh.elementAt(i));
        }
        if (selected != null) listView.select(selected);
        listView.repaint();
    }

    private Vector parseMsgs(String[] rows, int from) {
        Vector v = new Vector();
        for (int i = from; i < rows.length; i++) {
            String[] f = Util.fields(rows[i]);
            if (f.length < 3) continue;
            v.addElement(new Msg(parseLong(f[0]), f[1], f[2], f.length > 3 ? f[3] : null));
        }
        return v;
    }

    private void doOpen(ChatView v) throws Exception {
        String[] rows = proto.call(new String[] { "msgs", v.c, "0" });
        String[] head = Util.fields(rows[0]);
        if (head[0].length() > 0) v.name = head[0];
        v.group = head.length > 1 && head[1].equals("1");
        v.hasOlder = head.length > 2 && head[2].equals("1");
        v.setMessages(parseMsgs(rows, 1));
        Chat ch = chat(v.c);
        if (ch != null) ch.unread = 0;
    }

    private void doOlder(ChatView v) throws Exception {
        String[] rows = proto.call(new String[] { "msgs", v.c, String.valueOf(v.oldestTs()) });
        String[] head = Util.fields(rows[0]);
        v.hasOlder = head.length > 2 && head[2].equals("1");
        v.loadingOlder = false;
        v.prepend(parseMsgs(rows, 1));
    }

    private void doSend(ChatView v, Msg m) throws Exception {
        String[] r = proto.call(new String[] { "send", v.c, m.text });
        m.ts = r.length > 0 ? parseLong(Util.fields(r[0])[0]) : now();
        m.state = Msg.OK;
        v.changed();
        touchChat(v.c, v.name, "You: " + m.text, m.ts, false);
    }

    private void doUpload(ChatView v, Msg m, Object[] data) throws Exception {
        Object src = data[0];
        String caption = (String) data[1];
        String uid = Util.fields(proto.call(new String[] { "upbeg" })[0])[0];
        byte[] buf = new byte[CHUNK];
        if (src instanceof byte[]) {
            byte[] all = (byte[]) src;
            for (int off = 0; off < all.length; off += CHUNK) {
                int n = Math.min(CHUNK, all.length - off);
                proto.call(new String[] { "upput", uid, Util.base64(all, off, n) });
                progress(v, m, off + n, all.length);
            }
        } else {
            long[] size = new long[1];
            InputStream in = FileBrowser.open((String) src, size);
            try {
                if (size[0] > MAX_UPLOAD) throw new Proto.ServerError("Image too large (max. 3 MB)");
                long done = 0;
                while (true) {
                    int n = 0;
                    while (n < CHUNK) {
                        int r = in.read(buf, n, CHUNK - n);
                        if (r < 0) break;
                        n += r;
                    }
                    if (n == 0) break;
                    proto.call(new String[] { "upput", uid, Util.base64(buf, 0, n) });
                    done += n;
                    progress(v, m, done, size[0]);
                    if (n < CHUNK) break;
                }
            } finally {
                in.close();
            }
        }
        m.progress = "sending ...";
        v.changed();
        String[] r = proto.call(new String[] { "upsend", v.c, uid, caption });
        m.ts = parseLong(Util.fields(r[0])[0]);
        m.state = Msg.OK;
        m.progress = null;
        m.imgRequested = false;   // now the server has it: load the thumbnail
        retryData.remove(m);
        v.changed();
        touchChat(v.c, v.name, "You: " + (caption.length() > 0 ? caption : "Photo"), m.ts, false);
    }

    /**
     * Saving goes through the phone's browser: many phones give unsigned MIDlets no file
     * access, but the browser saves pictures into the phone's own picture folder.
     * The server hands out a short-lived link to the photo as a plain JPEG.
     */
    private void doSave(ChatView v, Msg m) throws Exception {
        if (imageView != null) imageView.setImage(imageView.img, "Getting link ...");
        String path = Util.fields(proto.call(new String[] {
            "dl", v.c, String.valueOf(m.ts), String.valueOf(m.attIdx) })[0])[0];
        String base = url;
        int q = base.indexOf('?');
        if (q >= 0) base = base.substring(0, q);
        if (!base.endsWith("/")) base += "/";
        boolean mustExit;
        try {
            mustExit = platformRequest(base + path);
        } catch (Throwable t) {
            throw new Proto.ServerError("Can't start the browser");
        }
        if (!mustExit) {
            if (imageView != null) imageView.setImage(imageView.img, "In the browser: Menu, Save");
            return;
        }
        // this phone starts the browser only once the MIDlet has ended
        saveAlert = new Alert("Save photo", "The browser opens the photo as soon as SignalME has exited. "
            + "Save it from the browser's menu. The link is valid for 15 minutes.", null, AlertType.INFO);
        saveAlert.setTimeout(Alert.FOREVER);
        saveAlert.addCommand(cExit);
        saveAlert.addCommand(cCancel);
        saveAlert.setCommandListener(this);
        if (imageView != null) imageView.setImage(imageView.img, null);
        display.setCurrent(saveAlert);
    }

    private void progress(ChatView v, Msg m, long done, long total) {
        m.progress = (total > 0 ? (int) (done * 100 / total) : 0) + "%";
        v.changed();
    }

    private void doFind(String q) throws Exception {
        String[] rows = proto.call(new String[] { "find", q });
        findList = new List(rows.length + " found", Choice.IMPLICIT);
        findList.setFitPolicy(Choice.TEXT_WRAP_OFF);
        findIds = new Vector();
        for (int i = 0; i < rows.length; i++) {
            String[] f = Util.fields(rows[i]);
            if (f.length < 2) continue;
            findIds.addElement(f[0]);
            findList.append(Theme.clean(f[1]), null);
        }
        findList.setSelectCommand(cOpen);
        findList.addCommand(cBack);
        findList.setCommandListener(this);
        display.setCurrent(findList);
    }

    private void doImage(ChatView v, Msg m, int[] size) throws Exception {
        if (v != chatView) {
            m.imgRequested = false;   // chat closed meanwhile; load again when shown
            return;
        }
        String[] f = Util.fields(proto.call(new String[] {
            "img", v.c, String.valueOf(m.ts), String.valueOf(m.attIdx),
            String.valueOf(size[0]), String.valueOf(size[1]), "10000" })[0]);
        v.imageLoaded(m, Util.unbase64(f[0]));
    }

    private void doFull(ChatView v, ImageView iv) throws Exception {
        Msg m = iv.msg;
        int w = iv.getWidth(), h = iv.getHeight() - Theme.F.getHeight() - 6;
        String[] f = Util.fields(proto.call(new String[] {
            "img", v.c, String.valueOf(m.ts), String.valueOf(m.attIdx),
            String.valueOf(w), String.valueOf(h), "24000" })[0]);
        byte[] jpg = Util.unbase64(f[0]);
        iv.setImage(Image.createImage(jpg, 0, jpg.length), null);
    }

    private void doAvatar(Chat ch) throws Exception {
        byte[] jpg = avatarStore.get(ch.c, ch.avHash);
        if (jpg == null) {
            String[] r = proto.call(new String[] { "avatar", ch.c, String.valueOf(Theme.avSize()) });
            if (r.length == 0) return;
            String[] f = Util.fields(r[0]);
            jpg = Util.unbase64(f[0]);
            avatarStore.put(ch.c, f.length > 1 ? f[1] : ch.avHash, jpg);
        }
        try {
            ch.avatar = Theme.round(Image.createImage(jpg, 0, jpg.length), Theme.WHITE);
        } catch (Throwable t) {
            ch.avatar = Image.createImage(jpg, 0, jpg.length);
        }
        Displayable d = display.getCurrent();
        if (d instanceof Canvas) ((Canvas) d).repaint();
    }

    private void doPoll() throws Exception {
        String[] rows = proto.call(new String[] { "poll", bootId, seq, "0" });
        String[] head = Util.fields(rows[0]);
        boolean restarted = !head[0].equals(bootId);
        bootId = head[0];
        seq = head[1];
        if (restarted) {
            // server restarted: its recent messages are not relative to our seq
            doChats();
            return;
        }
        String alertName = null, alertText = null;
        boolean markOpen = false;
        ChatView v = chatView;
        for (int i = 1; i < rows.length; i++) {
            String[] f = Util.fields(rows[i]);
            if (f.length < 5) continue;
            String c = f[0], name = f[2], who = f[3], text = f[4];
            String att = f.length > 5 ? f[5] : "";
            long ts = parseLong(f[1]);
            boolean mine = who.equals("Me");
            boolean open = v != null && c.equals(v.c);
            String shown = text.length() > 0 ? text : att.indexOf(":s:") >= 0 ? "Sticker" : att.length() > 0 ? "Photo" : "";
            if (open) {
                Msg m = new Msg(ts, who, text, att);
                if (v.append(m) && !mine) {
                    markOpen = true;
                    if (!v.atBottom()) showToast("New message");
                    if ((alerts & 1) != 0) display.vibrate(200);
                }
            } else if (!mine) {
                alertName = name;
                alertText = (who.length() > 0 ? firstWord(who) + ": " : "") + shown;
            }
            String prefix = mine ? "You: " : who.length() > 0 ? firstWord(who) + ": " : "";
            touchChat(c, name, prefix + shown, ts, !mine && !open);
        }
        if (markOpen) enqueue(T_MARK, v.c, null, null);
        if (alertName != null) notifyNew(alertName, alertText);
        if (rows.length > 1) listView.repaint();
    }

    // ==================== helpers ====================

    private Chat chat(String c) {
        synchronized (chats) {
            for (int i = 0; i < chats.size(); i++) {
                Chat ch = (Chat) chats.elementAt(i);
                if (ch.c.equals(c)) return ch;
            }
        }
        return null;
    }

    /** New activity in a chat: move it to the top with a new preview. */
    private void touchChat(String c, String name, String preview, long ts, boolean unread) {
        synchronized (chats) {
            Chat ch = chat(c);
            if (ch == null) {
                ch = new Chat();
                ch.c = c;
                ch.name = name;
            } else {
                chats.removeElement(ch);
            }
            String p = preview.replace('\n', ' ');
            ch.preview = p.length() > 48 ? p.substring(0, 48) : p;
            if (ts > ch.ts) ch.ts = ts;
            if (unread) ch.unread++;
            chats.insertElementAt(ch, 0);
        }
        Chat sel = listView.selected();
        if (sel != null) listView.select(sel.c);
    }

    private void notifyNew(String name, String text) {
        if ((alerts & 1) != 0) display.vibrate(400);
        if ((alerts & 2) != 0) AlertType.INFO.playSound(display);
        display.flashBacklight(1000);
        headline = "New: " + Theme.clean(name);
        headlineUntil = System.currentTimeMillis() + 6000;
        showToast(Theme.clean(name) + ": " + text);
    }

    private static String firstWord(String s) {
        int sp = s.indexOf(' ');
        return sp > 0 ? s.substring(0, sp) : s;
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return 0; }
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return 0; }
    }
}
