package com.example.customsni;

import android.content.Intent;
import android.net.ProxyInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SniVpnService extends VpnService {
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int SOCKET_TIMEOUT_MS = 60000;
    private static final int BUFFER_SIZE = 16384;

    private ParcelFileDescriptor vpnInterface;
    private ServerSocket proxyServer;
    private ExecutorService executor;
    private volatile boolean isRunning = false;
    private String customSni = "";
    private String upstreamHost = null;
    private int upstreamPort = -1;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            stopVpn();
            return START_NOT_STICKY;
        }
        if (intent != null) {
            String sni = intent.getStringExtra("SNI");
            customSni = sni != null ? sni.trim() : "";
            parseUpstreamProxy(intent.getStringExtra("PROXY"));
        }
        startVpn();
        return START_STICKY;
    }

    private void parseUpstreamProxy(String rawProxy) {
        upstreamHost = null;
        upstreamPort = -1;
        if (rawProxy == null) {
            return;
        }
        String trimmed = rawProxy.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        int lastColon = trimmed.lastIndexOf(':');
        if (lastColon <= 0 || lastColon == trimmed.length() - 1) {
            return;
        }
        try {
            String host = trimmed.substring(0, lastColon).trim();
            int port = Integer.parseInt(trimmed.substring(lastColon + 1).trim());
            if (!host.isEmpty() && port > 0 && port <= 65535) {
                upstreamHost = host;
                upstreamPort = port;
            }
        } catch (NumberFormatException ignored) {
            upstreamHost = null;
            upstreamPort = -1;
        }
    }

    private void startVpn() {
        if (isRunning) {
            return;
        }
        try {
            proxyServer = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
            int proxyPort = proxyServer.getLocalPort();

            Builder builder = new Builder();
            builder.setSession("CustomSNI")
                    .addAddress("10.0.0.2", 32);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", proxyPort));
            }

            vpnInterface = builder.establish();
            if (vpnInterface == null) {
                closeProxyServer();
                stopSelf();
                return;
            }

            isRunning = true;
            executor = Executors.newCachedThreadPool();
            executor.execute(this::acceptLoop);
        } catch (IOException e) {
            stopVpn();
        }
    }

    private void acceptLoop() {
        while (isRunning && proxyServer != null && !proxyServer.isClosed()) {
            try {
                Socket client = proxyServer.accept();
                if (!isRunning) {
                    closeQuietly(client);
                    break;
                }
                executor.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (isRunning) {
                    e.printStackTrace();
                }
            }
        }
    }

    private void handleClient(Socket client) {
        Socket remote = null;
        try {
            client.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            String requestLine = readLineAscii(clientIn);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 3) {
                return;
            }

            String method = parts[0];
            String target = parts[1];
            String version = parts[2];

            StringBuilder headers = new StringBuilder();
            String hostHeader = null;
            String line;
            while ((line = readLineAscii(clientIn)) != null && !line.isEmpty()) {
                String lower = line.toLowerCase();
                if (lower.startsWith("proxy-connection:")) {
                    continue;
                }
                if (lower.startsWith("host:")) {
                    hostHeader = line.substring(5).trim();
                }
                headers.append(line).append("\r\n");
            }

            if ("CONNECT".equalsIgnoreCase(method)) {
                handleConnect(client, clientIn, clientOut, target, requestLine, headers.toString());
            } else {
                remote = handleHttp(clientIn, clientOut, method, target, version, headers.toString(), hostHeader);
            }
        } catch (Exception ignored) {
            // Connection dropped or timed out
        } finally {
            closeQuietly(remote);
            closeQuietly(client);
        }
    }

    private void handleConnect(
            Socket client,
            InputStream clientIn,
            OutputStream clientOut,
            String target,
            String requestLine,
            String headers
    ) throws IOException {
        Socket remote = null;
        try {
            String host;
            int port;
            if (upstreamHost != null && upstreamPort > 0) {
                remote = connectProtected(upstreamHost, upstreamPort);
                OutputStream remoteOut = remote.getOutputStream();
                String forwardReq = requestLine + "\r\n" + headers + "\r\n";
                remoteOut.write(forwardReq.getBytes(StandardCharsets.ISO_8859_1));
                remoteOut.flush();
                relayBidirectional(clientIn, clientOut, remote.getInputStream(), remoteOut);
                return;
            }

            int colon = target.lastIndexOf(':');
            if (colon > 0) {
                host = target.substring(0, colon);
                port = Integer.parseInt(target.substring(colon + 1));
            } else {
                host = target;
                port = 443;
            }

            remote = connectProtected(host, port);
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            clientOut.flush();

            relayBidirectional(clientIn, clientOut, remote.getInputStream(), remote.getOutputStream());
        } finally {
            closeQuietly(remote);
            closeQuietly(client);
        }
    }

    private Socket handleHttp(
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String version,
            String headers,
            String hostHeader
    ) throws IOException {
        if (upstreamHost != null && upstreamPort > 0) {
            Socket remote = connectProtected(upstreamHost, upstreamPort);
            OutputStream remoteOut = remote.getOutputStream();
            String forwardReq = method + " " + target + " " + version + "\r\n" + headers + "\r\n";
            remoteOut.write(forwardReq.getBytes(StandardCharsets.ISO_8859_1));
            remoteOut.flush();
            relayBidirectional(clientIn, clientOut, remote.getInputStream(), remoteOut);
            return remote;
        }

        URI uri = URI.create(target);
        String host = uri.getHost();
        int port = uri.getPort();
        if (host == null && hostHeader != null) {
            int colon = hostHeader.lastIndexOf(':');
            if (colon > 0) {
                host = hostHeader.substring(0, colon);
                port = Integer.parseInt(hostHeader.substring(colon + 1));
            } else {
                host = hostHeader;
            }
        }
        if (host == null || host.isEmpty()) {
            return null;
        }
        if (port <= 0) {
            port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        }

        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            path = path + "?" + uri.getRawQuery();
        }

        Socket remote = connectProtected(host, port);
        OutputStream remoteOut = remote.getOutputStream();
        String originReq = method + " " + path + " " + version + "\r\n" + headers + "\r\n";
        remoteOut.write(originReq.getBytes(StandardCharsets.ISO_8859_1));
        remoteOut.flush();

        relayBidirectional(clientIn, clientOut, remote.getInputStream(), remoteOut);
        return remote;
    }

    private Socket connectProtected(String host, int port) throws IOException {
        Socket socket = new Socket();
        protect(socket);
        socket.setSoTimeout(SOCKET_TIMEOUT_MS);
        socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        return socket;
    }

    private void relayBidirectional(
            InputStream clientIn,
            OutputStream clientOut,
            InputStream remoteIn,
            OutputStream remoteOut
    ) {
        Thread up = new Thread(() -> pipe(clientIn, remoteOut));
        up.setDaemon(true);
        up.start();
        pipe(remoteIn, clientOut);
        try {
            up.join(1000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void pipe(InputStream in, OutputStream out) {
        byte[] buffer = new byte[BUFFER_SIZE];
        try {
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException ignored) {
            // Stream closed
        }
    }

    private String readLineAscii(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                baos.write(b);
            }
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        return baos.toString(StandardCharsets.ISO_8859_1.name());
    }

    private void closeProxyServer() {
        if (proxyServer != null) {
            try {
                proxyServer.close();
            } catch (IOException ignored) {
            }
            proxyServer = null;
        }
    }

    private void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void stopVpn() {
        isRunning = false;
        closeProxyServer();
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        if (vpnInterface != null) {
            try {
                vpnInterface.close();
            } catch (IOException ignored) {
            }
            vpnInterface = null;
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopVpn();
        super.onDestroy();
    }
}
