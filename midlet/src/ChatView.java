import java.util.Vector;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Font;
import javax.microedition.lcdui.Graphics;
import javax.microedition.lcdui.Image;

/**
 * A conversation: bubbles (own right/blue, others left/white), day separators,
 * inline photos and stickers, a "write a message" bar at the bottom.
 *
 * Joystick up/down moves between messages (long ones scroll in steps), left/right
 * page, FIRE opens a photo or starts writing, any digit key starts writing.
 */
final class ChatView extends Canvas {
    static final int PAD = 5;
    static final int THUMB = 112;
    static final int MAX_DECODED = 8;

    private final SignalME app;
    final String c;
    String name;
    boolean group;
    boolean hasOlder;
    boolean loadingOlder;
    final Vector msgs = new Vector();

    int sel;            // msgs index, msgs.size() = the compose bar
    private int scroll;
    private int contentH;
    private int topPad;
    private boolean dirty = true;
    private int layoutW;
    private int decoded;
    private boolean stickToBottom = true;
    private boolean camFocus;   // the camera button next to the input bar is selected

    ChatView(SignalME app, String c, String name) {
        this.app = app;
        this.c = c;
        this.name = name;
    }

    // ==================== content ====================

    void setMessages(Vector v) {
        msgs.removeAllElements();
        for (int i = 0; i < v.size(); i++) msgs.addElement(v.elementAt(i));
        sel = msgs.size();
        stickToBottom = true;
        dirty = true;
        repaint();
    }

    void prepend(Vector older) {
        int oldH = contentH;
        for (int i = older.size() - 1; i >= 0; i--) {
            Msg m = (Msg) older.elementAt(i);
            if (find(m.ts, m.text) == null) {
                msgs.insertElementAt(m, 0);
                sel++;
            }
        }
        relayout();
        scroll += contentH - oldH;   // keep the view where it was
        repaint();
    }

    /** Adds a message unless it is already there. Returns false for duplicates. */
    boolean append(Msg m) {
        if (find(m.ts, m.text) != null) return false;
        boolean atBottom = sel >= msgs.size();
        int at = msgs.size();
        while (at > 0 && ((Msg) msgs.elementAt(at - 1)).ts > m.ts && ((Msg) msgs.elementAt(at - 1)).state == Msg.OK) at--;
        msgs.insertElementAt(m, at);
        if (atBottom) {
            sel = msgs.size();
            stickToBottom = true;
        } else if (at <= sel) {
            sel++;
        }
        dirty = true;
        repaint();
        return true;
    }

    Msg find(long ts, String text) {
        for (int i = msgs.size() - 1; i >= 0; i--) {
            Msg m = (Msg) msgs.elementAt(i);
            // own messages: the server may have changed the text (emoji, EUR), the timestamp is the same
            if (m.ts == ts && (text == null || m.text.equals(text) || m.mine)) return m;
        }
        return null;
    }

    boolean atBottom() {
        return sel >= msgs.size();
    }

    void changed() {
        dirty = true;
        repaint();
    }

    long oldestTs() {
        for (int i = 0; i < msgs.size(); i++) {
            Msg m = (Msg) msgs.elementAt(i);
            if (m.state == Msg.OK) return m.ts;
        }
        return 0;
    }

    Msg selected() {
        return sel >= 0 && sel < msgs.size() ? (Msg) msgs.elementAt(sel) : null;
    }

    // ==================== layout ====================

    private int headerH() {
        return Theme.FB.getHeight() + Theme.F.getHeight() + 6;
    }

    private int composerH() {
        return Theme.F.getHeight() + 14;
    }

