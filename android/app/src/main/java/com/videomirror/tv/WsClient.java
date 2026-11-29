package com.videomirror.tv;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal RFC 6455 WebSocket client (client frames are masked, as required).
 * Used by the phone app to pair with the TV and stream binary camera/audio
 * frames. Pure Java so it can be exercised on the JVM.
 *
 * Usage: run connect() + readLoop() on a background thread; send from any thread.
 */
public class WsClient {

    public interface Listener {
        void onOpen();
        void onText(String msg);
        void onBinary(byte[] data);
        void onClosed();
    }

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final long MAX_FRAME_BYTES = 8L * 1024 * 1024;

    private final String host;
    private final int port;
    private final String path;
    private final Listener listener;
    private final SecureRandom random = new SecureRandom();

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean open;
    private volatile boolean closed;

    public WsClient(String host, int port, String path, Listener listener) {
        this.host = host;
        this.port = port;
        this.path = path;
        this.listener = listener;
    }

    public boolean isOpen() {
        return open && !closed;
    }

    /** Blocking: TCP connect + HTTP upgrade handshake. Call from a background thread. */
    public void connect() throws IOException {
        socket = new Socket(host, port);
        socket.setTcpNoDelay(true);
        in = socket.getInputStream();
        out = socket.getOutputStream();
        byte[] keyBytes = new byte[16];
        random.nextBytes(keyBytes);
        String key = base64(keyBytes);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        String statusLine = readLine(in);
        if (statusLine == null || !statusLine.contains("101")) {
            throw new IOException("websocket upgrade rejected: " + statusLine);
        }
        Map<String, String> hdrs = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int c = line.indexOf(':');
            if (c > 0) hdrs.put(line.substring(0, c).trim().toLowerCase(), line.substring(c + 1).trim());
        }
        String expected = base64(sha1((key + WS_GUID).getBytes(StandardCharsets.ISO_8859_1)));
        if (!expected.equals(hdrs.get("sec-websocket-accept"))) {
            throw new IOException("bad Sec-WebSocket-Accept");
        }
        open = true;
        listener.onOpen();
    }

    /** Blocking read loop; call after connect() from the same background thread. */
    public void readLoop() {
        try {
            ByteArrayOutputStream frag = null;
            int fragOp = -1;
            while (!closed) {
                int b0 = in.read();
                if (b0 == -1) break;
                int b1 = in.read();
                if (b1 == -1) break;
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0f;
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = ((long) readByte() << 8) | readByte();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
                }
                if (len > MAX_FRAME_BYTES) break;
                byte[] payload = new byte[(int) len];
                int off = 0;
                while (off < len) {
                    int n = in.read(payload, off, (int) len - off);
                    if (n == -1) throw new EOFException();
                    off += n;
                }
                if (op == 8) { close(); break; }
                if (op == 9) { sendFrame(0xA, payload); continue; }
                if (op == 10) continue;
                if (op == 0 || op == 1 || op == 2) {
                    if (op != 0) { frag = new ByteArrayOutputStream(); fragOp = op; }
                    if (frag != null) frag.write(payload);
                    if (fin && frag != null) {
                        byte[] full = frag.toByteArray();
                        int op0 = fragOp;
                        frag = null;
                        if (op0 == 1) listener.onText(new String(full, StandardCharsets.UTF_8));
                        else listener.onBinary(full);
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            dead();
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b == -1) throw new EOFException();
        return b & 0xff;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                int len = sb.length();
                if (len > 0 && sb.charAt(len - 1) == '\r') sb.setLength(len - 1);
                return sb.toString();
            }
            sb.append((char) b);
            if (sb.length() > 8192) return null;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private synchronized void sendFrame(int op, byte[] payload) {
        if (!open || closed) return;
        try {
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            h.write(0x80 | op);
            int len = payload.length;
            if (len < 126) {
                h.write(0x80 | len); // client frames must be masked
            } else if (len < 65536) {
                h.write(0x80 | 126);
                h.write((len >> 8) & 0xff);
                h.write(len & 0xff);
            } else {
                h.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) h.write((int) ((long) len >> (8 * i)) & 0xff);
            }
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            h.write(mask);
            out.write(h.toByteArray());
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            out.write(masked);
            out.flush();
        } catch (IOException e) {
            dead();
        }
    }

    public void sendText(String s) {
        sendFrame(0x1, s.getBytes(StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] b) {
        sendFrame(0x2, b);
    }

    public void close() {
        if (closed) return;
        sendFrame(0x8, new byte[0]);
        dead();
    }

    private void dead() {
        if (closed) return;
        closed = true;
        open = false;
        listener.onClosed();
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
    }

    private static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private static String base64(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xff;
            int b1 = i + 1 < data.length ? data[i + 1] & 0xff : 0;
            int b2 = i + 2 < data.length ? data[i + 2] & 0xff : 0;
            sb.append(B64[b0 >> 2]);
            sb.append(B64[((b0 & 3) << 4) | (b1 >> 4)]);
            sb.append(i + 1 < data.length ? B64[((b1 & 15) << 2) | (b2 >> 6)] : '=');
            sb.append(i + 2 < data.length ? B64[b2 & 63] : '=');
        }
        return sb.toString();
    }

    /** Build a media frame: [type][8-byte BE timestamp ms][payload]. */
    public static byte[] mediaFrame(int type, long tsMs, byte[] payload) {
        byte[] frame = new byte[9 + payload.length];
        frame[0] = (byte) type;
        for (int i = 0; i < 8; i++) {
            frame[1 + i] = (byte) ((tsMs >> (8 * (7 - i))) & 0xff);
        }
        System.arraycopy(payload, 0, frame, 9, payload.length);
        return frame;
    }

    /** Parse "host" or "host:port" into [host, port] with defaultPort when absent. */
    public static String[] splitAddress(String addr, int defaultPort) {
        String a = addr.trim();
        int c = a.lastIndexOf(':');
        if (c > 0 && a.indexOf(']') < 0) {
            try {
                return new String[]{a.substring(0, c), String.valueOf(Integer.parseInt(a.substring(c + 1).trim()))};
            } catch (NumberFormatException ignored) { }
        }
        return new String[]{a, String.valueOf(defaultPort)};
    }
}
