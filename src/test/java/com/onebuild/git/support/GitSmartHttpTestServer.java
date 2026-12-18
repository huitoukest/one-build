package com.onebuild.git.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

/**
 * 基于 JDK HttpServer + {@code git http-backend} 的本地 smart-HTTP 夹具（无新依赖）。
 *
 * <p>对 Basic 认证做期望值校验；未认证或凭证不符返回 401 + WWW-Authenticate，
 * 与真实 HTTP Git 服务的 askpass / credential-helper 注入路径等价。
 */
public final class GitSmartHttpTestServer implements AutoCloseable {

    private final HttpServer server;
    private final Path root;
    private final String expectedUser;
    private final String expectedPassword;
    private final boolean requireAuth;

    public GitSmartHttpTestServer(Path root, String expectedUser, String expectedPassword) throws IOException {
        this(root, expectedUser, expectedPassword, true);
    }

    public GitSmartHttpTestServer(Path root, String expectedUser, String expectedPassword,
                                  boolean requireAuth) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.expectedUser = expectedUser;
        this.expectedPassword = expectedPassword;
        this.requireAuth = requireAuth;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    public Path root() {
        return root;
    }

    /** 返回可直接作为 git remote 的仓库基础地址。 */
    public String repoUrl(String repoName) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + repoName + ".git";
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] requestBody = readAll(exchange.getRequestBody());
        if (requireAuth && !authorized(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"one-build-test\"");
            byte[] message = "Authentication required\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, message.length);
            exchange.getResponseBody().write(message);
            exchange.close();
            return;
        }
        try {
            Process process = startBackend(exchange, requestBody);
            final byte[][] errRef = new byte[1][];
            Thread errReader = new Thread(() -> {
                try {
                    errRef[0] = readAll(process.getErrorStream());
                } catch (IOException ignored) {
                    errRef[0] = new byte[0];
                }
            }, "git-backend-err");
            errReader.setDaemon(true);
            errReader.start();
            byte[] out = readAll(process.getInputStream());
            try {
                errReader.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            String error = new String(errRef[0] == null ? new byte[0] : errRef[0], StandardCharsets.UTF_8);
            int code = process.waitFor();
            if (code != 0 && out.length == 0) {
                throw new IOException("git http-backend 失败(" + code + "): " + error);
            }
            CgiResponse response = parse(out);
            if (response.contentType() != null) {
                exchange.getResponseHeaders().add("Content-Type", response.contentType());
            }
            if (response.cacheControl() != null) {
                exchange.getResponseHeaders().add("Cache-Control", response.cacheControl());
            }
            exchange.sendResponseHeaders(response.status(), response.body().length == 0 ? -1 : response.body().length);
            if (response.body().length > 0) {
                exchange.getResponseBody().write(response.body());
            }
            exchange.close();
        } catch (Exception e) {
            byte[] message = ("backend error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, message.length);
            exchange.getResponseBody().write(message);
            exchange.close();
        }
    }

    private boolean authorized(String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return false;
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon < 0) {
                return false;
            }
            String user = decoded.substring(0, colon);
            String password = decoded.substring(colon + 1);
            return expectedUser.equals(user) && expectedPassword.equals(password);
        } catch (Exception e) {
            return false;
        }
    }

    private Process startBackend(HttpExchange exchange, byte[] requestBody) throws IOException {
        ProcessBuilder pb = new ProcessBuilder("git", "http-backend");
        pb.directory(root.toFile());
        Map<String, String> env = pb.environment();
        env.put("GIT_PROJECT_ROOT", root.toString());
        env.put("GIT_HTTP_EXPORT_ALL", "1");
        env.put("PATH_INFO", exchange.getRequestURI().getPath());
        env.put("REQUEST_METHOD", exchange.getRequestMethod());
        String query = exchange.getRequestURI().getRawQuery();
        env.put("QUERY_STRING", query == null ? "" : query);
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        env.put("CONTENT_TYPE", contentType == null ? "" : contentType);
        env.put("CONTENT_LENGTH", String.valueOf(requestBody.length));
        env.put("REMOTE_USER", expectedUser == null ? "anonymous" : expectedUser);
        env.put("REMOTE_ADDR", exchange.getRemoteAddress().getAddress().getHostAddress());
        pb.redirectErrorStream(false);
        Process process = pb.start();
        process.getOutputStream().write(requestBody);
        process.getOutputStream().close();
        return process;
    }

    private static CgiResponse parse(byte[] raw) throws IOException {
        int split = -1;
        for (int i = 0; i + 1 < raw.length; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n' && i + 3 < raw.length
                    && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                split = i + 4;
                break;
            }
            if (raw[i] == '\n' && raw[i + 1] == '\n') {
                split = i + 2;
                break;
            }
        }
        if (split < 0) {
            throw new IOException("CGI 响应缺少头部分隔符");
        }
        String headers = new String(raw, 0, split, StandardCharsets.UTF_8);
        int status = 200;
        String contentType = null;
        String cacheControl = null;
        for (String line : headers.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if ("status".equals(key)) {
                try {
                    status = Integer.parseInt(value.split("\\s+")[0]);
                } catch (Exception ignored) {
                    status = 200;
                }
            } else if ("content-type".equals(key)) {
                contentType = value;
            } else if ("cache-control".equals(key)) {
                cacheControl = value;
            }
        }
        byte[] body = new byte[raw.length - split];
        System.arraycopy(raw, split, body, 0, body.length);
        return new CgiResponse(status, contentType, cacheControl, body);
    }

    private static byte[] readAll(InputStream stream) throws IOException {
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private record CgiResponse(int status, String contentType, String cacheControl, byte[] body) {
    }
}
