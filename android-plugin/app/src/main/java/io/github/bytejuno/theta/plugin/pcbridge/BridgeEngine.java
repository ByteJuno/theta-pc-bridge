package io.github.bytejuno.theta.plugin.pcbridge;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.net.ssl.*;

/** Shared wire engine. Only boot-classpath APIs: no SDK, Kotlin or host dependencies. */
public final class BridgeEngine implements AutoCloseable {
    static final int FRAME_CTRL_REQ = 0x0B, FRAME_CTRL_RES = 0x0C;
    public interface ControlHandler { JSONObject handle(JSONObject request); }
    public interface Listener { void changed(JSONObject status); }
    public static final class Config {
        public final String pcHost, deviceName, token, certSha256;
        public final List<String> pcHosts;
        public final int tunnelPort, localAdbPort;
        public final String unlockCredential;
        public final boolean allowRemoteUnlock, autoUnlockOnConnect;
        public Config(JSONObject json) throws Exception {
            List<String> parsedHosts = new ArrayList<>();
            JSONArray rawHosts = json.optJSONArray("pcHosts");
            if (rawHosts != null) {
                for (int i = 0; i < rawHosts.length(); i++) {
                    String h = rawHosts.optString(i, "").trim();
                    if (!h.isEmpty() && !parsedHosts.contains(h)) parsedHosts.add(h);
                }
            }
            String primary = json.optString("pcHost", "").trim();
            if (!primary.isEmpty()) {
                if (!parsedHosts.contains(primary)) parsedHosts.add(0, primary);
            }
            pcHosts = Collections.unmodifiableList(parsedHosts);
            pcHost = pcHosts.isEmpty() ? "" : pcHosts.get(0);
            tunnelPort = json.getInt("tunnelPort");
            localAdbPort = json.getInt("localAdbPort");
            deviceName = json.getString("deviceName");
            token = json.getString("token");
            certSha256 = json.getString("certSha256");
            unlockCredential = json.opt("unlockCredential") instanceof String ? json.optString("unlockCredential") : "";
            allowRemoteUnlock = Boolean.TRUE.equals(json.opt("allowRemoteUnlock"));
            autoUnlockOnConnect = Boolean.TRUE.equals(json.opt("autoUnlockOnConnect"));
            if (pcHost.isEmpty() || token.isEmpty() || tunnelPort < 1 || tunnelPort > 65535
                    || localAdbPort < 1 || localAdbPort > 65535 || !certSha256.matches("[a-fA-F0-9]{64}"))
                throw new IllegalArgumentException("Invalid bridge configuration");
        }
        public JSONObject toJson() {
            JSONObject j = new JSONObject();
            put(j, "pcHost", pcHost);
            JSONArray hostsJson = new JSONArray();
            for (String h : pcHosts) hostsJson.put(h);
            put(j, "pcHosts", hostsJson);
            put(j, "tunnelPort", tunnelPort);
            put(j, "localAdbPort", localAdbPort); put(j, "deviceName", deviceName);
            put(j, "token", token); put(j, "certSha256", certSha256);
            put(j, "unlockCredential", unlockCredential);
            put(j, "allowRemoteUnlock", allowRemoteUnlock);
            put(j, "autoUnlockOnConnect", autoUnlockOnConnect);
            return j;
        }
    }

    private final Config config;
    private final Listener listener;
    private final ControlHandler controlHandler;
    private final String unlockMode;
    private final JSONObject status = new JSONObject();
    private volatile boolean running;
    private volatile Socket tunnel;
    private Thread worker;
    private final Set<Socket> localSockets = ConcurrentHashMap.newKeySet();

    public BridgeEngine(Config config, Listener listener) {
        this(config, listener, null, "adb_forward");
    }

