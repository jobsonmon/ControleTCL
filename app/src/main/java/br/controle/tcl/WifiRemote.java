package br.controle.tcl;

import android.content.SharedPreferences;
import android.security.keystore.*;
import android.util.Base64;
import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.*;
import java.security.interfaces.RSAPublicKey;
import javax.net.ssl.*;

/** Protocolo Android TV Remote v2, usado pelo Google TV. */
class WifiRemote {
    private static final String ALIAS = "controle";
    private SSLSocket pairing;

    private static SSLSocket open(String host, int port) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(ALIAS)) {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore");
            g.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048)
                .setDigests("NONE", "SHA-1", "SHA-256", "SHA-384", "SHA-512")
                .setSignaturePaddings("PKCS1", "PSS")
                .setEncryptionPaddings("NoPadding", "PKCS1Padding")
                .setRandomizedEncryptionRequired(false).build());
            g.generateKeyPair();
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, null);
        // Certificado da TV é autoassinado: conferido pelo código e depois fixado.
        TrustManager tm = new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {}
            public void checkServerTrusted(X509Certificate[] c, String a) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), new TrustManager[]{tm}, null);
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket();
        s.connect(new InetSocketAddress(host, port), 4000);
        s.setSoTimeout(8000);
        s.startHandshake();
        return s;
    }

    // Codificação protobuf mínima
    private static void varint(ByteArrayOutputStream o, int v) {
        while (v > 127) { o.write((v & 127) | 128); v >>>= 7; }
        o.write(v);
    }
    private static byte[] num(int field, int v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        varint(o, field << 3); varint(o, v);
        return o.toByteArray();
    }
    private static byte[] msg(int field, byte[]... parts) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(), o = new ByteArrayOutputStream();
        for (byte[] p : parts) body.write(p);
        varint(o, (field << 3) | 2); varint(o, body.size()); body.writeTo(o);
        return o.toByteArray();
    }
    private static byte[] text(int field, String s) throws IOException {
        return msg(field, s.getBytes(StandardCharsets.UTF_8));
    }
    private static void send(SSLSocket s, byte[]... parts) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(), o = new ByteArrayOutputStream();
        for (byte[] p : parts) body.write(p);
        varint(o, body.size()); body.writeTo(o);
        s.getOutputStream().write(o.toByteArray());
        s.getOutputStream().flush();
    }
    private static int readVarint(InputStream in) throws IOException {
        int v = 0, shift = 0, b;
        do {
            b = in.read();
            if (b < 0) throw new EOFException("A TV fechou a conexão. Pareie novamente.");
            v |= (b & 127) << shift; shift += 7;
        } while (b > 127);
        return v;
    }
    private static byte[] read(SSLSocket s) throws IOException {
        InputStream in = s.getInputStream();
        byte[] b = new byte[readVarint(in)];
        new DataInputStream(in).readFully(b);
        return b;
    }
    private static void expectOk(SSLSocket s) throws IOException {
        ByteArrayInputStream in = new ByteArrayInputStream(read(s));
        while (in.available() > 0) {
            int tag = readVarint(in), v = readVarint(in);
            if (tag == 16 && v == 200) return;       // campo status
            if ((tag & 7) == 2) in.skip(v);
        }
        throw new IOException("A TV recusou o pareamento");
    }

    /** Passo 1: a TV passa a mostrar um código de 6 caracteres. */
    void startPairing(String host) throws Exception {
        pairing = open(host, 6467);
        byte[] ver = num(1, 2), ok = num(2, 200), hex = msg(1, num(1, 3), num(2, 6));
        send(pairing, ver, ok, msg(10, text(1, "atvremote"), text(2, "Controle TCL")));
        expectOk(pairing);
        send(pairing, ver, ok, msg(20, hex, num(3, 1)));
        expectOk(pairing);
        send(pairing, ver, ok, msg(30, hex, num(2, 1)));
        expectOk(pairing);
    }

    private static void hash(MessageDigest d, BigInteger n) {
        byte[] b = n.toByteArray();
        int skip = b[0] == 0 ? 1 : 0;
        d.update(b, skip, b.length - skip);
    }

    /** Passo 2: confirma o código exibido na TV. */
    void finishPairing(String code, SharedPreferences prefs) throws Exception {
        if (pairing == null || !code.matches("[0-9a-fA-F]{6}")) throw new IOException("Inicie o pareamento e digite os 6 caracteres");
        X509Certificate server = (X509Certificate) pairing.getSession().getPeerCertificates()[0];
        RSAPublicKey mine = (RSAPublicKey) ((X509Certificate) pairing.getSession().getLocalCertificates()[0]).getPublicKey();
        RSAPublicKey tv = (RSAPublicKey) server.getPublicKey();
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        hash(d, mine.getModulus()); hash(d, mine.getPublicExponent());
        hash(d, tv.getModulus()); hash(d, tv.getPublicExponent());
        for (int i = 2; i < 6; i += 2) d.update((byte) Integer.parseInt(code.substring(i, i + 2), 16));
        byte[] secret = d.digest();
        if ((secret[0] & 255) != Integer.parseInt(code.substring(0, 2), 16)) throw new IOException("Código incorreto");
        send(pairing, num(1, 2), num(2, 200), msg(40, msg(1, secret)));
        expectOk(pairing);
        prefs.edit().putString("cert", Base64.encodeToString(server.getEncoded(), Base64.NO_WRAP)).apply();
        pairing.close();
    }

    /** Envia a tecla POWER (26), que alterna entre ligar e desligar. */
    void power(String host, SharedPreferences prefs) throws Exception {
        try (SSLSocket s = open(host, 6466)) {
            String cert = Base64.encodeToString(s.getSession().getPeerCertificates()[0].getEncoded(), Base64.NO_WRAP);
            if (!cert.equals(prefs.getString("cert", ""))) throw new IOException("TV não pareada");
            while (true) {
                byte[] m = read(s);
                ByteArrayInputStream in = new ByteArrayInputStream(m);
                int tag = readVarint(in);
                int field = tag >>> 3;
                if (field == 1) {
                    send(s, msg(1, num(1, 622), msg(2, num(3, 1), text(4, "1"), text(5, "atvremote"), text(6, "1.0.0"))));
                } else if (field == 2) {
                    send(s, msg(2, num(1, 622)));
                } else if (field == 8) {
                    readVarint(in);
                    int id = 0;
                    if (in.available() > 0 && readVarint(in) == 8) id = readVarint(in);
                    send(s, msg(9, num(1, id)));
                } else if (field == 40) {
                    send(s, msg(10, num(1, 26), num(2, 3)));
                    Thread.sleep(500);
                    return;
                }
            }
        }
    }

    static void wake(String mac) throws Exception {
        String[] p = mac.trim().split("[:-]");
        if (p.length != 6) throw new IOException("MAC inválido");
        byte[] data = new byte[102];
        for (int i = 0; i < 102; i++) data[i] = i < 6 ? (byte) 255 : (byte) Integer.parseInt(p[i % 6], 16);
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            s.send(new DatagramPacket(data, 102, InetAddress.getByName("255.255.255.255"), 9));
        }
    }
}
