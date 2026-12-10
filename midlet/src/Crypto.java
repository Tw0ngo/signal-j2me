/**
 * SHA-256, HMAC-SHA256 and ChaCha20 (RFC 7539) for CLDC 1.1, which has no crypto API.
 */
final class Crypto {
    private static final int[] K = {
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
    };

    private Crypto() {}

    static byte[] sha256(byte[] data) {
        int[] h = { 0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19 };
        int len = data.length;
        int total = ((len + 9 + 63) / 64) * 64;
        byte[] m = new byte[total];
        System.arraycopy(data, 0, m, 0, len);
        m[len] = (byte) 0x80;
        long bits = (long) len * 8;
        for (int i = 0; i < 8; i++) m[total - 1 - i] = (byte) (bits >>> (8 * i));
        int[] w = new int[64];
        for (int off = 0; off < total; off += 64) {
            for (int i = 0; i < 16; i++) {
                int j = off + i * 4;
                w[i] = ((m[j] & 0xff) << 24) | ((m[j + 1] & 0xff) << 16) | ((m[j + 2] & 0xff) << 8) | (m[j + 3] & 0xff);
            }
            for (int i = 16; i < 64; i++) {
                int a = w[i - 15], b = w[i - 2];
                int s0 = rotr(a, 7) ^ rotr(a, 18) ^ (a >>> 3);
                int s1 = rotr(b, 17) ^ rotr(b, 19) ^ (b >>> 10);
                w[i] = w[i - 16] + s0 + w[i - 7] + s1;
            }
            int a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
            for (int i = 0; i < 64; i++) {
                int t1 = hh + (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) + ((e & f) ^ (~e & g)) + K[i] + w[i];
                int t2 = (rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) + ((a & b) ^ (a & c) ^ (b & c));
                hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
            }
            h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) {
            out[i * 4] = (byte) (h[i] >>> 24);
            out[i * 4 + 1] = (byte) (h[i] >>> 16);
            out[i * 4 + 2] = (byte) (h[i] >>> 8);
            out[i * 4 + 3] = (byte) h[i];
        }
        return out;
    }

    private static int rotr(int x, int n) {
        return (x >>> n) | (x << (32 - n));
    }

    /** HMAC-SHA256 over the concatenation of parts. key must be at most 64 bytes. */
    static byte[] hmac(byte[] key, byte[][] parts) {
        byte[] ipad = new byte[64];
        byte[] opad = new byte[64];
        for (int i = 0; i < 64; i++) {
            byte k = i < key.length ? key[i] : 0;
            ipad[i] = (byte) (k ^ 0x36);
            opad[i] = (byte) (k ^ 0x5c);
        }
        int len = 64;
        for (int i = 0; i < parts.length; i++) len += parts[i].length;
        byte[] inner = new byte[len];
        System.arraycopy(ipad, 0, inner, 0, 64);
        int p = 64;
        for (int i = 0; i < parts.length; i++) {
            System.arraycopy(parts[i], 0, inner, p, parts[i].length);
            p += parts[i].length;
        }
        byte[] ih = sha256(inner);
        byte[] outer = new byte[96];
        System.arraycopy(opad, 0, outer, 0, 64);
        System.arraycopy(ih, 0, outer, 64, 32);
        return sha256(outer);
    }

    static byte[] hmac(byte[] key, byte[] data) {
        return hmac(key, new byte[][] { data });
    }

    /** ChaCha20 with a 32-byte key, 12-byte nonce and block counter starting at 0. */
    static byte[] chacha20(byte[] key, byte[] nonce, byte[] in) {
        int[] s = new int[16];
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574;
        for (int i = 0; i < 8; i++) s[4 + i] = le(key, i * 4);
        s[12] = 0;
        for (int i = 0; i < 3; i++) s[13 + i] = le(nonce, i * 4);
        int[] x = new int[16];
        byte[] out = new byte[in.length];
        for (int off = 0; off < in.length; off += 64) {
            System.arraycopy(s, 0, x, 0, 16);
            for (int r = 0; r < 10; r++) {
                qr(x, 0, 4, 8, 12); qr(x, 1, 5, 9, 13); qr(x, 2, 6, 10, 14); qr(x, 3, 7, 11, 15);
                qr(x, 0, 5, 10, 15); qr(x, 1, 6, 11, 12); qr(x, 2, 7, 8, 13); qr(x, 3, 4, 9, 14);
            }
            for (int i = 0; i < 16 && off + i * 4 < in.length; i++) {
                int v = x[i] + s[i];
                for (int b = 0; b < 4; b++) {
                    int p = off + i * 4 + b;
                    if (p >= in.length) break;
                    out[p] = (byte) (in[p] ^ (v >>> (8 * b)));
                }
            }
            s[12]++;
        }
        return out;
    }

    private static int le(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8) | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }

    private static void qr(int[] x, int a, int b, int c, int d) {
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 16);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 12);
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 8);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 7);
    }

    private static int rotl(int x, int n) {
        return (x << n) | (x >>> (32 - n));
    }

    static boolean equal16(byte[] a, int aOff, byte[] b) {
        int d = 0;
        for (int i = 0; i < 16; i++) d |= a[aOff + i] ^ b[i];
        return d == 0;
    }
}
