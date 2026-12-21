package com.xgdt.dx12.debug;

import com.xgdt.dx12.debug.Dx12DebugServerSupport.RouteResponse;
import com.xgdt.dx12.debug.Dx12HttpBodyReader.HttpParseException;
import com.xgdt.dx12.debug.Dx12HttpCodec.HttpRequest;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loopback HTTP/1.1 keep-alive debug & MC control server for DirectXmod.
 * Binds strictly to {@code 127.0.0.1} (default port {@code 26246}) and authenticates
 * every request with a fresh per-run {@code X-Dx12-Token}.
 */
public final class Dx12DebugServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("dx12-debug");
    public static final int DEFAULT_PORT = 26246;
    private static final int SOCKET_TIMEOUT_MS = Dx12HttpCodec.KEEP_ALIVE_TIMEOUT_SEC * 1000;
    private static final int MAX_CONCURRENT_REQUESTS = 16;
    private static final int MAX_CONCURRENT_CONNECTIONS = 32;

    private static volatile Dx12DebugServer activeServer;

    private final int requestedPort;
    private final Path gameDir;
    private final SecureRandom secureRandom = new SecureRandom();
    private volatile String sessionToken;
    private volatile byte[] expectedTokenBytes;
    private final Semaphore concurrencyLimiter = new Semaphore(MAX_CONCURRENT_REQUESTS);
    private final Semaphore connectionLimiter = new Semaphore(MAX_CONCURRENT_CONNECTIONS);
    private final Set<Socket> liveSockets = ConcurrentHashMap.newKeySet();
    private volatile long rejectedConnectionCount;

    private volatile boolean running;
    private volatile long startedAtMs;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService requestExecutor;
    private Path endpointFile;
    private Thread shutdownHook;

    public Dx12DebugServer(int requestedPort, Path gameDir) {
        this.requestedPort = requestedPort >= 0 && requestedPort <= 65535 ? requestedPort : DEFAULT_PORT;
        this.gameDir = (gameDir != null ? gameDir : Path.of(".")).toAbsolutePath().normalize();
        this.sessionToken = Dx12HttpCodec.generateHexToken(this.secureRandom);
        this.expectedTokenBytes = this.sessionToken.getBytes(StandardCharsets.UTF_8);
    }

    /** Starts the debug server if enabled via {@code -Ddx12.debug}, {@code DX12_DEBUG}, or Fabric dev env. */
    public static synchronized void startIfEnabled() {
        if (activeServer != null && activeServer.isRunning()) {
            return;
        }
        if (!isEnabled()) {
            return;
        }
        int port = Dx12DebugServerSupport.resolvePort(DEFAULT_PORT);
        Path gameDir = Dx12DebugServerSupport.resolveGameDir();
        Dx12DebugServer server = new Dx12DebugServer(port, gameDir);
        try {
            server.start();
            activeServer = server;
        } catch (IOException e) {
            LOGGER.warn("[dx12-debug] Failed to start loopback debug server on port {}: {}", port, e.getMessage());
        }
    }

    public static synchronized void stopActive() {
        Dx12DebugServer s = activeServer;
        activeServer = null;
        if (s != null) {
            s.stop();
        }
    }

    public static boolean isEnabled() {
        return Dx12DebugServerSupport.isEnabled();
    }

    public synchronized void start() throws IOException {
        if (this.running) {
            return;
        }
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        ServerSocket sock;
        try {
            sock = new ServerSocket(this.requestedPort, 16, loopback);
        } catch (BindException busy) {
            if (this.requestedPort == 0) {
                throw busy;
            }
            LOGGER.warn("[dx12-debug] Port {} busy, falling back to ephemeral port", this.requestedPort);
            sock = new ServerSocket(0, 16, loopback);
        }
        String freshToken = Dx12HttpCodec.generateHexToken(this.secureRandom);
        this.sessionToken = freshToken;
        this.expectedTokenBytes = freshToken.getBytes(StandardCharsets.UTF_8);
        this.serverSocket = sock;
        this.startedAtMs = System.currentTimeMillis();
        this.requestExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("dx12-debug-http-", 0).factory()
        );
        this.running = true;

        try {
            this.endpointFile = Dx12DebugServerSupport.writeEndpointFile(
                    this.gameDir, sock.getLocalPort(), this.sessionToken, this.startedAtMs);
            Path endpointToClean = this.endpointFile;
            Thread hook = new Thread(() -> Dx12DebugServerSupport.deleteQuietly(endpointToClean),
                    "dx12-debug-endpoint-cleanup");
            try {
                Runtime.getRuntime().addShutdownHook(hook);
                this.shutdownHook = hook;
            } catch (IllegalStateException e) {
                LOGGER.debug("[dx12-debug] JVM already shutting down; skipping endpoint cleanup hook", e);
            }
        } catch (IOException e) {
            LOGGER.warn("[dx12-debug] Failed to write dx12mod/debug-endpoint.json", e);
        }

        Thread thread = new Thread(this::acceptLoop, "dx12-debug-accept");
        thread.setDaemon(true);
        this.acceptThread = thread;
        thread.start();
        LOGGER.info("[dx12-debug] Loopback debug server listening on 127.0.0.1:{}", sock.getLocalPort());
    }

    public synchronized void stop() {
        this.running = false;
        ServerSocket sock = this.serverSocket;
        this.serverSocket = null;
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException e) {
                LOGGER.debug("[dx12-debug] Error closing server socket", e);
            }
        }
        for (Socket live : this.liveSockets) {
            Dx12DebugServerSupport.closeQuietly(live);
        }
        this.liveSockets.clear();
        ExecutorService exec = this.requestExecutor;
        this.requestExecutor = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        Thread thread = this.acceptThread;
        this.acceptThread = null;
        if (thread != null) {
            thread.interrupt();
        }
        Thread hook = this.shutdownHook;
        this.shutdownHook = null;
        if (hook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                LOGGER.debug("[dx12-debug] JVM shutting down; endpoint cleanup hook will run", e);
            }
        }
        Dx12DebugServerSupport.deleteQuietly(this.endpointFile);
        this.endpointFile = null;
    }

    public int getPort() {
        ServerSocket sock = this.serverSocket;
        return sock != null ? sock.getLocalPort() : -1;
    }

    public long getStartedAtMs() {
        return this.startedAtMs;
    }

    public Path getGameDir() {
        return this.gameDir;
    }

    public boolean isRunning() {
        ServerSocket sock = this.serverSocket;
        return this.running && sock != null && !sock.isClosed();
    }

    private void acceptLoop() {
        while (this.running) {
            ServerSocket sock = this.serverSocket;
            if (sock == null || sock.isClosed()) {
                break;
            }
            try {
                Socket client = sock.accept();
                if (!this.connectionLimiter.tryAcquire()) {
                    this.rejectedConnectionCount++;
                    LOGGER.debug("[dx12-debug] Rejecting connection over cap {} (rejected={})",
                            MAX_CONCURRENT_CONNECTIONS, this.rejectedConnectionCount);
                    Dx12DebugServerSupport.closeQuietly(client);
                    continue;
                }
                this.liveSockets.add(client);
                ExecutorService exec = this.requestExecutor;
                if (exec == null || exec.isShutdown() || !this.running) {
                    this.liveSockets.remove(client);
                    this.connectionLimiter.release();
                    Dx12DebugServerSupport.closeQuietly(client);
                    break;
                }
                try {
                    exec.execute(() -> {
                        try {
                            handleConnection(client);
                        } finally {
                            this.liveSockets.remove(client);
                            this.connectionLimiter.release();
                        }
                    });
                } catch (RejectedExecutionException rejected) {
                    this.liveSockets.remove(client);
                    this.connectionLimiter.release();
                    Dx12DebugServerSupport.closeQuietly(client);
                }
            } catch (IOException e) {
                if (this.running) {
                    LOGGER.debug("[dx12-debug] Accept error", e);
                }
            }
        }
    }

    private void handleConnection(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            int served = 0;
            while (this.running && !socket.isClosed()) {
                HttpRequest req;
                try {
                    req = Dx12HttpCodec.readRequest(in);
                } catch (SocketTimeoutException timeout) {
                    break;
                } catch (HttpParseException parseErr) {
                    Dx12HttpCodec.writeJson(out, parseErr.status, parseErr.reason,
                            Dx12HttpCodec.errorJson(parseErr.errorCode, null), null, false);
                    break;
                }
                if (req == null) {
                    if (served == 0) {
                        Dx12HttpCodec.writeJson(out, 400, "Bad Request",
                                Dx12HttpCodec.errorJson("empty_request", null), null, false);
                    }
                    break;
                }
                if (!Dx12HttpCodec.validateSecurity(req, this.expectedTokenBytes, out)) {
                    break;
                }
                served++;
                boolean keepAlive = Dx12HttpCodec.shouldKeepAlive(req.headers(), served);
                RouteResponse res;
                if (!this.concurrencyLimiter.tryAcquire()) {
                    res = new RouteResponse(503, "Service Unavailable",
                            Dx12HttpCodec.errorJson("server_busy", null), null);
                    keepAlive = false;
                } else {
                    try {
                        res = Dx12DebugServerSupport.dispatchRequest(this, req, LOGGER);
                    } finally {
                        this.concurrencyLimiter.release();
                    }
                }
                Dx12HttpCodec.writeJson(out, res.status(), res.reason(), res.body(), res.extraHeaders(), keepAlive);
                if (!keepAlive) {
                    break;
                }
            }
        } catch (Exception e) {
            LOGGER.debug("[dx12-debug] HTTP connection error", e);
        }
    }
}