    public BridgeEngine(Config config, Listener listener, ControlHandler controlHandler, String unlockMode) {
        this.config = config;
        this.listener = listener;
        this.controlHandler = controlHandler;
        this.unlockMode = config.allowRemoteUnlock && !config.unlockCredential.isEmpty() ? unlockMode : "disabled";
        addCapabilities(status);
        put(status, "phase", "DISCONNECTED"); put(status, "pcHost", config.pcHost);
        JSONArray hostsJson = new JSONArray();
        for (String h : config.pcHosts) hostsJson.put(h);
        put(status, "pcHosts", hostsJson);
        put(status, "tunnelPort", config.tunnelPort); put(status, "pcName", "");
        put(status, "pcLocalAdbPort", 18583); put(status, "phoneLocalAdbPort", config.localAdbPort);
        put(status, "pcAdbState", "disconnected"); put(status, "localAdbProbe", "UNKNOWN");
        for (String key : new String[]{"activeStreams", "totalStreams", "bytesUp", "bytesDown", "reconnectAttempt"}) put(status, key, 0);
        put(status, "events", new JSONArray());
        put(status, "rttMs", JSONObject.NULL); put(status, "connectedSinceMs", JSONObject.NULL);
        put(status, "lastError", JSONObject.NULL);
    }

    private void addCapabilities(JSONObject json) {
        put(json, "unlockConfigured", !config.unlockCredential.isEmpty());
        put(json, "allowRemoteUnlock", config.allowRemoteUnlock);
        put(json, "autoUnlockOnConnect", config.autoUnlockOnConnect);
        put(json, "unlockMode", unlockMode);
    }

    static JSONObject failure(String code, String message) {
        JSONObject result = new JSONObject();
        put(result, "ok", false);
        put(result, "code", code);
        put(result, "message", message);
        return result;
    }

    // The caller only dispatches requests received after TLS pinning and HELLO_OK.
    JSONObject controlResponse(byte[] payload) {
        if (!config.allowRemoteUnlock) return failure("REMOTE_UNLOCK_DISABLED", "手机端已关闭允许电脑远程解锁");
        try {
            JSONObject request = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            String action = request.optString("action", "");
            boolean unlock = "unlock".equals(action);
            if (!unlock && !"lock".equals(action)) return failure("INVALID_ACTION", "不支持的控制操作");
            if (unlock && config.unlockCredential.isEmpty()) return failure("NO_CREDENTIAL", "手机端尚未设置锁屏密码");
            JSONObject result = new JSONObject();
            if (controlHandler != null) {
                JSONObject local = controlHandler.handle(request);
                // A local handler can only return public outcome fields.
                for (String key : new String[]{"ok", "mode", "state", "code", "message"}) {
                    Object value = local.opt(key);
                    if (value instanceof Boolean || value instanceof String) put(result, key, value);
                }
            } else {
                put(result, "ok", true);
                put(result, "mode", "adb_forward");
                if (unlock) put(result, "credential", config.unlockCredential);
            }
            return result;
        } catch (Exception ignored) {
            return failure("CONTROL_FAILED", "手机端控制操作失败");
        }
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        worker = thread("pc-bridge-tunnel", this::loop);
        worker.start();
    }

