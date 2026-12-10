import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Graphics;
import javax.microedition.lcdui.Image;

/** Full-screen photo on black: received photos and the preview of a new one. */
final class ImageView extends Canvas {
    private final SignalME app;
    final String title;
    final Msg msg;          // null for the camera preview
    Image img;
    String note;            // "Loading ...", errors, sizes

    ImageView(SignalME app, String title, Msg msg) {
        this.app = app;
        this.title = title;
        this.msg = msg;
    }

    void setImage(Image img, String note) {
        this.img = img;
        this.note = note;
        repaint();
    }

    protected void paint(Graphics g) {
        int w = getWidth(), h = getHeight();
        g.setColor(0x000000);
        g.fillRect(0, 0, w, h);
        if (img != null) {
            g.drawImage(img, w / 2, h / 2, Graphics.HCENTER | Graphics.VCENTER);
        }
        int fh = Theme.F.getHeight();
        g.setFont(Theme.F);
        g.setColor(0x202226);
        g.fillRect(0, 0, w, fh + 6);
        g.setColor(Theme.WHITE);
        g.drawString(Theme.fit(Theme.F, title, w - 8), 4, 3, Theme.TL);
        if (note != null) {
            if (img == null) {
                g.setColor(0xC8CDD3);
                g.drawString(note, w / 2, h / 2 - fh / 2, Theme.TC);
            } else {
                Theme.toast(g, w, h - fh - 14, note);
            }
        }
        if (app.busy) {
            for (int i = 0; i < 3; i++) {
                g.setColor(i == app.tick % 3 ? Theme.WHITE : 0x55595F);
                g.fillArc(w - 20 + i * 6, fh / 2, 4, 4, 0, 360);
            }
        }
    }

    protected void keyPressed(int key) {
        app.imageKey(this, getGameAction(key));
    }
}