    private void relayout() {
        int w = getWidth();
        layoutW = w;
        int inner = Math.max(80, w * 3 / 4) - 2 * PAD;
        Font f = Theme.F;
        int fh = f.getHeight();
        long now = app.now();

        topPad = hasOlder || loadingOlder ? fh + 10 : 6;
        int y = topPad;
        int prevDay = -1;
        String prevWho = null;
        boolean prevMine = false;
        for (int i = 0; i < msgs.size(); i++) {
            Msg m = (Msg) msgs.elementAt(i);
            int dk = Theme.dayKey(m.ts);
            m.day = dk != prevDay ? Theme.dayLabel(m.ts, now) : null;
            if (m.day != null) y += fh + 10;
            boolean cont = m.day == null && prevWho != null && prevWho.equals(m.who) && prevMine == m.mine;
            y += cont ? 2 : 6;
            m.showName = group && !m.mine && !cont && m.who.length() > 0;

            // photo box
            m.iw = 0;
            m.ih = 0;
            if (m.hasImage()) {
                if (m.img != null) {
                    m.iw = m.img.getWidth();
                    m.ih = m.img.getHeight();
                } else if (m.kind == 's') {
                    m.iw = m.ih = 80;
                } else if (m.aw > 0 && m.ah > 0) {
                    if (m.aw >= m.ah) {
                        m.iw = Math.min(THUMB, inner);
                        m.ih = Math.max(24, m.iw * m.ah / m.aw);
                    } else {
                        m.ih = THUMB;
                        m.iw = Math.max(24, THUMB * m.aw / m.ah);
                    }
                } else {
                    m.iw = 96;
                    m.ih = 72;
                }
            }
            String text = m.text;
            m.lines = text.length() > 0 ? Theme.wrap(f, text, inner) : new Vector();
            int maxLine = 0;
            for (int k = 0; k < m.lines.size(); k++) maxLine = Math.max(maxLine, f.stringWidth((String) m.lines.elementAt(k)));
            int lastW = m.lines.size() > 0 ? f.stringWidth((String) m.lines.lastElement()) : 0;
            int tw = f.stringWidth(statusText(m));
            m.timeInline = m.lines.size() > 0 && lastW + 8 + tw <= inner;
            int nameW = m.showName ? Theme.FB.stringWidth(m.who) : 0;
            int cw = Math.max(Math.max(maxLine, m.iw), Math.max(nameW, m.timeInline ? lastW + 8 + tw : tw));
            m.bw = Math.min(cw, inner) + 2 * PAD;
            m.bare = m.kind == 's' && m.lines.size() == 0;
            int bh = PAD + (m.showName ? Theme.FB.getHeight() : 0)
                    + (m.ih > 0 ? m.ih + (m.lines.size() > 0 ? 3 : 0) : 0)
                    + m.lines.size() * fh + (m.timeInline ? 0 : fh) + PAD;
            if (m.bare) bh = (m.showName ? Theme.FB.getHeight() : 0) + m.ih + fh + 2;
            m.h = bh;
            m.y = y;
            y += bh;
            prevDay = dk;
            prevWho = m.who;
            prevMine = m.mine;
        }
        contentH = y + 8;
        dirty = false;
    }

    private static String statusText(Msg m) {
        if (m.state == Msg.SENDING) return m.progress != null ? m.progress : "sending ...";
        if (m.state == Msg.FAILED) return "Failed - FIRE";
        return Theme.time(m.ts);
    }

    // ==================== painting ====================

    protected void paint(Graphics g) {
        int w = getWidth(), h = getHeight();
        if (dirty || layoutW != w) relayout();

        String sub = app.offline ? "offline" : group ? "Group" : "Signal";
        int top = Theme.header(g, w, Theme.clean(name), sub, app.avatarOf(c), name, app.busy, app.tick);
        int bottom = h - composerH();
        int viewH = bottom - top;

        if (stickToBottom) {
            scroll = contentH - viewH;
            stickToBottom = false;
        }
        int max = Math.max(0, contentH - viewH);
        if (scroll > max) scroll = max;
        if (scroll < 0) scroll = 0;

        g.setColor(Theme.CHAT_BG);
        g.fillRect(0, top, w, viewH);
        g.setClip(0, top, w, viewH);

        int fh = Theme.F.getHeight();
        if (hasOlder || loadingOlder) {
            int y = top - scroll + 4;
            g.setFont(Theme.F);
            g.setColor(Theme.GRAY);
            g.drawString(loadingOlder ? "Loading older ..." : "Up for older", w / 2, y, Theme.TC);
        }
        if (msgs.size() == 0) {
            g.setFont(Theme.F);
            g.setColor(Theme.GRAY);
            g.drawString(app.busy ? "Loading ..." : "No messages yet", w / 2, top + viewH / 2 - fh / 2, Theme.TC);
        }
        for (int i = 0; i < msgs.size(); i++) {
            Msg m = (Msg) msgs.elementAt(i);
            int y = top + m.y - scroll;
            // the separator sits in the fh + 10 px reserved above the 6 px gap (see relayout)
            int sepY = m.day != null ? y - fh - 12 : y;
            if (y + m.h < top) continue;
            if (sepY > bottom) break;
            if (m.day != null) drawDay(g, w, sepY, m.day);
            drawMsg(g, m, w, y, i == sel);
        }
        g.setClip(0, 0, w, h);

        // scroll bar
        if (contentH > viewH) {
            int bar = Math.max(10, viewH * viewH / contentH);
            int by = top + (viewH - bar) * scroll / Math.max(1, contentH - viewH);
            g.setColor(0xA9B3BF);
            g.fillRect(w - 2, by, 2, bar);
        }
        drawComposer(g, w, bottom, sel >= msgs.size() && !camFocus, sel >= msgs.size() && camFocus);
        Theme.toast(g, w, top + 4, app.toastText());
    }