    public synchronized JSONObject snapshot() { return copy(status); }
    private synchronized void change(Consumer<JSONObject> edit) {
        edit.accept(status);
        if (listener != null) listener.changed(copy(status));
    }
    private void event(String message, boolean error) {
        change(j -> {
            JSONArray old = j.optJSONArray("events"), next = new JSONArray();
            if (old != null) for (int i = Math.max(0, old.length() - 29); i < old.length(); i++) next.put(old.opt(i));
            JSONObject e = new JSONObject();
            put(e, "time", new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()));
            put(e, "message", message); put(e, "isError", error); next.put(e); put(j, "events", next);
        });
    }
    private void disconnected(String phase) {
        change(j -> {
            put(j, "phase", phase); put(j, "connectedSinceMs", JSONObject.NULL);
            put(j, "rttMs", JSONObject.NULL); put(j, "activeStreams", 0); put(j, "pcAdbState", "disconnected");
        });
    }
    private void loop() {
        int attempt = 0;
        int hostIndex = 0;
        long backoff = 1500;
        final int hostCount = config.pcHosts.size();
        try {
            while (running) {
                final int n = ++attempt;
                final String targetHost = config.pcHosts.get(hostIndex);
                change(j -> {
                    put(j, "phase", n == 1 ? "CONNECTING" : "RECONNECTING");
                    put(j, "pcHost", targetHost);
                    put(j, "reconnectAttempt", n);
                });
                event("正在建立 TLS 隧道 → " + targetHost + ":" + config.tunnelPort, false);
                long started = System.currentTimeMillis();
                try {
                    session(targetHost);
                    if (!running) break;
                    throw new EOFException("电脑端关闭了连接");
                } catch (Exception e) {
                    if (!running) break;
                    boolean auth = e instanceof AuthFailure;
                    for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof CertificateException) auth = true;
                    disconnected(auth ? "AUTH_FAILED" : "RECONNECTING");
                    String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    change(j -> put(j, "lastError", message)); event(message, true);
                    if (auth) break;
                }
                if (System.currentTimeMillis() - started > 30000) {
                    backoff = 1500;
                    attempt = 0;
                    // Keep hostIndex on the last working host for a quick first retry.
                } else if (hostCount > 1) {
                    hostIndex = (hostIndex + 1) % hostCount;
                    if (hostIndex != 0) {
                        // Quickly fail over to the next candidate host in the same round.
                        Thread.sleep(300);
                        continue;
                    }
                }
                Thread.sleep(backoff);
                backoff = Math.min(backoff * 2, 15000);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            running = false;
            closeSocket(tunnel);
        }
    }

    private void session(String targetHost) throws Exception {
        // The abstract socket name is shared by the host and root process. Even an external
        // boot-script start cannot open a second TLS connection during the 2s status handoff.
        Object ownership = null;
        try {
            Class<?> localServer = Class.forName("android.net.LocalServerSocket");
            while (running && ownership == null) {
                try { ownership = localServer.getConstructor(String.class).newInstance("theta_pc_bridge_tunnel_owner"); }
                catch (java.lang.reflect.InvocationTargetException e) {
                    if (!(e.getCause() instanceof IOException)) throw e;
                    Thread.sleep(200);
                }
            }
        } catch (ClassNotFoundException ignored) { /* Desktop JVM protocol tests. */ }
        try { sessionOwned(targetHost); }
        finally {
            if (ownership != null) ownership.getClass().getMethod("close").invoke(ownership);
        }
    }

    private void sessionOwned(String targetHost) throws Exception {
        if (!running) return;
        SSLContext tls = SSLContext.getInstance("TLSv1.3");
        byte[] pin = new byte[32];
        for (int i = 0; i < pin.length; i++) pin[i] = (byte) Integer.parseInt(config.certSha256.substring(i * 2, i * 2 + 2), 16);
        tls.init(null, new TrustManager[]{new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String type) { }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
                try {
                    if (chain == null || chain.length == 0 || !MessageDigest.isEqual(pin, MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())))
                        throw new CertificateException("电脑端证书指纹不匹配，请重新配对");
                } catch (NoSuchAlgorithmException e) { throw new CertificateException(e); }
            }
        }}, new SecureRandom());
        SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket();
        tunnel = socket;
        ConcurrentHashMap<Integer, Socket> streams = new ConcurrentHashMap<>();
        ExecutorService streamWorkers = Executors.newCachedThreadPool(r -> thread("pc-bridge-stream", r));
        ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> thread("pc-bridge-ping", r));
        try {
            if (!running) return;
            socket.setEnabledProtocols(new String[]{"TLSv1.3"});
            socket.setTcpNoDelay(true); socket.setSoTimeout(20000);
            int connectTimeoutMs = config.pcHosts.size() > 1 ? 4000 : 8000;
            socket.connect(new InetSocketAddress(targetHost, config.tunnelPort), connectTimeoutMs);
            socket.startHandshake();
            DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            OutputStream output = socket.getOutputStream(); Object writeLock = new Object();
            Sender sender = (type, id, data) -> {
                synchronized (writeLock) {
                    if (data.length > 65536) throw new IOException("Oversized frame");
                    output.write(ByteBuffer.allocate(9).put((byte) type).putInt(id).putInt(data.length).array());
                    output.write(data); output.flush();
                }
            };
            JSONObject hello = new JSONObject();
            put(hello, "v", 1); put(hello, "token", config.token); put(hello, "device", config.deviceName); put(hello, "adbPort", config.localAdbPort);
            addCapabilities(hello);
            sender.send(1, 0, bytes(hello.toString()));
            Frame welcome = read(input);
            if (welcome.type == 3) throw new AuthFailure("令牌认证被电脑端拒绝");
            if (welcome.type != 2) throw new IOException("Unexpected handshake response");
            JSONObject pc = new JSONObject(new String(welcome.data, StandardCharsets.UTF_8));
            change(j -> {
                put(j, "phase", "CONNECTED"); put(j, "pcName", pc.optString("pcName", ""));
                put(j, "pcLocalAdbPort", pc.optInt("localAdbPort", 18583)); put(j, "connectedSinceMs", System.currentTimeMillis());
                put(j, "reconnectAttempt", 0); put(j, "lastError", JSONObject.NULL);
                put(j, "localAdbProbe", probe(config.localAdbPort) ? "REACHABLE" : "UNREACHABLE");
            });
            event("已建立 TLS 1.3 加密隧道 (" + targetHost + ")", false);
            heartbeat.scheduleAtFixedRate(() -> {
                try {
                    JSONObject extra = new JSONObject(); put(extra, "rttMs", snapshot().optInt("rttMs", 0));
                    addCapabilities(extra);
                    byte[] json = bytes(extra.toString());
                    sender.send(9, 0, ByteBuffer.allocate(8 + json.length).putLong(System.currentTimeMillis()).put(json).array());
                } catch (Exception e) { closeSocket(socket); }
            }, 0, 5, TimeUnit.SECONDS);
            while (running && !socket.isClosed()) {
                Frame frame = read(input);
                switch (frame.type) {
                    case 4:
                        Socket local = new Socket();
                        if (streams.putIfAbsent(frame.id, local) != null) throw new IOException("Duplicate stream ID");
                        localSockets.add(local);
                        change(j -> put(j, "totalStreams", j.optLong("totalStreams") + 1));
                        streamWorkers.execute(() -> forward(frame.id, local, socket, streams, sender));
                        break;
                    case 7:
                        Socket target = streams.get(frame.id);
                        if (target == null || !target.isConnected()) { sender.send(8, frame.id, new byte[0]); break; }
                        try {
                            target.getOutputStream().write(frame.data); target.getOutputStream().flush();
                            change(j -> put(j, "bytesDown", j.optLong("bytesDown") + frame.data.length));
                        } catch (IOException e) { closeSocket(target); }
                        break;
                    case 8: closeSocket(streams.get(frame.id)); break;
                    case 9: sender.send(10, 0, frame.data); break;
                    case 10:
                        if (frame.data.length < 8) throw new IOException("Invalid PONG");
                        long sent = ByteBuffer.wrap(frame.data).getLong();
                        JSONObject extra = frame.data.length > 8 ? new JSONObject(new String(frame.data, 8, frame.data.length - 8, StandardCharsets.UTF_8)) : new JSONObject();
                        change(j -> {
                            put(j, "rttMs", Math.min(Integer.MAX_VALUE, Math.max(0, System.currentTimeMillis() - sent)));
                            put(j, "pcAdbState", extra.optString("adbState", j.optString("pcAdbState")));
                            put(j, "pcName", extra.optString("pcName", j.optString("pcName")));
                        });
                        break;
                    case FRAME_CTRL_REQ:
                        // Signed Java ints carry the raw uint32 bits. Zero is reserved.
                        if (frame.id == 0) throw new IOException("Invalid control request ID");
                        streamWorkers.execute(() -> {
                            if (!running || socket.isClosed()) return;
                            JSONObject result = controlResponse(frame.data);
                            try { sender.send(FRAME_CTRL_RES, frame.id, bytes(result.toString())); }
                            catch (IOException ignored) { closeSocket(socket); }
                        });
                        break;
                    default: throw new IOException("Unexpected frame type: " + frame.type);
                }
            }
        } finally {
            heartbeat.shutdownNow(); closeSocket(socket);
            streams.values().forEach(BridgeEngine::closeSocket); streamWorkers.shutdownNow();
            streamWorkers.awaitTermination(4, TimeUnit.SECONDS);
            localSockets.removeAll(streams.values());
            if (tunnel == socket) tunnel = null;
        }
    }

    private void forward(int id, Socket local, Socket session, ConcurrentHashMap<Integer, Socket> streams, Sender sender) {
        boolean opened = false;
        try {
            local.setTcpNoDelay(true); local.connect(new InetSocketAddress("127.0.0.1", config.localAdbPort), 3000);
            if (!running || session.isClosed() || local.isClosed()) return;
            sender.send(5, id, new byte[0]); opened = true;
            change(j -> { put(j, "activeStreams", streams.size()); put(j, "localAdbProbe", "REACHABLE"); });
            byte[] buffer = new byte[32768]; int count;
            while (running && (count = local.getInputStream().read(buffer)) != -1) {
                sender.send(7, id, Arrays.copyOf(buffer, count)); final int n = count;
                change(j -> put(j, "bytesUp", j.optLong("bytesUp") + n));
            }
        } catch (Exception e) {
            if (!opened && running && !session.isClosed()) {
                change(j -> put(j, "localAdbProbe", "UNREACHABLE"));
                try { sender.send(6, id, bytes("Local ADB is not listening")); } catch (IOException ignored) { }
            }
        } finally {
            streams.remove(id, local); localSockets.remove(local); closeSocket(local);
            change(j -> put(j, "activeStreams", streams.size()));
            if (opened) try { sender.send(8, id, new byte[0]); } catch (IOException ignored) { }
        }
    }

    @Override public void close() {
        running = false; closeSocket(tunnel); localSockets.forEach(BridgeEngine::closeSocket);
        Thread current = worker;
        if (current != null && current != Thread.currentThread()) {
            current.interrupt();
            try { current.join(10000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        disconnected("DISCONNECTED");
    }
    public static boolean probe(int port) {
        try (Socket s = new Socket()) { s.connect(new InetSocketAddress("127.0.0.1", port), 1000); return true; }
        catch (IOException e) { return false; }
    }
    private interface Sender { void send(int type, int id, byte[] data) throws IOException; }
    private static final class Frame {
        int type, id; byte[] data;
    }
    private static Frame read(DataInputStream in) throws IOException {
        Frame f = new Frame(); f.type = in.readUnsignedByte(); f.id = in.readInt(); int size = in.readInt();
        if (size < 0 || size > 65536) throw new IOException("Invalid frame length");
        f.data = new byte[size]; in.readFully(f.data); return f;
    }
    private static final class AuthFailure extends IOException { AuthFailure(String message) { super(message); } }
    static Thread thread(String name, Runnable r) { Thread t = new Thread(r, name); t.setDaemon(true); return t; }
    static void closeSocket(Socket s) { if (s != null) try { s.close(); } catch (IOException ignored) { } }
    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static JSONObject copy(JSONObject j) {
        try { return new JSONObject(j.toString()); } catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static void put(JSONObject j, String key, Object value) {
        try { j.put(key, value); } catch (Exception e) { throw new IllegalArgumentException(e); }
    }
}
