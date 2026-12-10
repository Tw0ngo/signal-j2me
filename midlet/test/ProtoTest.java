import java.io.*;
import java.net.*;

class ProtoTest {
    public static void main(String[] a) throws Exception {
        Net net = new Net() {
            public byte[] post(String url, byte[] body) throws IOException {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestMethod("POST"); c.setDoOutput(true);
                c.getOutputStream().write(body);
                if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
                InputStream in = c.getInputStream(); ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[512]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n); return o.toByteArray();
            }
        };
        Proto p = new Proto(net, a[1], a[0], 7);
        // SHA-256 known answer
        byte[] h = Crypto.sha256(Util.utf8("abc"));
        StringBuffer hex = new StringBuffer(); for (byte b : h) hex.append(String.format("%02x", b));
        System.out.println("sha256(abc) ok: " + hex.toString().equals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
        for (int i = 2; i < a.length; i++) {
            String[] r = p.call(Util.split(a[i], '|'));
            System.out.println(">> " + a[i]);
            for (String row : r) { String[] f = Util.fields(row); System.out.println("   " + String.join(" ¦ ", f)); }
        }
        try { new Proto(net, a[1], "aaaaaaaaaaaaaaaaaaaaaaaaaa", 1).call(new String[]{"hello"}); }
        catch (Proto.ServerError e) { System.out.println("wrong key -> " + e.getMessage()); }
    }
}
