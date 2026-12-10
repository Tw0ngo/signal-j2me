import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Hashtable;
import javax.microedition.rms.RecordEnumeration;
import javax.microedition.rms.RecordStore;

/** Profile pictures cached in RMS, so the chat list has them right after start. */
final class AvatarStore {
    private static final int MAX = 60;
    private final Hashtable ids = new Hashtable();      // chat -> Integer record id
    private final Hashtable hashes = new Hashtable();   // chat -> hash

    AvatarStore() {
        RecordStore rs = null;
        try {
            rs = RecordStore.openRecordStore("av", true);
            RecordEnumeration e = rs.enumerateRecords(null, null, false);
            while (e.hasNextElement()) {
                int id = e.nextRecordId();
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(rs.getRecord(id)));
                String c = in.readUTF();
                ids.put(c, new Integer(id));
                hashes.put(c, in.readUTF());
            }
            e.destroy();
        } catch (Exception e) {
            // empty cache
        } finally {
            close(rs);
        }
    }

    byte[] get(String c, String hash) {
        if (!hash.equals(hashes.get(c))) return null;
        RecordStore rs = null;
        try {
            rs = RecordStore.openRecordStore("av", true);
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(rs.getRecord(((Integer) ids.get(c)).intValue())));
            in.readUTF();
            in.readUTF();
            byte[] b = new byte[in.readInt()];
            in.readFully(b);
            return b;
        } catch (Exception e) {
            return null;
        } finally {
            close(rs);
        }
    }

    void put(String c, String hash, byte[] jpeg) {
        RecordStore rs = null;
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bo);
            out.writeUTF(c);
            out.writeUTF(hash);
            out.writeInt(jpeg.length);
            out.write(jpeg);
            byte[] rec = bo.toByteArray();
            rs = RecordStore.openRecordStore("av", true);
            Integer id = (Integer) ids.get(c);
            if (id != null) {
                rs.setRecord(id.intValue(), rec, 0, rec.length);
            } else if (ids.size() < MAX) {
                ids.put(c, new Integer(rs.addRecord(rec, 0, rec.length)));
            } else {
                return;
            }
            hashes.put(c, hash);
        } catch (Exception e) {
            // full: just don't cache
        } finally {
            close(rs);
        }
    }

    private static void close(RecordStore rs) {
        try {
            if (rs != null) rs.closeRecordStore();
        } catch (Exception e) {
            // ignore
        }
    }
}
