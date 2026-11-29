package com.videomirror.tv;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Self-contained VideoMirror server inside the Fire TV app (port of server.js + lib/wsmini.js).
 *
 * - HTTP: serves the bundled web app (assets/web) so the TV WebView loads http://127.0.0.1:&lt;port&gt;/
 * - WebSocket: room pairing (4-letter code) + media relay, any path:
 *     client->server text: {t:'hello',role:'display'} | {t:'hello',role:'remote',room:'XXXX'}
 *                          {t:'meta',w,h,fps,ar} {t:'cam',on:bool} {t:'bye'}
 *     client->server binary (remote only): [1|2][8-byte BE ts ms][JPEG | PCM s16le mono],
 *                          relayed verbatim to the display
 *     server->client text: {t:'welcome',role,room} | {t:'err',msg} | {t:'peer',n} | relayed meta/cam
 * - UDP discovery responder: answers VIDEOMIRROR_DISCOVER 1 on UDP 8772 with
 *   "VIDEOMIRROR 1 &lt;ip&gt; &lt;port&gt; &lt;name&gt;" (room code never broadcast)
 *
 * Pure Java (no android.* imports) so it can be unit-tested on the JVM via main().
 */
public class MiniServer {

    public interface AssetSource {
        /** @param path URL path starting with '/', e.g. "/index.html" */
        byte[] read(String path) throws IOException;
    }

    /** AssetSource backed by a directory on disk; used by main() for JVM testing. */
    public static class FileAssetSource implements AssetSource {
        private final File root;

        public FileAssetSource(File root) {
            this.root = root.getAbsoluteFile();
        }

        @Override
        public byte[] read(String path) throws IOException {
            String p = path.startsWith("/") ? path.substring(1) : path;
            File f = new File(root, p).getCanonicalFile();
            if (!f.getPath().startsWith(root.getPath())) throw new IOException("forbidden");
            if (!f.isFile()) throw new IOException("not found");
            try (InputStream in = new FileInputStream(f)) {
                return readAll(in);
            }
        }
    }

    public static final int DEFAULT_HTTP_PORT = 8080;
    public static final int DISCOVERY_UDP_PORT = 8772;
    public static final String DISCOVER_REQUEST = "VIDEOMIRROR_DISCOVER 1";
    public static final String DISCOVER_REPLY_PREFIX = "VIDEOMIRROR 1 ";

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final long MAX_BODY_BYTES = 8L * 1024 * 1024;

    private static final Map<String, String> MIME = new LinkedHashMap<>();
    static {
        MIME.put(".html", "text/html; charset=utf-8");
        MIME.put(".js", "text/javascript; charset=utf-8");
        MIME.put(".css", "text/css; charset=utf-8");
        MIME.put(".json", "application/json; charset=utf-8");
        MIME.put(".webmanifest", "application/manifest+json; charset=utf-8");
        MIME.put(".png", "image/png");
        MIME.put(".svg", "image/svg+xml");
        MIME.put(".ico", "image/x-icon");
    }

    private final AssetSource assets;
    private final String tvName;
    private final String roomCode;
    private ServerSocket serverSocket;
    private DatagramSocket udpSocket;
    private volatile boolean running;
    private int httpPort = -1;
    private WSConn display;
    private WSConn remote;

    public MiniServer(AssetSource assets) {
        this(assets, "VideoMirror TV");
    }

    public MiniServer(AssetSource assets, String tvName) {
        this.assets = assets;
        this.tvName = tvName;
        this.roomCode = newRoomCode();
    }

    public int getPort() {
        return httpPort;
    }

    public String getRoomCode() {
        return roomCode;
    }

