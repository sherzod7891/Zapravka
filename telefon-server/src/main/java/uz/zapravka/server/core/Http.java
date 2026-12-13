package uz.zapravka.server.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Oddiy HTTP/1.1 server (har ulanishda bitta so'rov) va mijoz. Faqat Java standart kutubxonasi. */
public final class Http {
    public interface Handler { void handle(Req q, Res r) throws Exception; }

    public static final class HttpError extends RuntimeException {
        public final int status;
        public HttpError(int status, String msg) { super(msg); this.status = status; }
    }

    public static final class Req {
        public String method = "GET", target = "/", path = "/", query = "";
        public final Map<String, String> headers = new LinkedHashMap<>();
        public String remote = "";
        InputStream in;
        long contentLength = -1;
        boolean chunked, bodyRead;

        public String header(String k) { String v = headers.get(k.toLowerCase(Locale.ROOT)); return v == null ? "" : v; }

        public String param(String k) {
            for (String part : query.split("&")) {
                int e = part.indexOf('=');
                String name = e < 0 ? part : part.substring(0, e);
                if (name.equals(k)) return e < 0 ? "" : decode(part.substring(e + 1));
            }
            return null;
        }

        /** Tanani o'qiydi va JSON obyekt sifatida qaytaradi (bo'sh bo'lsa bo'sh obyekt). */
        public Map<String, Object> json(long limit) throws IOException {
            byte[] b = body(limit);
            if (b.length == 0) return new LinkedHashMap<>();
            Object o;
            try { o = Json.parse(new String(b, StandardCharsets.UTF_8)); } catch (IllegalArgumentException e) { throw new HttpError(400, "JSON noto'g'ri"); }
            Map<String, Object> m = Json.obj(o);
            return m == null ? new LinkedHashMap<String, Object>() : m;
        }

        public byte[] body(long limit) throws IOException {
            if (bodyRead) return new byte[0];
            bodyRead = true;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            if (chunked) {
                while (true) {
                    String line = readLine(in, 1024);
                    if (line == null) break;
                    int sc = line.indexOf(';');
                    long n;
                    try { n = Long.parseLong((sc < 0 ? line : line.substring(0, sc)).trim(), 16); } catch (NumberFormatException e) { throw new HttpError(400, "So'rov noto'g'ri"); }
                    if (n == 0) { while (true) { String t = readLine(in, 8192); if (t == null || t.isEmpty()) break; } break; }
                    if (out.size() + n > limit) throw new HttpError(413, "Juda katta");
                    long left = n;
                    while (left > 0) {
                        int k = in.read(buf, 0, (int) Math.min(buf.length, left));
                        if (k < 0) throw new IOException("uzildi");
                        out.write(buf, 0, k);
                        left -= k;
                    }
                    readLine(in, 16);
                }
                return out.toByteArray();
            }
            if (contentLength <= 0) return new byte[0];
            if (contentLength > limit) throw new HttpError(413, "Juda katta");
            long left = contentLength;
            while (left > 0) {
                int k = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (k < 0) throw new IOException("uzildi");
                out.write(buf, 0, k);
                left -= k;
            }
            return out.toByteArray();
        }
    }

    public static final class Res {
        int status = 200;
        final Map<String, String> headers = new LinkedHashMap<>();
        byte[] body = new byte[0];
        boolean sent;

        public void header(String k, String v) { headers.put(k, v); }

        public void send(int status, String type, byte[] body) {
            this.status = status;
            if (type != null) headers.put("content-type", type);
            this.body = body == null ? new byte[0] : body;
            sent = true;
        }

        public void json(int status, Object o) {
            headers.put("cache-control", "no-store");
            headers.put("x-content-type-options", "nosniff");
            send(status, "application/json; charset=utf-8", Json.str(o).getBytes(StandardCharsets.UTF_8));
        }

        public boolean isSent() { return sent; }
    }

    private final Handler handler;
    private final ExecutorService pool = Executors.newFixedThreadPool(32);
    private ServerSocket ss;
    private volatile boolean running;

    public Http(Handler handler) { this.handler = handler; }

    public void start(String host, int port) throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName(host), port), 64);
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    final Socket c = ss.accept();
                    pool.execute(() -> serve(c));
                } catch (IOException e) {
                    if (!running) break;
                }
            }
        }, "http-accept");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try { if (ss != null) ss.close(); } catch (IOException e) { /* yopildi */ }
        pool.shutdownNow();
    }

    static String readLine(InputStream in, int max) throws IOException {
        StringBuilder b = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) return b.length() == 0 ? null : b.toString();
            if (c == '\n') break;
            if (c != '\r') b.append((char) c);
            if (b.length() > max) throw new HttpError(431, "Sarlavha juda uzun");
        }
        return b.toString();
    }

    static String decode(String s) {
        try { return java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); } catch (Exception e) { return s; }
    }

    private void serve(Socket c) {
        Res r = new Res();
        try {
            c.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(c.getInputStream());
            String line = readLine(in, 8192);
            if (line == null) { c.close(); return; }
            String[] parts = line.split(" ");
            if (parts.length < 2) { c.close(); return; }
            Req q = new Req();
            q.in = in;
            q.method = parts[0].toUpperCase(Locale.ROOT);
            q.target = parts[1];
            int qm = q.target.indexOf('?');
            q.path = qm < 0 ? q.target : q.target.substring(0, qm);
            q.query = qm < 0 ? "" : q.target.substring(qm + 1);
            int total = 0;
            while (true) {
                String h = readLine(in, 8192);
                if (h == null || h.isEmpty()) break;
                total += h.length();
                if (total > 32768 || q.headers.size() > 100) throw new HttpError(431, "Sarlavha juda uzun");
                int k = h.indexOf(':');
                if (k > 0) q.headers.put(h.substring(0, k).trim().toLowerCase(Locale.ROOT), h.substring(k + 1).trim());
            }
            String cl = q.headers.get("content-length");
            if (cl != null) { try { q.contentLength = Long.parseLong(cl.trim()); } catch (NumberFormatException e) { throw new HttpError(400, "So'rov noto'g'ri"); } }
            q.chunked = q.header("transfer-encoding").toLowerCase(Locale.ROOT).contains("chunked");
            InetAddress ra = c.getInetAddress();
            q.remote = ra == null ? "" : ra.getHostAddress();
            try {
                handler.handle(q, r);
            } catch (HttpError e) {
                r = new Res();
                r.json(e.status, Json.map("error", e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                r = new Res();
                r.json(500, Json.map("error", "Server xatosi"));
            }
            if (!r.sent) r.json(404, Json.map("error", "Topilmadi"));
            write(c.getOutputStream(), r, q.method.equals("HEAD"));
        } catch (HttpError e) {
            try { Res x = new Res(); x.json(e.status, Json.map("error", e.getMessage())); write(c.getOutputStream(), x, false); } catch (IOException ignored) { /* uzildi */ }
        } catch (SocketTimeoutException e) {
            // mijoz javob bermadi
        } catch (IOException e) {
            // ulanish uzildi
        } finally {
            try { c.close(); } catch (IOException e) { /* yopildi */ }
        }
    }

    private static String reason(int s) {
        switch (s) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 204: return "No Content";
            case 302: return "Found";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 409: return "Conflict";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 431: return "Request Header Fields Too Large";
            case 503: return "Service Unavailable";
            default: return s >= 500 ? "Server Error" : "Status";
        }
    }

    private static void write(OutputStream os, Res r, boolean head) throws IOException {
        StringBuilder b = new StringBuilder();
        b.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n");
        for (Map.Entry<String, String> e : r.headers.entrySet()) b.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        b.append("content-length: ").append(r.body.length).append("\r\n");
        b.append("connection: close\r\n\r\n");
        os.write(b.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!head) os.write(r.body);
        os.flush();
    }

    /* ---------- mijoz ---------- */
    public static final class Reply {
        public final int status;
        public final Map<String, Object> json;
        Reply(int status, Map<String, Object> json) { this.status = status; this.json = json; }
    }

    public static Reply post(String url, String contentType, byte[] body, Map<String, String> headers, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(Math.min(timeoutMs, 8000));
            c.setReadTimeout(timeoutMs);
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("content-type", contentType);
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream o = c.getOutputStream()) { o.write(body); }
            int st = c.getResponseCode();
            InputStream in = st >= 400 ? c.getErrorStream() : c.getInputStream();
            byte[] data = in == null ? new byte[0] : readAll(in, 100L * 1024 * 1024);
            Map<String, Object> j = null;
            try { j = Json.obj(Json.parse(new String(data, StandardCharsets.UTF_8))); } catch (IllegalArgumentException e) { /* JSON emas */ }
            return new Reply(st, j == null ? new LinkedHashMap<String, Object>() : j);
        } finally {
            c.disconnect();
        }
    }

    public static Reply postJson(String url, Object body, Map<String, String> headers, int timeoutMs) throws IOException {
        return post(url, "application/json", Json.str(body).getBytes(StandardCharsets.UTF_8), headers, timeoutMs);
    }

    static byte[] readAll(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int k;
        while ((k = in.read(buf)) > 0) {
            out.write(buf, 0, k);
            if (out.size() > limit) throw new IOException("javob juda katta");
        }
        in.close();
        return out.toByteArray();
    }
}
