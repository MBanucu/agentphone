package dev.agentphone;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;

import android.util.Log;

/** Minimal adb client: connects to adbd on localhost, authenticates, opens shell streams. */
class AdbClient {
    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_STLS = 0x534c5453;
    private static final int A_VERSION = 0x01000001;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int MAX_DATA = 256 * 1024;

    private final Socket socket;
    private Socket tlsSocket;
    private DataInputStream in;
    private OutputStream out;
    private int nextId = 1;

    AdbClient(String host, int port, String privateKeyBase64, String publicKeyBase64)
            throws Exception {
        this(host, port, privateKeyBase64, publicKeyBase64, 15000);
    }

    AdbClient(String host, int port, String privateKeyBase64, String publicKeyBase64,
              int handshakeTimeoutMs) throws Exception {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 4000);
        socket.setSoTimeout(handshakeTimeoutMs);
        Log.i("AgentAdb", "socket connected to " + host + ":" + port);
        in = new DataInputStream(new java.io.BufferedInputStream(socket.getInputStream()));
        out = socket.getOutputStream();

        send(A_CNXN, A_VERSION, MAX_DATA, "host::\0".getBytes("UTF-8"));

        Msg m = read();
        Log.i("AgentAdb", "handshake cmd=0x" + Integer.toHexString(m.cmd)
                + " arg0=" + m.arg0 + " len=" + m.payload.length);

        if (m.cmd == A_STLS) {
            // Wireless debugging port: finish the TLS upgrade, then adbd speaks
            // the usual protocol inside the encrypted stream.
            send(A_STLS, A_VERSION, 0, new byte[0]);
            javax.net.ssl.SSLSocket ssl = AdbTls.wrap(socket, host, port, privateKeyBase64);
            ssl.setSoTimeout(handshakeTimeoutMs);
            tlsSocket = ssl;
            in = new DataInputStream(new java.io.BufferedInputStream(ssl.getInputStream()));
            out = ssl.getOutputStream();
            m = read();
            Log.i("AgentAdb", "tls handshake cmd=0x" + Integer.toHexString(m.cmd)
                    + " arg0=" + m.arg0 + " len=" + m.payload.length);
        }

        boolean sentSignature = false;
        while (m.cmd != A_CNXN) {
            if (m.cmd == A_AUTH && m.arg0 == AUTH_TOKEN) {
                if (!sentSignature) {
                    send(A_AUTH, AUTH_SIGNATURE, 0, sign(privateKeyBase64, m.payload));
                    sentSignature = true;
                } else {
                    send(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload(publicKeyBase64));
                }
                // After the signature adbd either asks again (the key is unknown,
                // so send it and let the phone show its prompt) or says nothing
                // while the user decides on the prompt it is already showing. Do
                // not send the key unprompted: a second auth request while a
                // prompt is pending is skipped, and the answered prompt then no
                // longer belongs to this connection.
                m = read();
                continue;
            }
            throw new IOException("unexpected handshake message " + m.cmd);
        }

