package com.jozef.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jozef.google.auth.GoogleAuthService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * HTTP side of the phone app: static files, sign-in and the chat API.
 *
 * <p>Listens on loopback only. Requests must carry the configured Host (stops DNS rebinding),
 * changes must come from the app's own origin (stops cross-site requests), and the session
 * lives in an HttpOnly cookie that page scripts cannot read.</p>
 */
@Slf4j
final class WebServer implements AutoCloseable {

    private static final int MAX_BODY = 32 * 1024;
    private static final int MAX_MESSAGE = 4000;
    private static final int HISTORY = 60;
    private static final int MESSAGES_PER_MINUTE = 20;

    /** Everything that is served publicly; a whitelist, so no path tricks are possible. */
    private static final Map<String, String> ASSETS = Map.of(
            "/index.html", "text/html; charset=utf-8",
            "/app.js", "text/javascript; charset=utf-8",
            "/style.css", "text/css; charset=utf-8",
            "/sw.js", "text/javascript; charset=utf-8",
            "/manifest.webmanifest", "application/manifest+json",
            "/icon.svg", "image/svg+xml",
            "/icon-192.png", "image/png",
            "/icon-512.png", "image/png");

    private final ServerSettings settings;
    private final UserStore users;
    private final WebSessions sessions;
    private final GoogleWebLogin login;
    private final HttpServer server;
    private final ExecutorService workers;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, long[]> messageWindows = new HashMap<>();

