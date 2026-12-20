package relay;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.util.LinkedHashMap;
import java.util.concurrent.Executors;

/**
 * ChanXConnector relay. JDK 8+ only, no dependencies.
 *
 *   POST /pair?c=CODE                  create the room, report whether a frame waits
 *   PUT  /frame?c=CODE                 publisher stores the newest frame
 *   GET  /frame?c=CODE&seq=N&wait=MS   subscriber long-polls for seq > N
 *   GET  /health                       {"ok":true,...}
 *
 * Rooms live in memory and the newest frame of every room is mirrored to
 * GitHub Releases (GhFrameStore) when GITHUB_TOKEN is set, so the last frame
 * survives a restart and the relay repo shows live activity. A GitHub failure
 * never stalls the live path.
 */
public final class RelayServer {

    private static final int DEFAULT_PORT = 8080;
    private static final long ROOM_IDLE_MS = 30L * 60L * 1000L;
    private static final long START_MS = System.currentTimeMillis();

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Room> ROOMS = new LinkedHashMap<String, Room>();
    private static volatile GhFrameStore STORE;
    private static volatile boolean GH;

    // The publisher pushes at 30 Hz; GitHub's REST quota is 5000/hr per token.
    // Persisting every frame would burn it in ~100 s, so the durable mirror is
    // sampled: at most one GitHub write per code per PERSIST_EVERY_MS (~720/hr).
    private static final long PERSIST_EVERY_MS = 5000L;

    private static final class Room {
        volatile String frame;
        volatile long seq;
        volatile long touched;
        long lastPersistMs;
        volatile long pubMs;        // last PUT/POST from the publisher
        volatile int viewers;       // long-pollers currently waiting
        final Object signal = new Object();
    }
    // A code is only valid while a publisher keeps pushing frames for it, so
    // a viewer that types a wrong code gets a refusal instead of a room.
    private static final long PUB_FRESH_MS = 30000L;
    private static boolean pubFresh(Room r) {
        return r != null && r.pubMs > 0L
                && (System.currentTimeMillis() - r.pubMs) <= PUB_FRESH_MS;
    }

    public static void main(String[] args) throws Exception {
        STORE = GhFrameStore.fromEnv();
        GH = STORE.enabled();

        int port = DEFAULT_PORT;
        String portArg = System.getenv("PORT");
        if (args.length > 0 && args[0].length() > 0) portArg = args[0];
        if (portArg != null && portArg.length() > 0) {
            try {
                port = Integer.parseInt(portArg.trim());
            } catch (NumberFormatException e) {
                System.err.println("Bad port: " + portArg);
            }
        }

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", new Root());
        server.createContext("/health", new Health());
        server.createContext("/pair", new Pair());
        server.createContext("/frame", new Frame());
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        Thread sweeper = new Thread(new Sweeper(), "relay-sweeper");
        sweeper.setDaemon(true);
        sweeper.start();

        System.out.println("ChanXConnector relay listening on 0.0.0.0:" + port
                + " github=" + (GH ? "on" : "off"));
    }

    // ------------------------------------------------------------------

