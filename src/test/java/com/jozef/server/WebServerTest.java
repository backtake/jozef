package com.jozef.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jozef.configuration.JozefProperties;
import com.jozef.llm.ChatRequest;
import com.jozef.llm.ChatResponse;
import com.jozef.llm.LLMProvider;
import com.jozef.llm.ToolCall;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** The whole server over real HTTP, with a scripted model and a fake Google token endpoint. */
class WebServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;

    private final List<ChatRequest> requests = new ArrayList<>();
    private volatile Function<ChatRequest, ChatResponse> model = r -> text("Cześć!");
    private HttpServer google;
    private volatile String googleNonce;
    private volatile String googleSubject = "1001";
    private volatile String googleEmail = "ania@example.com";
    private volatile String tokenRequest;
    private WebServer server;
    private String base;
    private int port;

    private static ChatResponse text(String text) {
        return new ChatResponse(text, List.of(), null);
    }

    private static ChatResponse tool(String name, Map<String, Object> args) {
        return new ChatResponse(null, List.of(new ToolCall("c1", name, args)), null);
    }

    @BeforeEach
    void setUp() throws Exception {
        google = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        google.createContext("/token", ex -> {
            tokenRequest = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String claims = JSON.writeValueAsString(Map.of("iss", "https://accounts.google.com", "aud", "client",
                    "nonce", googleNonce, "exp", System.currentTimeMillis() / 1000 + 600, "email_verified", true,
                    "sub", googleSubject, "email", googleEmail, "name", "Ania"));
            String idToken = "x." + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + ".x";
            byte[] body = JSON.writeValueAsBytes(Map.of("access_token", "at", "refresh_token", "rt-" + googleSubject,
                    "expires_in", 3600, "id_token", idToken,
                    "scope", "openid https://www.googleapis.com/auth/calendar"));
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        google.start();
        startServer(Set.of());
    }

    private void startServer(Set<String> allowed) throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        base = "http://localhost:" + port;
        ServerSettings settings = new ServerSettings(port, URI.create(base), allowed, dir);
        GoogleWebLogin login = new GoogleWebLogin("client", "secret",
                URI.create("http://127.0.0.1:" + google.getAddress().getPort() + "/token"), Clock.systemUTC());
        LLMProvider llm = new LLMProvider() {
            @Override public String name() { return "fake"; }
            @Override public ChatResponse chat(ChatRequest request) {
                synchronized (requests) { requests.add(request); }
                return model.apply(request);
            }
        };
        JozefProperties props = new JozefProperties(null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        server = new WebServer(settings, new UserStore(dir.resolve("users"), login, llm, props, ""),
                new WebSessions(dir.resolve("sessions.json"), Clock.systemUTC()), login);
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.close();
        google.stop(0);
    }

    /** A browser: keeps cookies and sends the app's Origin. */
    private final class Browser {
        final HttpClient http = HttpClient.newHttpClient();
        final Map<String, String> cookies = new java.util.HashMap<>();

        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            if (!cookies.isEmpty()) {
                request.header("Cookie", cookies.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                        .collect(java.util.stream.Collectors.joining("; ")));
            }
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            for (String c : response.headers().allValues("set-cookie")) {
                String[] kv = c.split(";")[0].split("=", 2);
                if (kv[1].isEmpty()) cookies.remove(kv[0]); else cookies.put(kv[0], kv[1]);
            }
            return response;
        }

        HttpResponse<String> get(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(base + path)));
        }

        HttpResponse<String> post(String path, Object body) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(base + path)).header("Origin", base)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
        }

        String shownQuestion; // like the app: the question visible on this screen

        JsonNode say(String message) throws Exception {
            HttpResponse<String> r = trySay(message);
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            JsonNode reply = JSON.readTree(r.body());
            shownQuestion = reply.path("confirmId").textValue();
            return reply;
        }

        HttpResponse<String> trySay(String message) throws Exception {
            Map<String, Object> body = new java.util.HashMap<>();
            body.put("message", message);
            body.put("confirmId", shownQuestion);
            return post("/api/chat", body);
        }

        JsonNode json(String path) throws Exception {
            return JSON.readTree(get(path).body());
        }

        /** Goes through Google and returns where the browser ends up. */
        String signIn() throws Exception {
            String url = get("/auth/google").headers().firstValue("location").orElseThrow();
            Map<String, String> q = params(url.substring(url.indexOf('?') + 1));
            googleNonce = q.get("nonce");
            return get("/auth/callback?code=abc&state=" + q.get("state")).headers().firstValue("location").orElseThrow();
        }
    }

    private static Map<String, String> params(String query) {
        Map<String, String> out = new java.util.HashMap<>();
        Arrays.stream(query.split("&")).map(p -> p.split("=", 2))
                .forEach(p -> out.put(p[0], URLDecoder.decode(p[1], StandardCharsets.UTF_8)));
        return out;
    }

    @Test
    void everythingPrivateNeedsASession() throws Exception {
        Browser stranger = new Browser();
        assertThat(stranger.get("/api/history").statusCode()).isEqualTo(401);
        assertThat(stranger.post("/api/chat", Map.of("message", "hej")).statusCode()).isEqualTo(401);
        assertThat(stranger.post("/api/confirm", Map.of("confirmId", "x", "yes", true)).statusCode()).isEqualTo(401);
        assertThat(stranger.post("/api/reset", Map.of()).statusCode()).isEqualTo(401);
        stranger.cookies.put("jozef", "made-up");
        assertThat(stranger.json("/api/me").path("signedIn").asBoolean()).isFalse();
        assertThat(requests).isEmpty();
    }

    @Test
    void servesOnlyTheAppsOwnFiles() throws Exception {
        Browser b = new Browser();
        for (String path : List.of("/", "/app.js", "/style.css", "/sw.js", "/manifest.webmanifest", "/icon.svg",
                "/icon-192.png", "/icon-512.png")) {
            HttpResponse<String> r = b.get(path);
            assertThat(r.statusCode()).as(path).isEqualTo(200);
            assertThat(r.headers().firstValue("content-security-policy").orElse("")).contains("script-src 'self'");
        }
        assertThat(b.get("/application.yml").statusCode()).isEqualTo(404);
        assertThat(b.get("/../application.yml").statusCode()).isEqualTo(404);
        assertThat(b.get("/%2e%2e/application.yml").statusCode()).isEqualTo(404);
    }

    @Test
    void trialModeChatsAndRemembersTheConversationAfterARestart() throws Exception {
        Browser b = new Browser();
        assertThat(b.post("/api/demo", Map.of()).statusCode()).isEqualTo(200);
        assertThat(b.say("hej").path("text").asText()).isEqualTo("Cześć!");

        server.close();
        int oldPort = port;
        startServer(Set.of());
        assertThat(port).isNotEqualTo(oldPort);
        JsonNode turns = b.json("/api/history").path("turns");
        assertThat(turns).hasSize(2);
        assertThat(turns.get(1).path("text").asText()).isEqualTo("Cześć!");
    }

    @Test
    void theModelGetsNoToolThatTouchesTheServersComputer() throws Exception {
        Browser b = new Browser();
        b.signIn();
        b.say("hej");
        assertThat(requests.get(0).tools().stream().map(t -> t.name())).containsExactlyInAnyOrder(
                "get_current_time", "weather", "remember_note", "recall_notes", "recall_day_notes", "forget_note", "daily_briefing",
                "calendar_list_events", "calendar_events_on_day", "calendar_create_event", "calendar_delete_event",
                "gmail_send", "gmail_reply", "gmail_list_recent", "gmail_read_message");
        assertThat(requests.get(0).systemPrompt()).contains("The user's name is Ania.");
    }

    @Test
    void trialModeHasNoGoogleToolsAndIsRefusedThroughAProxy() throws Exception {
        Browser b = new Browser();
        b.post("/api/demo", Map.of());
        b.say("hej");
        assertThat(requests.get(0).tools().stream().map(t -> t.name())).noneMatch(n -> n.startsWith("gmail") || n.startsWith("calendar"));

        HttpRequest.Builder viaTunnel = HttpRequest.newBuilder(URI.create(base + "/api/demo")).header("Origin", base)
                .header("X-Forwarded-For", "1.2.3.4").POST(HttpRequest.BodyPublishers.ofString("{}"));
        assertThat(new Browser().send(viaTunnel).statusCode()).isEqualTo(403);
        assertThat(b.send(HttpRequest.newBuilder(URI.create(base + "/api/history")).header("X-Forwarded-For", "1.2.3.4"))
                .statusCode()).isEqualTo(401);
    }

    @Test
    void foreignOriginAndForeignHostAreRefused() throws Exception {
        Browser b = new Browser();
        b.post("/api/demo", Map.of());
        for (String origin : new String[]{"https://evil.example", "null", null}) {
            HttpRequest.Builder r = HttpRequest.newBuilder(URI.create(base + "/api/chat"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"hej\"}"));
            if (origin != null) r.header("Origin", origin);
            assertThat(b.send(r).statusCode()).isEqualTo(403);
        }
        try (Socket s = new Socket("127.0.0.1", port)) { // DNS rebinding: the attacker's name points here
            s.getOutputStream().write(("GET /api/me HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            s.getInputStream().transferTo(out);
            assertThat(out.toString(StandardCharsets.UTF_8)).startsWith("HTTP/1.1 421");
        }
        assertThat(requests).isEmpty();
    }

    @Test
    void riskyActionRunsOnlyAfterTheButtonUnderTheCurrentQuestion() throws Exception {
        Browser b = new Browser();
        b.post("/api/demo", Map.of());
        model = r -> requests.size() == 1 ? tool("remember_note", Map.of("content", "klucz pod wycieraczką")) : text("Zapisane.");
        b.say("zapamiętaj klucz");
        Path memory = dir.resolve("users/demo/memory.json");
        String id = JSON.readTree(memory.toFile()).get(0).path("id").asText();

        model = r -> r.messages().get(r.messages().size() - 1).role().equals("user")
                ? tool("forget_note", Map.of("note_id", id)) : text("Gotowe.");
        JsonNode first = b.say("usuń notatkę");
        assertThat(first.path("text").asText()).contains("klucz pod wycieraczką").endsWith("Mam to zrobić?");
        JsonNode second = b.say("no usuń tę notatkę o kluczu proszę");
        assertThat(second.path("confirmId").asText()).isNotEmpty().isNotEqualTo(first.path("confirmId").asText());

        assertThat(b.post("/api/confirm", Map.of("confirmId", first.path("confirmId").asText(), "yes", true)).statusCode())
                .as("button of an older question").isEqualTo(410);
        assertThat(JSON.readTree(memory.toFile())).hasSize(1);
        assertThat(b.json("/api/history").path("confirmId")).isEqualTo(second.path("confirmId"));

        Map<String, Object> yes = Map.of("confirmId", second.path("confirmId").asText(), "yes", true);
        assertThat(b.post("/api/confirm", yes).statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(memory.toFile())).isEmpty();
        assertThat(b.post("/api/confirm", yes).statusCode()).as("double tap").isEqualTo(410);
    }

    @Test
    void typedYesApprovesOnlyTheQuestionShownOnThatScreen() throws Exception {
        Browser laptop = new Browser();
        laptop.post("/api/demo", Map.of());
        Browser phone = new Browser();
        phone.post("/api/demo", Map.of());
        model = r -> r.messages().get(r.messages().size() - 1).role().equals("user")
                ? tool("remember_note", Map.of("content", "notatka B")) : text("Zapisane.");
        laptop.say("zapamiętaj");
        Path memory = dir.resolve("users/demo/memory.json");
        String id = JSON.readTree(memory.toFile()).get(0).path("id").asText();
        model = r -> r.messages().get(r.messages().size() - 1).role().equals("user")
                ? tool("forget_note", Map.of("note_id", r.messages().toString().contains("usuń B") ? id : "A")) : text("Gotowe.");

        laptop.say("usuń A");
        phone.shownQuestion = laptop.shownQuestion; // the phone opened the app and sees the same question
        phone.say("usuń B");

        assertThat(laptop.trySay("tak").statusCode()).as("laptop still shows question A").isEqualTo(410);
        laptop.shownQuestion = null;
        assertThat(laptop.trySay("tak").statusCode()).as("laptop shows no question").isEqualTo(410);
        assertThat(JSON.readTree(memory.toFile())).hasSize(1);

        phone.say("tak");
        assertThat(JSON.readTree(memory.toFile())).isEmpty();
    }

    @Test
    void mailIsConfirmedWithItsWholeText() throws Exception {
        Browser b = new Browser();
        b.signIn();
        String mail = "Dzień dobry,\n" + "bardzo długi tekst ".repeat(30) + "\nKONIEC";
        model = r -> r.messages().get(r.messages().size() - 1).role().equals("user")
                ? tool("gmail_send", Map.of("to", "jan@example.com", "subject", "Hej", "body", mail)) : text("ok");
        assertThat(b.say("wyślij maila").path("text").asText()).contains(mail);
    }

    @Test
    void newConversationDropsTheOpenQuestion() throws Exception {
        Browser b = new Browser();
        b.post("/api/demo", Map.of());
        model = r -> r.messages().get(r.messages().size() - 1).role().equals("user")
                ? tool("forget_note", Map.of("note_id", "x")) : text("ok");
        String id = b.say("usuń").path("confirmId").asText();
        assertThat(b.post("/api/reset", Map.of()).statusCode()).isEqualTo(200);
        JsonNode history = b.json("/api/history");
        assertThat(history.path("turns")).isEmpty();
        assertThat(history.path("confirmId").isNull()).isTrue();
        assertThat(b.post("/api/confirm", Map.of("confirmId", id, "yes", true)).statusCode()).isEqualTo(410);
    }

    @Test
    void googleSignInUsesPkceAndKeepsUsersApart() throws Exception {
        Browser ania = new Browser();
        assertThat(ania.signIn()).isEqualTo("/");
        Map<String, String> sent = params(tokenRequest);
        assertThat(sent).containsEntry("code", "abc").containsEntry("redirect_uri", base + "/auth/callback");
        assertThat(sent.get("code_verifier")).hasSizeGreaterThanOrEqualTo(43);
        JsonNode me = ania.json("/api/me");
        assertThat(me.path("email").asText()).isEqualTo("ania@example.com");
        assertThat(me.path("calendar").asBoolean()).isTrue();
        assertThat(me.path("gmail").asBoolean()).as("not granted on the consent screen").isFalse();
        ania.say("sekret Ani");

        googleSubject = "2002";
        googleEmail = "jan@example.com";
        Browser jan = new Browser();
        assertThat(jan.signIn()).isEqualTo("/");
        assertThat(jan.json("/api/history").path("turns")).isEmpty();
        jan.say("hej");
        assertThat(requests.get(1).messages().toString()).doesNotContain("sekret Ani");
        assertThat(Files.readString(dir.resolve("users/g1001/google-tokens.json"))).contains("rt-1001");
        assertThat(Files.readString(dir.resolve("users/g2002/google-tokens.json"))).contains("rt-2002");
    }

    @Test
    void signInStartedInAnotherBrowserOrReplayedIsRefused() throws Exception {
        Browser attacker = new Browser();
        String url = attacker.get("/auth/google").headers().firstValue("location").orElseThrow();
        Map<String, String> q = params(url.substring(url.indexOf('?') + 1));
        googleNonce = q.get("nonce");
        String callback = "/auth/callback?code=abc&state=" + q.get("state");

        Browser victim = new Browser();
        assertThat(victim.get(callback).headers().firstValue("location")).contains("/?error=expired");
        assertThat(victim.json("/api/me").path("signedIn").asBoolean()).isFalse();

        String loginCookie = attacker.cookies.get("jozef-login");
        assertThat(attacker.get(callback).headers().firstValue("location")).contains("/");
        Browser replay = new Browser();
        replay.cookies.put("jozef-login", loginCookie);
        assertThat(replay.get(callback).headers().firstValue("location")).contains("/?error=failed");
    }

    @Test
    void wrongNonceIsRefused() throws Exception {
        Browser b = new Browser();
        String url = b.get("/auth/google").headers().firstValue("location").orElseThrow();
        googleNonce = "other";
        assertThat(b.get("/auth/callback?code=abc&state=" + params(url.substring(url.indexOf('?') + 1)).get("state"))
                .headers().firstValue("location")).contains("/?error=failed");
    }

    @Test
    void onlyListedAccountsGetInAndRemovalLocksThemOut() throws Exception {
        Browser ania = new Browser();
        ania.signIn();
        server.close();
        startServer(Set.of("Jan@Example.com"));
        assertThat(ania.get("/api/history").statusCode()).isEqualTo(401);
        assertThat(new Browser().signIn()).isEqualTo("/?error=denied");
        googleSubject = "2002";
        googleEmail = "jan@example.com";
        assertThat(new Browser().signIn()).isEqualTo("/");
        assertThat(dir.resolve("users/g2002")).exists();
    }

    @Test
    void logoutEndsTheSessionOnTheServer() throws Exception {
        Browser b = new Browser();
        b.post("/api/demo", Map.of());
        String token = b.cookies.get("jozef");
        assertThat(Files.readString(dir.resolve("sessions.json"))).doesNotContain(token);
        b.post("/api/logout", Map.of());
        b.cookies.put("jozef", token);
        assertThat(b.get("/api/history").statusCode()).isEqualTo(401);
    }

    @Test
    void secondMessageWhileThinkingIsRefusedNotQueued() throws Exception {
        Browser b = new Browser();
        b.post("/api/demo", Map.of());
        CountDownLatch thinking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        model = r -> {
            thinking.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return text("już");
        };
        CompletableFuture<JsonNode> first = CompletableFuture.supplyAsync(() -> {
            try { return b.say("raz"); } catch (Exception e) { throw new IllegalStateException(e); }
        });
        thinking.await();
        assertThat(b.post("/api/chat", Map.of("message", "dwa")).statusCode()).isEqualTo(409);
        assertThat(b.json("/api/history").path("busy").asBoolean()).isTrue();
        release.countDown();
        assertThat(first.get().path("text").asText()).isEqualTo("już");
    }

    @Test
    void badInputGetsAClearAnswer() throws Exception {
        Browser b = new Browser();
        b.post("/api/demo", Map.of());
        assertThat(b.post("/api/chat", Map.of("message", "  ")).statusCode()).isEqualTo(400);
        assertThat(b.post("/api/chat", List.of()).statusCode()).isEqualTo(400);
        assertThat(b.post("/api/chat", Map.of("message", "x".repeat(4001))).statusCode()).isEqualTo(413);
        assertThat(b.post("/api/chat", Map.of("message", "x".repeat(40_000))).statusCode()).isEqualTo(413);
        assertThat(requests).isEmpty();
    }
}
