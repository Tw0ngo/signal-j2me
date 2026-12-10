import java.util.Vector;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Graphics;

/** Conversation list: avatar, name, time, preview, unread badge. */
final class ChatListView extends Canvas {

    private final SignalME app;
    int sel;
    private int scroll;

    ChatListView(SignalME app) {
        this.app = app;
    }

    private int rowH() {
        return Theme.avSize() + 10;
    }

    Chat selected() {
        Vector v = app.chats;
        return sel >= 0 && sel < v.size() ? (Chat) v.elementAt(sel) : null;
    }

    void select(String c) {
        Vector v = app.chats;
        for (int i = 0; i < v.size(); i++) {
            if (((Chat) v.elementAt(i)).c.equals(c)) {
                sel = i;
                return;
            }
        }
    }

    protected void paint(Graphics g) {
        int w = getWidth(), h = getHeight();
        String title = app.offline ? "Signal - offline" : app.headline != null ? app.headline : "Signal";
        g.setColor(Theme.WHITE);
        g.fillRect(0, 0, w, h);
        int top = Theme.header(g, w, title, null, null, null, app.busy, app.tick);
        Vector chats = app.chats;
        int rh = rowH();
        int viewH = h - top;

        if (sel >= chats.size()) sel = chats.size() - 1;
        if (sel < 0) sel = 0;
        if (sel * rh < scroll) scroll = sel * rh;
        if ((sel + 1) * rh > scroll + viewH) scroll = (sel + 1) * rh - viewH;
        if (scroll < 0) scroll = 0;

        g.setClip(0, top, w, viewH);
        long now = app.now();
        for (int i = 0; i < chats.size(); i++) {
            int y = top + i * rh - scroll;
            if (y + rh <= top || y >= h) continue;
            drawRow(g, (Chat) chats.elementAt(i), y, w, rh, i == sel, now);
        }
        g.setClip(0, 0, w, h);

        if (chats.size() == 0) {
            g.setColor(Theme.GRAY);
            g.setFont(Theme.F);
            String s = app.busy ? "Loading chats ..." : "No chats yet";
            g.drawString(s, w / 2, top + viewH / 2 - Theme.F.getHeight(), Theme.TC);
            if (!app.busy) g.drawString("Menu > New chat", w / 2, top + viewH / 2 + 2, Theme.TC);
        } else if (chats.size() * rh > viewH) {
            int bar = Math.max(10, viewH * viewH / (chats.size() * rh));
            int by = top + (viewH - bar) * scroll / Math.max(1, chats.size() * rh - viewH);
            g.setColor(0xB8C0CA);
            g.fillRect(w - 2, by, 2, bar);
        }
        Theme.toast(g, w, h - Theme.F.getHeight() - 14, app.toastText());
    }

    private void drawRow(Graphics g, Chat ch, int y, int w, int rh, boolean selected, long now) {
        if (selected) {
            g.setColor(Theme.SELECTED);
            g.fillRect(0, y, w, rh);
        }
        if (ch.avatar == null && ch.avHash.length() > 0 && !ch.avRequested) app.requestAvatar(ch);
        int av = Theme.avSize();
        Theme.avatar(g, ch.avatar, ch.name, 5, y + (rh - av) / 2, av);

        int x = av + 11;
        int fh = Theme.FB.getHeight();
        int ty = y + (rh - fh - Theme.F.getHeight() - 2) / 2;

        String when = ch.ts > 0 ? Theme.shortWhen(ch.ts, now) : "";
        g.setFont(Theme.F);
        int ww = Theme.F.stringWidth(when);
        g.setColor(ch.unread > 0 ? Theme.BLUE : Theme.GRAY);
        g.drawString(when, w - 6, ty + 1, Theme.TR);

        g.setFont(Theme.FB);
        g.setColor(Theme.TEXT);
        g.drawString(Theme.fit(Theme.FB, Theme.clean(ch.name), w - x - ww - 12), x, ty, Theme.TL);

        int badgeW = 0;
        int py = ty + fh + 2;
        if (ch.unread > 0) {
            String n = ch.unread > 99 ? "99+" : String.valueOf(ch.unread);
            int bh = Theme.F.getHeight();
            badgeW = Math.max(bh, Theme.F.stringWidth(n) + 8);
            g.setColor(Theme.BLUE);
            g.fillRoundRect(w - 6 - badgeW, py, badgeW, bh, bh, bh);
            g.setColor(Theme.WHITE);
            g.setFont(Theme.F);
            g.drawString(n, w - 6 - badgeW / 2, py, Theme.TC);
            badgeW += 4;
        }
        g.setFont(ch.unread > 0 ? Theme.FB : Theme.F);
        g.setColor(ch.unread > 0 ? Theme.TEXT : Theme.GRAY);
        String p = ch.preview == null ? "" : ch.preview;
        g.drawString(Theme.fit(g.getFont(), p, w - x - badgeW - 6), x, py, Theme.TL);

        if (!selected) {
            g.setColor(Theme.LINE);
            g.drawLine(x, y + rh - 1, w, y + rh - 1);
        }
    }

    protected void keyPressed(int key) {
        int ga = getGameAction(key);
        int n = app.chats.size();
        if (ga == UP) {
            if (sel > 0) sel--;
            else sel = Math.max(0, n - 1);   // wrap around like the phone's own menus
        } else if (ga == DOWN) {
            if (sel < n - 1) sel++;
            else sel = 0;
        } else if (ga == LEFT) {
            sel = Math.max(0, sel - 4);
        } else if (ga == RIGHT) {
            sel = Math.min(n - 1, sel + 4);
        } else if (ga == FIRE) {
            Chat ch = selected();
            if (ch != null) app.openChat(ch.c, ch.name);
            return;
        } else {
            return;
        }
        repaint();
    }

    protected void keyRepeated(int key) {
        int ga = getGameAction(key);
        if (ga == UP || ga == DOWN) keyPressed(key);
    }
}