    private void drawDay(Graphics g, int w, int y, String label) {
        g.setFont(Theme.F);
        int tw = Theme.F.stringWidth(label) + 14;
        int th = Theme.F.getHeight() + 2;
        g.setColor(Theme.DAY_BG);
        g.fillRoundRect((w - tw) / 2, y, tw, th, th, th);
        g.setColor(0x4F5964);
        g.drawString(label, w / 2, y + 1, Theme.TC);
    }

    private void drawMsg(Graphics g, Msg m, int w, int y, boolean selected) {
        int fh = Theme.F.getHeight();
        int x = m.mine ? w - 6 - m.bw : 6;
        if (!m.bare) {
            g.setColor(m.state == Msg.FAILED ? 0xF6D5D2 : m.mine ? Theme.BLUE : Theme.WHITE);
            g.fillRoundRect(x, y, m.bw, m.h, 14, 14);
        }
        if (selected) {
            g.setColor(m.mine ? 0x0B2E7A : 0x5A6C80);
            g.drawRoundRect(x - 1, y - 1, m.bw + 1, m.h + 1, 16, 16);
            g.drawRoundRect(x, y, m.bw - 1, m.h - 1, 14, 14);
        }
        int cy = m.bare ? y : y + PAD;
        int cx = m.bare ? x : x + PAD;
        if (m.showName) {
            g.setFont(Theme.FB);
            g.setColor(Theme.color(m.who));
            g.drawString(Theme.fit(Theme.FB, m.who, m.bw - 2 * PAD), cx, cy, Theme.TL);
            cy += Theme.FB.getHeight();
        }
        if (m.ih > 0) {
            Image img = image(m);
            if (img != null) {
                g.drawImage(img, cx, cy, Theme.TL);
            } else {
                g.setColor(m.mine ? 0x5C8DF2 : Theme.PLACEHOLDER);
                g.fillRoundRect(cx, cy, m.iw, m.ih, 8, 8);
                if (m.kind != 's') Theme.camera(g, cx + m.iw / 2 - 6, cy + m.ih / 2 - 12, m.mine ? Theme.WHITE : 0x8794A3);
                g.setFont(Theme.F);
                g.setColor(m.mine ? Theme.WHITE : 0x5A6672);
                String label = m.state == Msg.SENDING ? "sending" : m.imgFailed ? "can't load" : m.kind == 's' ? "Sticker" : "Photo";
                g.drawString(label, cx + m.iw / 2, cy + m.ih / 2 + 2, Theme.TC);
                if (!m.imgRequested && m.state == Msg.OK) {
                    m.imgRequested = true;
                    app.requestImage(this, m, THUMB, THUMB);
                }
            }
            cy += m.ih + (m.lines.size() > 0 ? 3 : 0);
        }
        g.setFont(Theme.F);
        g.setColor(m.mine && m.state != Msg.FAILED ? Theme.WHITE : Theme.TEXT);
        for (int i = 0; i < m.lines.size(); i++) {
            g.drawString((String) m.lines.elementAt(i), cx, cy, Theme.TL);
            cy += fh;
        }
        String st = statusText(m);
        g.setColor(m.state == Msg.FAILED ? Theme.RED : m.mine ? Theme.MINE_TIME : Theme.GRAY);
        if (m.bare) {
            g.drawString(st, m.mine ? x + m.bw : x, y + m.h - fh, m.mine ? Theme.TR : Theme.TL);
        } else {
            g.drawString(st, x + m.bw - PAD, m.timeInline ? cy - fh : cy, Theme.TR);
        }
    }

    /** Decodes stored JPEG bytes lazily, keeping only a few images decoded (small heap). */
    private Image image(Msg m) {
        if (m.img != null || m.jpeg == null) return m.img;
        if (decoded >= MAX_DECODED) {
            // drop the decoded image furthest away from the selection
            int far = -1, dist = -1;
            for (int i = 0; i < msgs.size(); i++) {
                Msg o = (Msg) msgs.elementAt(i);
                if (o.img != null && o.jpeg != null && Math.abs(i - sel) > dist) {
                    dist = Math.abs(i - sel);
                    far = i;
                }
            }
            if (far >= 0) {
                ((Msg) msgs.elementAt(far)).img = null;
                decoded--;
            }
        }
        try {
            m.img = Image.createImage(m.jpeg, 0, m.jpeg.length);
            decoded++;
        } catch (Throwable t) {
            m.jpeg = null;
            m.imgFailed = true;
        }
        return m.img;
    }

    void imageLoaded(Msg m, byte[] jpeg) {
        m.jpeg = jpeg;
        boolean bottom = atBottom();
        image(m);
        dirty = true;
        if (bottom) stickToBottom = true;
        repaint();
    }

