import java.io.IOException;

/** HTTP POST transport, so the protocol can be tested on a desktop JVM too. */
interface Net {
    /** Returns the response body of a 200 response, throws IOException("HTTP nnn") otherwise. */
    byte[] post(String url, byte[] body) throws IOException;
}