    private static String newRoomCode() {
        StringBuilder sb = new StringBuilder(4);
        for (int i = 0; i < 4; i++) {
            sb.append(ALPHABET.charAt(ThreadLocalRandom.current().nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    public synchronized int start(int preferredPort) throws IOException {
        if (running) {
            return httpPort;
        }
        serverSocket = new ServerSocket(preferredPort);
        httpPort = serverSocket.getLocalPort();
        running = true;
        startDiscovery();
        Thread accept = new Thread(this::acceptLoop, "vm-accept");
        accept.setDaemon(true);
        accept.start();
        return httpPort;
    }

    public synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) { }
        try {
            if (udpSocket != null) udpSocket.close();
        } catch (Exception ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                s.setTcpNoDelay(true);
                Thread t = new Thread(() -> handle(s), "vm-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) {
                    // transient; keep accepting
                }
            }
        }
    }

    private void startDiscovery() {
        try {
            udpSocket = new DatagramSocket(DISCOVERY_UDP_PORT);
            udpSocket.setBroadcast(true);
        } catch (SocketException e) {
            udpSocket = null; // discovery is best-effort
            return;
        }
        Thread t = new Thread(() -> {
            byte[] buf = new byte[256];
            while (running) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    udpSocket.receive(p);
                    String line = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                    if (!line.equals(DISCOVER_REQUEST)) continue;
                    String ip = localIpv4();
                    if (ip == null) ip = p.getAddress().getHostAddress();
                    String reply = DISCOVER_REPLY_PREFIX + ip + " " + httpPort + " " + tvName;
                    byte[] rb = reply.getBytes(StandardCharsets.UTF_8);
                    udpSocket.send(new DatagramPacket(rb, rb.length, p.getAddress(), p.getPort()));
                } catch (IOException e) {
                    if (running) { /* keep going */ }
                }
            }
        }, "vm-discovery");
        t.setDaemon(true);
        t.start();
    }

    public static String localIpv4() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    // ---------------- HTTP / WebSocket connection handling ----------------

    private void handle(Socket s) {
        try {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            String headers = readHeaders(in);
            if (headers == null) {
                s.close();
                return;
            }
            String requestLine = headers.split("\r\n", 2)[0];
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                s.close();
                return;
            }
            String method = parts[0];
            String target = parts[1];
            Map<String, String> hdrs = parseHeaders(headers);
            String upgrade = hdrs.getOrDefault("upgrade", "").toLowerCase(Locale.ROOT);
            String connection = hdrs.getOrDefault("connection", "").toLowerCase(Locale.ROOT);
            if ("websocket".equals(upgrade) && connection.contains("upgrade")
                    && hdrs.containsKey("sec-websocket-key")) {
                wsHandshake(s, in, out, hdrs);
                return;
            }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                writeSimple(out, 405, "method not allowed");
                s.close();
                return;
            }
            serveHttp(out, target);
            s.close();
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        int matched = 0;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') matched++;
            else matched = (b == '\r') ? 1 : 0;
            if (matched == 4) break;
            if (buf.size() > MAX_HEADER_BYTES) return null;
        }
        if (buf.size() == 0) return null;
        return buf.toString("ISO-8859-1");
    }

    private static Map<String, String> parseHeaders(String headers) {
        Map<String, String> map = new LinkedHashMap<>();
        String[] lines = headers.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) {
                map.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT),
                        lines[i].substring(c + 1).trim());
            }
        }
        return map;
    }

    private void serveHttp(OutputStream out, String target) throws IOException {
        String path = target;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String decoded;
        try {
            decoded = java.net.URLDecoder.decode(path, StandardCharsets.UTF_8.name());
        } catch (IllegalArgumentException e) {
            writeSimple(out, 400, "bad request");
            return;
        }
        if ("/healthz".equals(decoded)) {
            writeSimple(out, 200, "ok");
            return;
        }
        if ("/".equals(decoded)) decoded = "/index.html";
        else if ("/remote".equals(decoded)) decoded = "/remote.html";
        else if (!decoded.contains(".")) decoded += ".html";
        // traversal block: normalize and require the path to stay under "/"
        String norm = decoded.replace('\\', '/');
        List<String> segs = new ArrayList<>();
        for (String seg : norm.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (!segs.isEmpty()) segs.remove(segs.size() - 1);
            } else {
                segs.add(seg);
            }
        }
        String rel = "/" + String.join("/", segs);
        byte[] body;
        try {
            body = assets.read(rel);
        } catch (IOException e) {
            writeSimple(out, 404, "not found");
            return;
        }
        String ext = rel.substring(rel.lastIndexOf('.')).toLowerCase(Locale.ROOT);
        String type = MIME.getOrDefault(ext, "application/octet-stream");
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 200 OK\r\n");
        sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static void writeSimple(OutputStream out, int code, String msg) throws IOException {
        byte[] body = msg.getBytes(StandardCharsets.UTF_8);
        String reason = code == 200 ? "OK" : code == 400 ? "Bad Request" : code == 403 ? "Forbidden"
                : code == 404 ? "Not Found" : code == 405 ? "Method Not Allowed" : "Error";
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: text/plain; charset=utf-8\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    // ---------------- WebSocket ----------------

    private void wsHandshake(Socket s, InputStream in, OutputStream out, Map<String, String> hdrs)
            throws IOException {
        String key = hdrs.get("sec-websocket-key");
        String accept = base64(sha1((key + WS_GUID).getBytes(StandardCharsets.ISO_8859_1)));
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        WSConn conn = new WSConn(s, in, out);
        conn.readLoop();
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

    private class WSConn {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        volatile boolean closed;
        String role; // null until hello

        WSConn(Socket socket, InputStream in, OutputStream out) {
            this.socket = socket;
            this.in = in;
            this.out = out;
        }

        synchronized void sendFrame(int op, byte[] payload) {
            if (closed) return;
            try {
                ByteArrayOutputStream h = new ByteArrayOutputStream();
                h.write(0x80 | op);
                int len = payload.length;
                if (len < 126) {
                    h.write(len);
                } else if (len < 65536) {
                    h.write(126);
                    h.write((len >> 8) & 0xff);
                    h.write(len & 0xff);
                } else {
                    h.write(127);
                    for (int i = 7; i >= 0; i--) h.write((int) ((long) len >> (8 * i)) & 0xff);
                }
                out.write(h.toByteArray());
                out.write(payload);
                out.flush();
            } catch (IOException e) {
                dead();
            }
        }

        void sendText(String s) {
            sendFrame(0x1, s.getBytes(StandardCharsets.UTF_8));
        }

        void sendBinary(byte[] b) {
            sendFrame(0x2, b);
        }

        void close() {
            if (closed) return;
            sendFrame(0x8, new byte[0]);
            dead();
        }

        void dead() {
            if (closed) return;
            closed = true;
            onClosed(this);
            try { socket.close(); } catch (IOException ignored) { }
        }

        void readLoop() {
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
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7f;
                    if (len == 126) {
                        len = ((long) readByte() << 8) | readByte();
                    } else if (len == 127) {
                        len = 0;
                        for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
                    }
                    if (len > MAX_BODY_BYTES) break;
                    byte[] mask = new byte[4];
                    if (masked) {
                        for (int i = 0; i < 4; i++) mask[i] = (byte) readByte();
                    }
                    byte[] payload = new byte[(int) len];
                    int off = 0;
                    while (off < len) {
                        int n = in.read(payload, off, (int) len - off);
                        if (n == -1) throw new EOFException();
                        off += n;
                    }
                    if (masked) {
                        for (int i = 0; i < len; i++) payload[i] ^= mask[i & 3];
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
                            if (op0 == 1) onText(this, new String(full, StandardCharsets.UTF_8));
                            else onBinary(this, full);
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
    }

    // ---------------- room protocol ----------------

    private void onText(WSConn c, String msg) {
        Map<String, Object> m = Json.parseObject(msg);
        if (m == null) return;
        Object t = m.get("t");
        if ("hello".equals(t)) {
            Object role = m.get("role");
            if ("display".equals(role)) {
                c.role = "display";
                synchronized (this) { display = c; }
                c.sendText("{\"t\":\"welcome\",\"role\":\"display\",\"room\":\"" + roomCode + "\"}");
                WSConn r;
                synchronized (this) { r = remote; }
                if (r != null) c.sendText("{\"t\":\"peer\",\"n\":1}");
            } else if ("remote".equals(role)) {
                Object room = m.get("room");
                String code = room == null ? "" : String.valueOf(room).toUpperCase(Locale.ROOT);
                synchronized (this) {
                    if (remote != null && remote != c) {
                        c.sendText("{\"t\":\"err\",\"msg\":\"This TV already has a phone connected\"}");
                        c.close();
                        return;
                    }
                    if (!roomCode.equals(code)) {
                        c.sendText("{\"t\":\"err\",\"msg\":\"Wrong room code\"}");
                        c.close();
                        return;
                    }
                    c.role = "remote";
                    remote = c;
                }
                c.sendText("{\"t\":\"welcome\",\"role\":\"remote\",\"room\":\"" + roomCode + "\"}");
                WSConn d;
                synchronized (this) { d = display; }
                if (d != null) d.sendText("{\"t\":\"peer\",\"n\":1}");
            }
            return;
        }
        if ("remote".equals(c.role)) {
            if ("meta".equals(t) || "cam".equals(t)) {
                WSConn d;
                synchronized (this) { d = display; }
                if (d != null) d.sendText(msg);
            } else if ("bye".equals(t)) {
                c.close();
            }
        }
    }

    private void onBinary(WSConn c, byte[] payload) {
        if (!"remote".equals(c.role)) return;
        WSConn d;
        synchronized (this) { d = display; }
        if (d != null && payload.length > 0) d.sendBinary(payload);
    }

    private void onClosed(WSConn c) {
        synchronized (this) {
            if (c == remote) {
                remote = null;
                if (display != null) {
                    display.sendText("{\"t\":\"cam\",\"on\":false}");
                    display.sendText("{\"t\":\"peer\",\"n\":0}");
                }
            } else if (c == display) {
                display = null;
            }
        }
    }

    // ---------------- minimal JSON (flat objects, strings, numbers, bools) ----------------

    static final class Json {
        private final String s;
        private int i;

        private Json(String s) {
            this.s = s;
        }

        static Map<String, Object> parseObject(String s) {
            try {
                Json p = new Json(s);
                p.ws();
                Map<String, Object> m = p.object();
                return m;
            } catch (Exception e) {
                return null;
            }
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            if (i >= s.length() || s.charAt(i) != '{') throw new IllegalArgumentException();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (i < s.length()) {
                ws();
                String k = string();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw new IllegalArgumentException();
                i++;
                ws();
                m.put(k, value());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == '}') { i++; break; }
                throw new IllegalArgumentException();
            }
            return m;
        }

        private Object value() {
            if (i >= s.length()) throw new IllegalArgumentException();
            char c = s.charAt(i);
            if (c == '"') return string();
            if (c == '{') return object();
            if (c == '[') {
                i++;
                List<Object> list = new ArrayList<>();
                ws();
                if (i < s.length() && s.charAt(i) == ']') { i++; return list; }
                while (i < s.length()) {
                    ws();
                    list.add(value());
                    ws();
                    if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                    if (i < s.length() && s.charAt(i) == ']') { i++; break; }
                    throw new IllegalArgumentException();
                }
                return list;
            }
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int start = i;
            while (i < s.length() && "-+0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (start == i) throw new IllegalArgumentException();
            String num = s.substring(start, i);
            if (num.contains(".") || num.contains("e") || num.contains("E")) {
                return Double.parseDouble(num);
            }
            try {
                return Long.parseLong(num);
            } catch (NumberFormatException e) {
                return Double.parseDouble(num);
            }
        }

        private String string() {
            if (i >= s.length() || s.charAt(i) != '"') throw new IllegalArgumentException();
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case 'u':
                            if (i + 4 <= s.length()) {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            }
                            break;
                        default: sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException();
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    // ---------------- JVM entry point for tests: java MiniServer <publicDir> [port] ----------------

    public static void main(String[] args) throws Exception {
        File dir = new File(args.length > 0 ? args[0] : "public");
        int port = args.length > 1 ? Integer.parseInt(args[1]) : DEFAULT_HTTP_PORT;
        MiniServer server = new MiniServer(new FileAssetSource(dir), "VideoMirror JVM");
        int p = server.start(port);
        System.out.println("LISTENING " + p);
        System.out.flush();
        Thread.currentThread().join();
    }
}