    /** @param login Google sign-in, or {@code null} when no OAuth client is configured */
    WebServer(ServerSettings settings, UserStore users, WebSessions sessions, GoogleWebLogin login) throws IOException {
        this.settings = settings;
        this.users = users;
        this.sessions = sessions;
        this.login = login;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), settings.port()), 50);
        this.workers = new ThreadPoolExecutor(2, 64, 60, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
            Thread t = new Thread(r, "jozef-web");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.CallerRunsPolicy());
        server.setExecutor(workers);
        server.createContext("/", this::handle);
    }

    void start() {
        server.start();
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }

    /** An answer other than 200, with a message for the user. */
    private static final class HttpError extends RuntimeException {
        final int status;

        HttpError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private void handle(HttpExchange ex) {
        try (ex) {
            try {
                headers(ex);
                if (!settings.authority().equalsIgnoreCase(ex.getRequestHeaders().getFirst("Host"))) {
                    throw new HttpError(421, "Otwórz Jozefa pod adresem " + settings.publicUrl());
                }
                route(ex, ex.getRequestMethod(), ex.getRequestURI().getPath());
            } catch (HttpError e) {
                json(ex, e.status, Map.of("error", e.getMessage()));
            } catch (UserAssistant.BusyException e) {
                json(ex, 409, Map.of("error", "Jeszcze pracuję nad poprzednią wiadomością."));
            } catch (UserAssistant.StaleConfirmationException e) {
                json(ex, 410, Map.of("error", "Rozmowa zmieniła się w międzyczasie. Sprawdź ostatnie pytanie i odpowiedz jeszcze raz."));
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                log.error("{} {} failed", ex.getRequestMethod(), ex.getRequestURI().getPath(), e);
                json(ex, 500, Map.of("error", "Coś poszło nie tak po mojej stronie."));
            }
        } catch (IOException e) {
            log.debug("Client went away: {}", e.getMessage()); // e.g. the phone was locked while waiting
        }
    }

    private void route(HttpExchange ex, String method, String path) throws Exception {
        if (method.equals("GET")) {
            switch (path) {
                case "/api/me" -> me(ex);
                case "/api/history" -> history(ex, requireUser(ex));
                case "/auth/google" -> startLogin(ex);
                case GoogleWebLogin.CALLBACK_PATH -> finishLogin(ex);
                default -> asset(ex, path.equals("/") ? "/index.html" : path);
            }
            return;
        }
        if (!method.equals("POST")) throw new HttpError(405, "Nieobsługiwana metoda.");
        requireOwnOrigin(ex);
        switch (path) {
            case "/api/demo" -> startDemo(ex);
            case "/api/logout" -> {
                sessions.end(cookie(ex, sessionCookie()));
                setCookie(ex, sessionCookie(), "", 0);
                json(ex, 200, Map.of("ok", true));
            }
            case "/api/chat" -> chat(ex, requireUser(ex));
            case "/api/confirm" -> confirm(ex, requireUser(ex));
            case "/api/reset" -> {
                requireUser(ex).assistant().startOver();
                json(ex, 200, Map.of("ok", true));
            }
            default -> throw new HttpError(404, "Nie ma takiej strony.");
        }
    }

    // ─── API ────────────────────────────────────────────────────

    private void me(HttpExchange ex) throws IOException {
        UserStore.User user = currentUser(ex);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("signedIn", user != null);
        out.put("googleAvailable", login != null);
        out.put("demoAvailable", demoAllowed(ex));
        if (user != null) {
            GoogleAuthService google = user.assistant().google();
            out.put("name", user.profile().name());
            out.put("email", user.profile().email());
            out.put("demo", user.profile().demo());
            out.put("calendar", google != null && google.hasScope(GoogleAuthService.SCOPE_CALENDAR));
            out.put("gmail", google != null && google.hasScope(GoogleAuthService.SCOPE_GMAIL_READONLY)
                    && google.hasScope(GoogleAuthService.SCOPE_GMAIL_SEND));
        }
        json(ex, 200, out);
    }

    private void history(HttpExchange ex, UserStore.User user) throws IOException {
        // Busy first, conversation last: a turn that ends in between is then shown or asked for again, never missed.
        boolean busy = user.assistant().isBusy();
        String confirmId = user.assistant().currentConfirmId();
        List<Map<String, Object>> turns = new ArrayList<>();
        for (var t : user.assistant().history(HISTORY)) {
            turns.add(Map.of("role", t.role(), "text", t.content(), "at", t.timestamp().toEpochMilli()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("turns", turns);
        out.put("confirmId", confirmId);
        out.put("busy", busy);
        json(ex, 200, out);
    }

    private void chat(HttpExchange ex, UserStore.User user) throws IOException {
        JsonNode body = body(ex);
        String message = body.path("message").asText("").trim();
        if (message.isEmpty()) throw new HttpError(400, "Pusta wiadomość.");
        if (message.length() > MAX_MESSAGE) {
            throw new HttpError(413, "Wiadomość jest za długa (najwyżej " + MAX_MESSAGE + " znaków).");
        }
        limitRate(user.profile().id());
        reply(ex, user.assistant().say(message, body.path("confirmId").textValue()));
    }

    private void confirm(HttpExchange ex, UserStore.User user) throws IOException {
        JsonNode body = body(ex);
        if (!body.path("yes").isBoolean()) throw new HttpError(400, "Brak odpowiedzi tak lub nie.");
        reply(ex, user.assistant().answer(body.path("confirmId").asText(null), body.path("yes").asBoolean()));
    }

    private void reply(HttpExchange ex, UserAssistant.Reply reply) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("text", reply.text());
        out.put("confirmId", reply.confirmId());
        json(ex, 200, out);
    }

    private void limitRate(String userId) {
        long now = System.currentTimeMillis();
        synchronized (messageWindows) {
            long[] w = messageWindows.computeIfAbsent(userId, k -> new long[]{now, 0});
            if (now - w[0] >= 60_000) {
                w[0] = now;
                w[1] = 0;
            }
            if (++w[1] > MESSAGES_PER_MINUTE) throw new HttpError(429, "Za dużo wiadomości naraz. Odczekaj minutę.");
        }
    }

    // ─── Sign-in ────────────────────────────────────────────────

    private void startDemo(HttpExchange ex) throws IOException {
        if (!demoAllowed(ex)) throw new HttpError(403, "Tryb próbny działa tylko na komputerze z Jozefem.");
        openSession(ex, users.demo());
        json(ex, 200, Map.of("ok", true));
    }

    /** Without a password, so strictly for the person at this computer: never through a proxy or tunnel. */
    private boolean demoAllowed(HttpExchange ex) {
        if (!settings.isLocal()) return false;
        return ex.getRequestHeaders().keySet().stream().map(String::toLowerCase)
                .noneMatch(h -> h.startsWith("x-forwarded") || h.equals("forwarded") || h.equals("via") || h.startsWith("cf-"));
    }

    private void startLogin(HttpExchange ex) throws IOException {
        if (login == null) {
            redirect(ex, "/?error=setup");
            return;
        }
        GoogleWebLogin.Started started = login.start(redirectUri());
        setCookie(ex, loginCookie(), started.state(), 600);
        redirect(ex, started.url());
    }

    private void finishLogin(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String browserState = cookie(ex, loginCookie());
        setCookie(ex, loginCookie(), "", 0);
        if (login == null || q.containsKey("error")) {
            redirect(ex, "/?error=cancelled");
            return;
        }
        if (browserState == null || !browserState.equals(q.get("state")) || q.get("code") == null) {
            redirect(ex, "/?error=expired"); // not started in this browser
            return;
        }
        try {
            GoogleWebLogin.Result result = login.finish(q.get("state"), q.get("code"), redirectUri());
            if (!settings.mayLogIn(result.identity().email())) {
                log.warn("Sign-in refused: the account is not in JOZEF_SERVER_ALLOWED_EMAILS");
                redirect(ex, "/?error=denied");
                return;
            }
            openSession(ex, users.signedIn(result.identity(), result.tokens()));
            redirect(ex, "/");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Google sign-in failed: {}", e.getMessage());
            redirect(ex, "/?error=failed");
        }
    }

    private void openSession(HttpExchange ex, UserStore.User user) {
        sessions.end(cookie(ex, sessionCookie()));
        setCookie(ex, sessionCookie(), sessions.create(user.profile().id()), WebSessions.LIFETIME.toSeconds());
    }

    private UserStore.User currentUser(HttpExchange ex) {
        UserStore.User user = users.find(sessions.userOf(cookie(ex, sessionCookie())));
        if (user == null) return null;
        // Re-checked every time: removing an address from the list locks that person out.
        boolean allowed = user.profile().demo() ? demoAllowed(ex) : settings.mayLogIn(user.profile().email());
        return allowed ? user : null;
    }

    private UserStore.User requireUser(HttpExchange ex) {
        UserStore.User user = currentUser(ex);
        if (user == null) throw new HttpError(401, "Zaloguj się ponownie.");
        return user;
    }

    private void requireOwnOrigin(HttpExchange ex) {
        if (!settings.publicUrl().toString().equalsIgnoreCase(ex.getRequestHeaders().getFirst("Origin"))) {
            throw new HttpError(403, "Żądanie spoza aplikacji.");
        }
    }

    private String redirectUri() {
        return settings.publicUrl() + GoogleWebLogin.CALLBACK_PATH;
    }

    // ─── HTTP helpers ───────────────────────────────────────────

    private String sessionCookie() {
        return settings.isHttps() ? "__Host-jozef" : "jozef";
    }

    private String loginCookie() {
        return settings.isHttps() ? "__Host-jozef-login" : "jozef-login";
    }

    private void setCookie(HttpExchange ex, String name, String value, long maxAgeSeconds) {
        ex.getResponseHeaders().add("Set-Cookie", name + "=" + value + "; Path=/; HttpOnly; SameSite=Lax; Max-Age="
                + maxAgeSeconds + (settings.isHttps() ? "; Secure" : ""));
    }

    private static String cookie(HttpExchange ex, String name) {
        for (String header : ex.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (String part : header.split(";")) {
                String p = part.trim();
                if (p.startsWith(name + "=")) return p.substring(name.length() + 1);
            }
        }
        return null;
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> out = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return out;
        for (String pair : raw.split("&")) {
            int i = pair.indexOf('=');
            if (i <= 0) continue;
            try {
                out.put(URLDecoder.decode(pair.substring(0, i), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ignored) {
                // a malformed parameter is the same as a missing one
            }
        }
        return out;
    }

    private JsonNode body(HttpExchange ex) throws IOException {
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) throw new HttpError(413, "Wiadomość jest za długa.");
        try {
            JsonNode node = mapper.readTree(bytes);
            if (node != null && node.isObject()) return node;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // reported below
        }
        throw new HttpError(400, "Niepoprawne dane.");
    }

    private static void headers(HttpExchange ex) {
        var h = ex.getResponseHeaders();
        h.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; "
                + "connect-src 'self'; manifest-src 'self'; worker-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Permissions-Policy", "microphone=(self), camera=(), geolocation=()");
        h.set("Cache-Control", "no-store");
    }

    private void asset(HttpExchange ex, String path) throws IOException {
        String type = ASSETS.get(path);
        if (type == null) throw new HttpError(404, "Nie ma takiej strony.");
        try (InputStream in = WebServer.class.getResourceAsStream("/app" + path)) {
            if (in == null) throw new HttpError(404, "Nie ma takiej strony.");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            send(ex, 200, type, in.readAllBytes());
        }
    }

    private static void redirect(HttpExchange ex, String location) throws IOException {
        ex.getResponseHeaders().set("Location", location);
        ex.sendResponseHeaders(302, -1);
    }

    private void json(HttpExchange ex, int status, Object value) throws IOException {
        send(ex, status, "application/json; charset=utf-8", mapper.writeValueAsBytes(value));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** Must run before the first HttpServer is created: drops clients that never finish their request. */
    static void limitSlowClients() {
        System.setProperty("sun.net.httpserver.maxReqTime", String.valueOf(Duration.ofSeconds(30).toSeconds()));
    }
}