        // The shell stream is idle whenever nothing touches the digitizer, so the
        // read timeout only makes sense while handshaking.
        try {
            if (tlsSocket != null) {
                tlsSocket.setSoTimeout(0);
            }
            socket.setSoTimeout(0);
        } catch (IOException ignored) {
        }
    }

    /**
     * True when the port speaks plaintext adb: it either connects straight away
     * (no key checks) or asks for a key, which the client can sign with.
     */
    static boolean isAdbPort(String host, int port, int timeoutMs) {
        Socket probe = new Socket();
        try {
            probe.connect(new InetSocketAddress(host, port), timeoutMs);
            probe.setSoTimeout(timeoutMs);
            probe.getOutputStream().write(
                    packet(A_CNXN, A_VERSION, MAX_DATA, "host::agentphone\0".getBytes("UTF-8")));
            probe.getOutputStream().flush();
            byte[] head = new byte[24];
            InputStream stream = probe.getInputStream();
            int got = 0;
            while (got < 24) {
                int read = stream.read(head, got, 24 - got);
                if (read < 0) {
                    return false;
                }
                got += read;
            }
            int cmd = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt();
            return cmd == A_CNXN || cmd == A_AUTH;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                probe.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** True when the port answers a fresh connection with STLS (TLS-capable adbd). */
    static boolean isTlsPort(String host, int port, int timeoutMs) {
        Socket probe = new Socket();
        try {
            probe.connect(new InetSocketAddress(host, port), timeoutMs);
            probe.setSoTimeout(timeoutMs);
            probe.getOutputStream().write(
                    packet(A_CNXN, A_VERSION, MAX_DATA, "host::agentphone\0".getBytes("UTF-8")));
            probe.getOutputStream().flush();
            byte[] head = new byte[24];
            InputStream stream = probe.getInputStream();
            int got = 0;
            while (got < 24) {
                int read = stream.read(head, got, 24 - got);
                if (read < 0) {
                    return false;
                }
                got += read;
            }
            return ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt() == A_STLS;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                probe.close();
            } catch (IOException ignored) {
            }
        }
    }

    boolean isConnected() {
        return !socket.isClosed() && socket.isConnected();
    }

    void close() {
        if (tlsSocket != null) {
            try {
                tlsSocket.close();
            } catch (IOException ignored) {
            }
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /** Runs a shell command and returns a blocking stream of its stdout. */
    ShellStream shell(String command) throws IOException {
        final int localId = nextId++;
        send(A_OPEN, localId, 0, ("shell:" + command + "\0").getBytes("UTF-8"));
        Msg ok = read();
        if (ok.cmd != A_OKAY) {
            throw new IOException("open rejected: " + ok.cmd);
        }
        final int remoteId = ok.arg0;

        java.io.PipedOutputStream sink = new java.io.PipedOutputStream();
        final java.io.PipedInputStream source = new java.io.PipedInputStream(sink, MAX_DATA);
        final ShellStream stream = new ShellStream(source);

        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (true) {
                        Msg m = read();
                        if (m.cmd == A_WRTE) {
                            sink.write(m.payload);
                            sink.flush();
                            send(A_OKAY, localId, remoteId, new byte[0]);
                        } else if (m.cmd == A_CLSE) {
                            break;
                        }
                    }
                } catch (IOException ignored) {
                } finally {
                    try {
                        sink.close();
                    } catch (IOException ignored) {
                    }
                    stream.markClosed();
                }
            }
        }, "adb-stream");
        reader.setDaemon(true);
        reader.start();
        return stream;
    }

    /** Read-only view of a shell stream. */
    static class ShellStream extends InputStream {
        private final InputStream source;
        private volatile boolean closed;

        ShellStream(InputStream source) {
            this.source = source;
        }

        void markClosed() {
            closed = true;
        }

        boolean isClosed() {
            return closed && availableSafe() == 0;
        }

        private int availableSafe() {
            try {
                return source.available();
            } catch (IOException e) {
                return 0;
            }
        }

        @Override
        public int read() throws IOException {
            return source.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return source.read(b, off, len);
        }

        @Override
        public void close() throws IOException {
            source.close();
        }
    }

    /** adbd expects "<base64 key> <user>@<host>" as the public key payload. */
    private static byte[] publicKeyPayload(String publicKeyBase64) {
        byte[] key = (publicKeyBase64 + " agentphone@phone").getBytes(java.nio.charset.Charset.forName("UTF-8"));
        return Arrays.copyOf(key, key.length + 1);
    }

    /**
     * Signs the 20-byte auth token the way adb does: the token is treated as an
     * already computed SHA-1 digest, so it is placed in the PKCS#1 block behind
     * the SHA-1 DigestInfo header and encrypted, without hashing it again.
     * "SHA1withRSA" would hash the token again and adbd rejects that signature.
     */
    private static byte[] sign(String keyBase64, byte[] token) throws Exception {
        RSAPrivateKey key = (RSAPrivateKey) keyFromBase64(keyBase64);
        final byte[] digestInfo = {
                0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
                0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};
        int size = (key.getModulus().bitLength() + 7) / 8;
        int padding = size - 3 - digestInfo.length - token.length;
        byte[] block = new byte[size];
        block[0] = 0x00;
        block[1] = 0x01;
        for (int i = 0; i < padding; i++) {
            block[2 + i] = (byte) 0xff;
        }
        block[2 + padding] = 0x00;
        System.arraycopy(digestInfo, 0, block, 3 + padding, digestInfo.length);
        System.arraycopy(token, 0, block, 3 + padding + digestInfo.length, token.length);
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("RSA/ECB/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key);
        return cipher.doFinal(block);
    }

    /** The key fingerprint Android shows in its authorisation dialog. */
    static String fingerprint(String publicKeyBase64) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("MD5")
                    .digest(Base64.getDecoder().decode(publicKeyBase64));
            StringBuilder out = new StringBuilder();
            for (byte b : digest) {
                if (out.length() > 0) {
                    out.append(':');
                }
                out.append(String.format("%02X", b));
            }
            return out.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }

    /** Generates a 2048-bit key pair and returns {privatePkcs8Base64, adbPublicBase64}. */
    static String[] generateKey() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048, new SecureRandom());
        KeyPair pair = gen.generateKeyPair();
        String priv = Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded());
        String pub = encodeAdbPublicKey((RSAPublicKey) pair.getPublic());
        return new String[]{priv, pub};
    }

    private static java.security.PrivateKey keyFromBase64(String keyBase64) throws Exception {
        byte[] der = Base64.getDecoder().decode(keyBase64);
        java.security.KeyFactory factory = java.security.KeyFactory.getInstance("RSA");
        java.security.spec.PKCS8EncodedKeySpec spec =
                new java.security.spec.PKCS8EncodedKeySpec(der);
        return factory.generatePrivate(spec);
    }

    /**
     * adb's public key blob: uint32 words, uint32 n0inv, modulus (LE),
     * rr (LE words), uint32 exponent, base64 encoded.
     */
    private static String encodeAdbPublicKey(RSAPublicKey key) {
        BigInteger n = key.getModulus();
        BigInteger e = key.getPublicExponent();
        int words = (n.bitLength() + 31) / 32;
        while (words < 64) {
            words = 64;
        }
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0 = n.mod(r32);
        BigInteger n0inv = r32.subtract(n0.modInverse(r32)).mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(2 * words * 32).mod(n);

        ByteBuffer buf = ByteBuffer.allocate(8 + words * 4 + words * 4 + 4);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(words);
        buf.putInt(n0inv.intValue());
        buf.put(toLittleEndian(n, words * 4));
        buf.put(toLittleEndian(rr, words * 4));
        buf.putInt(e.intValue());
        return Base64.getEncoder().encodeToString(buf.array());
    }

    private static byte[] toLittleEndian(BigInteger value, int size) {
        byte[] big = value.toByteArray();
        byte[] reversed = new byte[size];
        for (int i = 0; i < big.length && i < size; i++) {
            reversed[i] = big[big.length - 1 - i];
        }
        return reversed;
    }

    private static int checksum(byte[] data) {
        int sum = 0;
        for (byte b : data) {
            sum += b & 0xFF;
        }
        return sum;
    }

    private void send(int cmd, int arg0, int arg1, byte[] payload) throws IOException {
        byte[] data = packet(cmd, arg0, arg1, payload);
        synchronized (out) {
            out.write(data);
            out.flush();
        }
    }

    private static byte[] packet(int cmd, int arg0, int arg1, byte[] payload) {
        ByteBuffer buf = ByteBuffer.allocate(24 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(cmd);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(payload.length);
        buf.putInt(checksum(payload));
        buf.putInt(cmd ^ 0xFFFFFFFF);
        buf.put(payload);
        return buf.array();
    }

    private Msg read() throws IOException {
        byte[] head = new byte[24];
        in.readFully(head);
        ByteBuffer h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = h.getInt();
        int arg0 = h.getInt();
        int arg1 = h.getInt();
        int len = h.getInt();
        h.getInt();
        h.getInt();
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw new IOException("bad payload length " + len);
        }
        byte[] payload = new byte[len];
        in.readFully(payload);
        return new Msg(cmd, arg0, arg1, payload);
    }

    private static class Msg {
        final int cmd;
        final int arg0;
        final int arg1;
        final byte[] payload;

        Msg(int cmd, int arg0, int arg1, byte[] payload) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload;
        }
    }
}