    private void drawComposer(Graphics g, int w, int y, boolean focused, boolean camSel) {
        int h = composerH();
        g.setColor(Theme.WHITE);
        g.fillRect(0, y, w, h);
        g.setColor(Theme.LINE);
        g.drawLine(0, y, w, y);
        int bx = 6, by = y + 4, bw = w - 12 - (app.canCamera() ? 20 : 0), bh = h - 8;
        g.setColor(focused ? 0xEEF3FE : 0xF1F3F5);
        g.fillRoundRect(bx, by, bw, bh, bh, bh);
        if (focused) {
            g.setColor(Theme.BLUE);
            g.drawRoundRect(bx, by, bw - 1, bh - 1, bh, bh);
        }
        g.setFont(Theme.F);
        g.setColor(focused ? Theme.BLUE_DARK : Theme.GRAY);
        g.drawString(focused ? "Write a message" : "Message ...", bx + 9, by + (bh - Theme.F.getHeight()) / 2, Theme.TL);
        if (app.canCamera()) {
            int cx = w - 14, cy = y + h / 2;
            if (camSel) {
                g.setColor(Theme.BLUE);
                g.fillArc(cx - 10, cy - 10, 20, 20, 0, 360);
            }
            Theme.camera(g, cx - 6, cy - 5, camSel ? Theme.WHITE : Theme.GRAY);
        }
    }

    // ==================== keys ====================

    private int viewH() {
        return getHeight() - headerH() - composerH();
    }

    private void ensureVisible(boolean fromBelow) {
        if (dirty) relayout();
        int vh = viewH();
        if (sel >= msgs.size()) {
            scroll = contentH - vh;
            return;
        }
        Msg m = (Msg) msgs.elementAt(sel);
        int topY = m.y - (m.day != null ? Theme.F.getHeight() + 16 : 4);
        int botY = m.y + m.h + 4;
        if (botY - topY > vh) {
            scroll = fromBelow ? botY - vh : topY;
        } else if (topY < scroll) {
            scroll = topY;
        } else if (botY > scroll + vh) {
            scroll = botY - vh;
        }
        if (sel == 0) scroll = 0;
    }

    protected void keyPressed(int key) {
        if (key >= KEY_NUM0 && key <= KEY_NUM9) {
            app.compose();
            return;
        }
        if (key == KEY_STAR && app.canCamera()) {
            app.takePhoto();
            return;
        }
        int ga = getGameAction(key);
        int vh = viewH();
        if (dirty) relayout();
        // in the input bar: right = camera button, left = back to the text field
        if (sel >= msgs.size() && app.canCamera()) {
            if (ga == RIGHT && !camFocus) { camFocus = true; repaint(); return; }
            if (ga == LEFT && camFocus) { camFocus = false; repaint(); return; }
            if (ga == FIRE && camFocus) { app.takePhoto(); return; }
        }
        if (ga == UP || ga == LEFT) camFocus = false;
        if (ga == UP) {
            Msg m = selected();
            if (m != null && m.h > vh && m.y < scroll) {
                scroll = Math.max(m.y - 4, scroll - vh * 2 / 3);
            } else if (sel > 0) {
                sel--;
                ensureVisible(true);
            } else {
                scroll = 0;
            }
            if (sel == 0 && hasOlder && !loadingOlder) app.loadOlder(this);
        } else if (ga == DOWN) {
            Msg m = selected();
            if (m != null && m.h > vh && m.y + m.h > scroll + vh) {
                scroll = Math.min(m.y + m.h + 4 - vh, scroll + vh * 2 / 3);
            } else if (sel < msgs.size()) {
                sel++;
                ensureVisible(false);
            }
        } else if (ga == LEFT) {
            scroll -= vh * 3 / 4;
            selectVisible();
            if (scroll <= 0 && hasOlder && !loadingOlder) app.loadOlder(this);
        } else if (ga == RIGHT) {
            scroll += vh * 3 / 4;
            if (scroll >= contentH - vh) sel = msgs.size();
            else selectVisible();
        } else if (ga == FIRE) {
            Msg m = selected();
            if (m == null) app.compose();
            else if (m.state == Msg.FAILED) app.retry(this, m);
            else if (m.hasImage() && m.state == Msg.OK) app.openImage(this, m);
            else app.compose();
            return;
        } else {
            return;
        }
        repaint();
    }

    protected void keyRepeated(int key) {
        int ga = getGameAction(key);
        if (ga == UP || ga == DOWN || ga == LEFT || ga == RIGHT) keyPressed(key);
    }

    /** After paging: select the message nearest the middle of the screen. */
    private void selectVisible() {
        if (scroll < 0) scroll = 0;
        int mid = scroll + viewH() / 2;
        for (int i = 0; i < msgs.size(); i++) {
            Msg m = (Msg) msgs.elementAt(i);
            if (m.y + m.h >= mid) {
                sel = i;
                return;
            }
        }
        sel = msgs.size();
    }
}
