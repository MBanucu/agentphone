package dev.agentphone;

import android.util.Log;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.net.Socket;
import java.security.KeyFactory;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * Upgrades a plain socket to the TLS 1.3 transport used by adbd's wireless
 * debugging port. adbd accepts the client if the certificate carries a public
 * key that was paired before, so the certificate is self-signed with the app's
 * own adb key.
 */
class AdbTls {
    private static final String TAG = "AgentAdb";

    static SSLSocket wrap(Socket raw, String host, int port, String privateKeyBase64)
            throws Exception {
        PrivateKey key = keyFromBase64(privateKeyBase64);
        if (!(key instanceof RSAPrivateCrtKey)) {
            throw new IllegalArgumentException("not an RSA key");
        }
        byte[] cert = selfSignedCert((RSAPrivateCrtKey) key);
        java.security.cert.X509Certificate x509 = (java.security.cert.X509Certificate)
                CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(cert));

        KeyManager km = new FixedKeyManager(key, x509);
        SSLContext context = createContext();
        context.init(new javax.net.ssl.KeyManager[]{km},
                new TrustManager[]{TRUST_ALL}, null);

        SSLSocket ssl = (SSLSocket) context.getSocketFactory()
                .createSocket(raw, host, port, true);
        ssl.setUseClientMode(true);
        try {
            ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
        } catch (IllegalArgumentException ignored) {
            // Older stacks: the default protocol list is accepted by adbd.
        }
        ssl.startHandshake();
        Log.i(TAG, "tls established " + ssl.getSession().getProtocol()
                + " " + ssl.getSession().getCipherSuite());
        return ssl;
    }

    private static SSLContext createContext() throws Exception {
        try {
            return SSLContext.getInstance("TLSv1.3");
        } catch (Exception e) {
            return SSLContext.getInstance("TLS");
        }
    }

    /** Always hands out the app certificate, ignoring the CA list adbd sends. */
    private static class FixedKeyManager extends X509ExtendedKeyManager {
        private static final String ALIAS = "agentphone-adb";
        private final PrivateKey key;
        private final java.security.cert.X509Certificate cert;

        FixedKeyManager(PrivateKey key, java.security.cert.X509Certificate cert) {
            this.key = key;
            this.cert = cert;
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return new String[]{ALIAS};
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            return ALIAS;
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return null;
        }

        @Override
        public java.security.cert.X509Certificate[] getCertificateChain(String alias) {
            return new java.security.cert.X509Certificate[]{cert};
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return key;
        }

        @Override
        public String chooseEngineClientAlias(String[] keyType, Principal[] issuers,
                javax.net.ssl.SSLEngine engine) {
            return ALIAS;
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers,
                javax.net.ssl.SSLEngine engine) {
            return null;
        }
    }

    private static final TrustManager TRUST_ALL = new X509TrustManager() {
        @Override
        public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {
        }

        @Override
        public java.security.cert.X509Certificate[] getAcceptedIssuers() {
            return new java.security.cert.X509Certificate[0];
        }
    };

    private static PrivateKey keyFromBase64(String keyBase64) throws Exception {
        byte[] der = Base64.getDecoder().decode(keyBase64);
        return KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    /** Minimal X.509 v3 certificate: self-signed, CN=adb, SHA256withRSA. */
    private static byte[] selfSignedCert(RSAPrivateCrtKey key) throws Exception {
        byte[] algSha256 = seq(oid("1.2.840.113549.1.1.11"), nul());
        byte[] algRsa = seq(oid("1.2.840.113549.1.1.1"), nul());
        byte[] name = seq(set(seq(oid("2.5.4.3"), utf8("adb"))));
        byte[] validity = seq(utc("200101000000Z"), utc("400101000000Z"));
        byte[] spki = seq(algRsa,
                bitString(seq(integer(key.getModulus()), integer(key.getPublicExponent()))));
        byte[] tbs = seq(
                context(0, integer(BigInteger.valueOf(2))),
                integer(BigInteger.valueOf(1)),
                algSha256,
                name,
                validity,
                name,
                spki);

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(key);
        signer.update(tbs);
        byte[] signature = signer.sign();

        return seq(tbs, algSha256, bitString(signature));
    }

    private static byte[] context(int tag, byte[] content) {
        return tlv(0xA0 | tag, content);
    }

    private static byte[] integer(BigInteger value) {
        byte[] body = value.toByteArray();
        return tlv(0x02, body);
    }

    private static byte[] oid(String dotted) {
        String[] parts = dotted.split("\\.");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(Integer.parseInt(parts[0]) * 40 + Integer.parseInt(parts[1]));
        for (int i = 2; i < parts.length; i++) {
            int value = Integer.parseInt(parts[i]);
            if (value < 128) {
                out.write(value);
            } else {
                byte[] buf = new byte[5];
                int pos = 5;
                while (value > 0) {
                    buf[--pos] = (byte) ((value & 0x7F) | 0x80);
                    value >>= 7;
                }
                buf[4] &= 0x7F;
                out.write(buf, pos, 5 - pos);
            }
        }
        return tlv(0x06, out.toByteArray());
    }

    private static byte[] nul() {
        return tlv(0x05, new byte[0]);
    }

    private static byte[] utf8(String value) {
        try {
            return tlv(0x0C, value.getBytes("UTF-8"));
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] utc(String value) {
        return tlv(0x17, value.getBytes());
    }

    private static byte[] bitString(byte[] content) {
        byte[] body = new byte[content.length + 1];
        System.arraycopy(content, 0, body, 1, content.length);
        return tlv(0x03, body);
    }

    private static byte[] seq(byte[]... parts) {
        return tlv(0x30, concat(parts));
    }

    private static byte[] set(byte[]... parts) {
        return tlv(0x31, concat(parts));
    }

    private static byte[] concat(byte[][] parts) {
        int size = 0;
        for (byte[] part : parts) {
            size += part.length;
        }
        byte[] out = new byte[size];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    private static byte[] tlv(int tag, byte[] body) {
        byte[] length;
        if (body.length < 0x80) {
            length = new byte[]{(byte) body.length};
        } else if (body.length < 0x100) {
            length = new byte[]{(byte) 0x81, (byte) body.length};
        } else {
            length = new byte[]{(byte) 0x82, (byte) (body.length >> 8), (byte) body.length};
        }
        byte[] out = new byte[1 + length.length + body.length];
        out[0] = (byte) tag;
        System.arraycopy(length, 0, out, 1, length.length);
        System.arraycopy(body, 0, out, 1 + length.length, body.length);
        return out;
    }
}
