import java.util.Vector;
import javax.microedition.lcdui.Image;

/** One conversation in the list. */
final class Chat {
    String c;
    String name;
    String preview;
    int unread;
    long ts;
    String avHash = "";
    Image avatar;
    boolean avRequested;
}

/** One message in a chat. Layout fields are filled by ChatView. */
final class Msg {
    static final int OK = 0, SENDING = 1, FAILED = 2;

    long ts;
    String who;       // "" in 1:1 chats for the other person, "Me" for own messages
    String text;
    boolean mine;
    int state = OK;
    String progress;  // upload progress text

    // first showable attachment: index on the server, kind 'i' image / 's' sticker, original size
    int attIdx = -1;
    char kind;
    int aw, ah;
    byte[] jpeg;
    Image img;
    boolean imgRequested, imgFailed;

    // layout
    Vector lines;
    String day;
    boolean showName, bare, timeInline;
    int y, h, bw, iw, ih;

    Msg(long ts, String who, String text, String att) {
        this.ts = ts;
        this.who = who;
        this.text = text;
        this.mine = "Me".equals(who);
        if (att != null && att.length() > 0) {
            int comma = att.indexOf(',');
            String[] p = Util.split(comma > 0 ? att.substring(0, comma) : att, ':');
            if (p.length >= 4) {
                try {
                    attIdx = Integer.parseInt(p[0]);
                    kind = p[1].charAt(0);
                    aw = Integer.parseInt(p[2]);
                    ah = Integer.parseInt(p[3]);
                } catch (Exception e) {
                    attIdx = -1;
                }
            }
        }
    }

    boolean hasImage() {
        return attIdx >= 0;
    }
}
