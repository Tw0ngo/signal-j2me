import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import javax.microedition.io.Connector;
import javax.microedition.io.HttpConnection;

final class HttpNet implements Net {
    public byte[] post(String url, byte[] body) throws IOException {
        HttpConnection c = null;
        OutputStream os = null;
        InputStream is = null;
        try {
            c = (HttpConnection) Connector.open(url, Connector.READ_WRITE, true);
            c.setRequestMethod(HttpConnection.POST);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setRequestProperty("Content-Length", String.valueOf(body.length));
            os = c.openOutputStream();
            os.write(body);
            os.flush();
            int code = c.getResponseCode();
            if (code != HttpConnection.HTTP_OK) throw new IOException("HTTP " + code);
            is = c.openInputStream();
            int len = (int) c.getLength();
            ByteArrayOutputStream out = new ByteArrayOutputStream(len > 0 ? len : 1024);
            byte[] buf = new byte[512];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            try { if (is != null) is.close(); } catch (IOException e) {}
            try { if (os != null) os.close(); } catch (IOException e) {}
            try { if (c != null) c.close(); } catch (IOException e) {}
        }
    }
}