    private static final class Root implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            send(ex, 200, "{\"ok\":true,\"service\":\"chanxconnector-relay\"}");
        }
    }

    private static final class Health implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            int rooms;
            int livePub = 0;
            StringBuilder codes = new StringBuilder("[");
            long now = System.currentTimeMillis();
            synchronized (LOCK) {
                rooms = ROOMS.size();
                java.util.Iterator<java.util.Map.Entry<String, Room>> it =
                        ROOMS.entrySet().iterator();
                boolean first = true;
                while (it.hasNext()) {
                    java.util.Map.Entry<String, Room> e = it.next();
                    Room rr = e.getValue();
                    boolean fresh = rr.pubMs > 0L && (now - rr.pubMs) <= PUB_FRESH_MS;
                    int vw = rr.viewers;
                    if (fresh) livePub++;
                    if (!first) codes.append(',');
                    first = false;
                    codes.append("{\"c\":\"").append(e.getKey())
                         .append("\",\"publisher\":").append(fresh)
                         .append(",\"viewers\":").append(vw)
                         .append(",\"seq\":").append(rr.seq)
                         .append("}");
                }
            }
            codes.append("]");
            send(ex, 200, "{\"ok\":true,\"rooms\":" + rooms
                    + ",\"publishers\":" + livePub
                    + ",\"codes\":" + codes
                    + ",\"github\":" + GH
                    + ",\"uptimeMs\":" + (System.currentTimeMillis() - START_MS)
                    + ",\"lastError\":\"" + esc(lastError) + "\",\"trace\":\"" + esc(lastTrace) + "\"}");
        }
    }

    private static final class Pair implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "{\"error\":\"method\"}");
                return;
            }
            drain(ex);
            String code = normCode(param(ex, "c"));
            if (code == null) {
                send(ex, 400, "{\"error\":\"bad_code\"}");
                return;
            }
            Room room = room(code, false);
            boolean has;
            long seq;
            int viewers;
            synchronized (LOCK) {
                has = room != null && room.frame != null;
                seq = room == null ? 0L : room.seq;
                viewers = room == null ? 0 : room.viewers;
            }
            if (!pubFresh(room)) {
                send(ex, 404, "{\"ok\":false,\"error\":\"no_publisher\",\"code\":\"" + code + "\"}");
                return;
            }
            send(ex, 200, "{\"ok\":true,\"code\":\"" + code + "\",\"hasFrame\":" + has
                    + ",\"seq\":" + seq + ",\"publisher\":true,\"viewers\":" + viewers + "}");
        }
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
    private static volatile String lastError = "";
    private static volatile String lastTrace = "";

    private static final class Frame implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            try {
                handleFrame(ex);
            } catch (Throwable t) {
                lastError = t.toString();
                System.out.println("frame handler error: " + t);
                t.printStackTrace();
                java.io.StringWriter sw = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(sw));
                String st = sw.toString();
                lastTrace = st.length() > 1500 ? st.substring(0, 1500) : st;
                try {
                    send(ex, 500, "{\"error\":\"server\",\"detail\":\"" + esc(String.valueOf(t.getMessage())) + "\"}");
                } catch (Throwable ignored) {
                }
                ex.close();
            }
        }

        private void handleFrame(HttpExchange ex) throws IOException {
            String code = normCode(param(ex, "c"));
            if (code == null) {
                send(ex, 400, "{\"error\":\"bad_code\"}");
                return;
            }
            String method = ex.getRequestMethod();
            if ("PUT".equalsIgnoreCase(method) || "POST".equalsIgnoreCase(method)) {
                put(ex, code);
            } else if ("GET".equalsIgnoreCase(method)) {
                get(ex, code);
            } else {
                send(ex, 405, "{\"error\":\"method\"}");
            }
        }


        private void put(HttpExchange ex, String code) throws IOException {
            String body = readBody(ex);
            if (body.length() == 0 || body.length() > 65536) {
                send(ex, 413, "{\"error\":\"size\"}");
                return;
            }
            Room room = room(code, true);
            long seq;
            synchronized (LOCK) {
                room.frame = body;
                room.seq = room.seq + 1L;
                room.touched = System.currentTimeMillis();
                room.pubMs = System.currentTimeMillis();
                seq = room.seq;
            }
            // notifyAll() must hold room.signal's monitor, not LOCK.
            synchronized (room.signal) {
                room.signal.notifyAll();
            }
            if (GH) {
                boolean due;
                synchronized (room.signal) {
                    long now = System.currentTimeMillis();
                    due = room.lastPersistMs == 0L || now - room.lastPersistMs >= PERSIST_EVERY_MS;
                    if (due) room.lastPersistMs = now;
                }
                if (due) {
                    final String persistCode = code;
                    final String persistBody = body;
                    // Fire-and-forget: a slow GitHub call must never stall the 30 Hz live path.
                    Thread t = new Thread(new Runnable() {
                        public void run() {
                            try {
                                STORE.putFrame(persistCode, persistBody);
                            } catch (Throwable e) {
                                System.out.println("github persist failed: " + e.getMessage());
                            }
                        }
                    }, "gh-persist");
                    t.setDaemon(true);
                    t.start();
                }
            }
            send(ex, 200, "{\"ok\":true,\"seq\":" + seq + "}");
        }

        private void get(HttpExchange ex, String code) throws IOException {
            long since = parseLong(param(ex, "seq"), -1L);
            long wait = parseLong(param(ex, "wait"), 20000L);
            if (wait < 0L) wait = 0L;
            if (wait > 25000L) wait = 25000L;

            Room room = room(code, false);
            if (room == null) {
                send(ex, 200, "{\"seq\":" + since + ",\"viewers\":0,\"frame\":null}");
                return;
            }
            long deadline = System.currentTimeMillis() + wait;
            String frame = null;
            long seq;
            synchronized (LOCK) { room.viewers = room.viewers + 1; }
            try {
            // Wait on room.signal, holding THAT monitor (wait() throws
            // IllegalMonitorStateException otherwise).
            synchronized (room.signal) {
                while (true) {
                    room.touched = System.currentTimeMillis();
                    if (room.seq > since && room.frame != null) {
                        frame = room.frame;
                        seq = room.seq;
                        break;
                    }
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0L) {
                        seq = room.seq;
                        break;
                    }
                    try {
                        room.signal.wait(Math.min(left, 5000L));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        seq = room.seq;
                        break;
                    }
                }
            }
            } finally {
                synchronized (LOCK) { if (room.viewers > 0) room.viewers = room.viewers - 1; }
            }
            int waiting;
            synchronized (LOCK) { waiting = room.viewers; }
            if (frame == null) {
                send(ex, 200, "{\"seq\":" + seq + ",\"viewers\":" + waiting + ",\"frame\":null}");
            } else {
                send(ex, 200, "{\"seq\":" + seq + ",\"viewers\":" + waiting + ",\"frame\":" + frame + "}");
            }
        }
    }

    // ------------------------------------------------------------------

    private static Room room(String code, boolean create) {
        synchronized (LOCK) {
            Room r = ROOMS.get(code);
            if (r == null && create) {
                r = new Room();
                r.touched = System.currentTimeMillis();
                ROOMS.put(code, r);
            }
            if (r != null) r.touched = System.currentTimeMillis();
            return r;
        }
    }

    private static String normCode(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toUpperCase();
        if (s.length() < 4 || s.length() > 8) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            if (!ok) return null;
        }
        return s;
    }

    private static String param(HttpExchange ex, String name) {
        String q = ex.getRequestURI().getRawQuery();
        if (q == null || q.length() == 0) return null;
        String[] parts = q.split("&");
        for (int i = 0; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            String k = eq < 0 ? parts[i] : parts[i].substring(0, eq);
            if (!name.equals(k)) continue;
            String v = eq < 0 ? "" : parts[i].substring(eq + 1);
            try {
                return URLDecoder.decode(v, "UTF-8");
            } catch (Throwable t) {
                return v;
            }
        }
        return null;
    }

    private static long parseLong(String s, long def) {
        if (s == null || s.length() == 0) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static String readBody(HttpExchange ex) throws IOException {
        InputStream in = ex.getRequestBody();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > 262144) break;
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), "UTF-8");
    }

    private static void drain(HttpExchange ex) {
        try {
            readBody(ex);
        } catch (Throwable ignored) {
        }
    }

    private static void send(HttpExchange ex, int status, String json) throws IOException {
        byte[] body = json.getBytes("UTF-8");
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-store");
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Headers", "Content-Type");
        h.set("Access-Control-Allow-Methods", "GET,POST,PUT,OPTIONS");
        ex.sendResponseHeaders(status, body.length);
        OutputStream os = ex.getResponseBody();
        os.write(body);
        os.close();
    }

    private static final class Sweeper implements Runnable {
        public void run() {
            while (true) {
                try {
                    Thread.sleep(60000L);
                } catch (InterruptedException ignored) {
                    return;
                }
                long now = System.currentTimeMillis();
                synchronized (LOCK) {
                    java.util.Iterator<java.util.Map.Entry<String, Room>> it =
                            ROOMS.entrySet().iterator();
                    while (it.hasNext()) {
                        Room r = it.next().getValue();
                        if (now - r.touched > ROOM_IDLE_MS) it.remove();
                    }
                }
            }
        }
    }
}