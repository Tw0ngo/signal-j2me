import java.util.Calendar;
import java.util.Date;
import java.util.Vector;
import javax.microedition.lcdui.Font;
import javax.microedition.lcdui.Graphics;
import javax.microedition.lcdui.Image;

/** Colors, fonts and drawing helpers shared by all screens (176x220 is the design size). */
final class Theme {
    static final int BLUE = 0x2C6BED;
    static final int BLUE_DARK = 0x1C4FB8;
    static final int WHITE = 0xFFFFFF;
    static final int TEXT = 0x15181C;
    static final int GRAY = 0x6E7681;
    static final int LINE = 0xE7EAEE;
    static final int SELECTED = 0xE4EDFD;
    static final int CHAT_BG = 0xE6EBF1;
    static final int MINE_TIME = 0xC9DAFF;
    static final int PLACEHOLDER = 0xC6CFDA;
    static final int DAY_BG = 0xD2DAE4;
    static final int RED = 0xD93025;
    static final int[] PALETTE = {
        0xD84A38, 0xE0882A, 0x2E9B5A, 0x1C86A6, 0x5465C2, 0x9147C4, 0xCF3F78, 0x5F8A16
    };

    static final Font F = Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_PLAIN, Font.SIZE_SMALL);
    static final Font FB = Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_BOLD, Font.SIZE_SMALL);
    static final Font FH = Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_BOLD, Font.SIZE_MEDIUM);

    static final int TL = Graphics.TOP | Graphics.LEFT;
    static final int TR = Graphics.TOP | Graphics.RIGHT;
    static final int TC = Graphics.TOP | Graphics.HCENTER;

    private Theme() {}

    // ==================== names & avatars ====================

    /** Avatar size: as tall as a name line plus a preview line. */
    static int avSize() {
        return FB.getHeight() + F.getHeight();
    }

    static String clean(String name) {
        return name.startsWith("#") ? name.substring(1) : name;
    }

    static int color(String s) {
        int h = 0;
        for (int i = 0; i < s.length(); i++) h = h * 31 + s.charAt(i);
        return PALETTE[(h & 0x7fffffff) % PALETTE.length];
    }

    static String initials(String name) {
        String n = clean(name).trim();
        if (n.length() == 0) return "?";
        if (n.charAt(0) == '+') return "#";
        StringBuffer b = new StringBuffer();
        b.append(Character.toUpperCase(n.charAt(0)));
        int sp = n.lastIndexOf(' ');
        if (sp > 0 && sp + 1 < n.length()) b.append(Character.toUpperCase(n.charAt(sp + 1)));
        return b.toString();
    }

    /** Round photo or a colored circle with initials. */
    static void avatar(Graphics g, Image img, String name, int x, int y, int size) {
        if (img != null) {
            g.drawImage(img, x, y, TL);
            return;
        }
        g.setColor(color(clean(name)));
        g.fillArc(x, y, size, size, 0, 360);
        g.setColor(WHITE);
        Font f = size >= 24 ? FB : F;
        g.setFont(f);
        g.drawString(initials(name), x + size / 2, y + (size - f.getHeight()) / 2 + 1, TC);
    }

    /** Cuts a square image into a circle (transparent corners). */
    static Image round(Image src, int bg) {
        int w = src.getWidth(), h = src.getHeight();
        int[] px = new int[w * h];
        src.getRGB(px, 0, w, 0, 0, w, h);
        float r = w / 2f;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float dx = x + 0.5f - r, dy = y + 0.5f - r;
                float d = dx * dx + dy * dy;
                if (d > r * r) px[y * w + x] = 0x00000000 | (bg & 0xffffff);
                else px[y * w + x] |= 0xff000000;
            }
        }
        return Image.createRGBImage(px, w, h, true);
    }

    // ==================== text ====================

    static String fit(Font f, String s, int w) {
        if (f.stringWidth(s) <= w) return s;
        int n = s.length();
        while (n > 0 && f.substringWidth(s, 0, n) + f.stringWidth("..") > w) n--;
        return s.substring(0, n) + "..";
    }

    /** Word wrap; long words are broken. Returns a Vector of Strings. */
    static Vector wrap(Font f, String text, int w) {
        Vector out = new Vector();
        int start = 0;
        while (true) {
            int nl = text.indexOf('\n', start);
            String p = nl < 0 ? text.substring(start) : text.substring(start, nl);
            wrapLine(f, p, w, out);
            if (nl < 0) break;
            start = nl + 1;
        }
        return out;
    }

    private static void wrapLine(Font f, String p, int w, Vector out) {
        int n = p.length();
        if (n == 0) {
            out.addElement("");
            return;
        }
        int i = 0;
        while (i < n) {
            int end = i;
            int space = -1;
            while (end < n && f.substringWidth(p, i, end - i + 1) <= w) {
                if (p.charAt(end) == ' ') space = end;
                end++;
            }
            if (end >= n) {
                out.addElement(p.substring(i));
                return;
            }
            if (space > i) {
                out.addElement(p.substring(i, space));
                i = space + 1;
            } else {
                if (end == i) end = i + 1;
                out.addElement(p.substring(i, end));
                i = end;
            }
        }
    }

    // ==================== time ====================

    private static final String[] DAYS = { "Su", "Mo", "Tu", "We", "Th", "Fr", "Sa" };
    private static final String[] DAYS_LONG = { "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday" };

    static int dayKey(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTime(new Date(ts));
        return c.get(Calendar.YEAR) * 10000 + c.get(Calendar.MONTH) * 100 + c.get(Calendar.DAY_OF_MONTH);
    }

    /** 20261112_2305 for file names. */
    static String stamp(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTime(new Date(ts));
        return c.get(Calendar.YEAR) + Util.two(c.get(Calendar.MONTH) + 1) + Util.two(c.get(Calendar.DAY_OF_MONTH))
                + "_" + Util.two(c.get(Calendar.HOUR_OF_DAY)) + Util.two(c.get(Calendar.MINUTE));
    }

    static String time(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTime(new Date(ts));
        return Util.two(c.get(Calendar.HOUR_OF_DAY)) + ":" + Util.two(c.get(Calendar.MINUTE));
    }

    /** For the chat list: time today, weekday this week, date otherwise. */
    static String shortWhen(long ts, long now) {
        int k = dayKey(ts);
        if (k == dayKey(now)) return time(ts);
        if (k == dayKey(now - 86400000L)) return "Yesterday";
        Calendar c = Calendar.getInstance();
        c.setTime(new Date(ts));
        if (now - ts < 6 * 86400000L) return DAYS[c.get(Calendar.DAY_OF_WEEK) - 1];
        return Util.two(c.get(Calendar.DAY_OF_MONTH)) + "." + Util.two(c.get(Calendar.MONTH) + 1) + ".";
    }

    /** Day separator in a chat. */
    static String dayLabel(long ts, long now) {
        int k = dayKey(ts);
        if (k == dayKey(now)) return "Today";
        if (k == dayKey(now - 86400000L)) return "Yesterday";
        Calendar c = Calendar.getInstance();
        c.setTime(new Date(ts));
        if (now - ts < 6 * 86400000L) return DAYS_LONG[c.get(Calendar.DAY_OF_WEEK) - 1];
        return DAYS[c.get(Calendar.DAY_OF_WEEK) - 1] + ", " + Util.two(c.get(Calendar.DAY_OF_MONTH)) + "."
                + Util.two(c.get(Calendar.MONTH) + 1) + "." + c.get(Calendar.YEAR);
    }

    // ==================== chrome ====================

    /** Blue title bar; returns its height. */
    static int header(Graphics g, int w, String title, String sub, Image av, String avName, boolean busy, int tick) {
        int h = sub != null ? FB.getHeight() + F.getHeight() + 6 : Math.max(FH.getHeight() + 8, 24);
        g.setColor(BLUE);
        g.fillRect(0, 0, w, h);
        int x = 6;
        if (avName != null) {
            int s = avSize();
            avatar(g, av, avName, 4, (h - s) / 2, s);
            x = s + 9;
        }
        int right = busy ? 22 : 4;
        g.setColor(WHITE);
        if (sub != null) {
            g.setFont(FB);
            g.drawString(fit(FB, title, w - x - right), x, 3, TL);
            g.setColor(MINE_TIME);
            g.setFont(F);
            g.drawString(fit(F, sub, w - x - right), x, 3 + FB.getHeight(), TL);
        } else {
            g.setFont(FH);
            g.drawString(fit(FH, title, w - x - right), x, (h - FH.getHeight()) / 2, TL);
        }
        if (busy) {
            // three pulsing dots
            for (int i = 0; i < 3; i++) {
                g.setColor(i == tick % 3 ? WHITE : 0x7FA4F3);
                g.fillArc(w - 20 + i * 6, h / 2 - 2, 4, 4, 0, 360);
            }
        }
        return h;
    }

    /** Dark rounded banner (new message, errors). */
    static void toast(Graphics g, int w, int y, String text) {
        if (text == null) return;
        g.setFont(F);
        String t = fit(F, text, w - 24);
        int tw = F.stringWidth(t) + 16, th = F.getHeight() + 8;
        int x = (w - tw) / 2;
        g.setColor(0x30343A);
        g.fillRoundRect(x, y, tw, th, 12, 12);
        g.setColor(WHITE);
        g.drawString(t, w / 2, y + 4, TC);
    }

    /** Tiny camera glyph. */
    static void camera(Graphics g, int x, int y, int color) {
        g.setColor(color);
        g.fillRoundRect(x, y + 2, 12, 8, 3, 3);
        g.fillRect(x + 3, y, 5, 3);
        g.setColor(WHITE);
        g.fillArc(x + 3, y + 3, 6, 6, 0, 360);
        g.setColor(color);
        g.fillArc(x + 5, y + 5, 2, 2, 0, 360);
    }
}
