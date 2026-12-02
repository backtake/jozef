package com.jozef.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jozef.google.auth.GoogleAuthService;
import com.jozef.google.auth.GoogleTokens;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * "Sign in with Google" for the web app: one consent screen gives both the identity (OpenID
 * Connect) and access to Calendar and Gmail. Authorization code flow with state, nonce and PKCE.
 */
final class GoogleWebLogin {

    static final String CALLBACK_PATH = "/auth/callback";
    private static final String AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final URI TOKEN_ENDPOINT = URI.create("https://oauth2.googleapis.com/token");
    private static final Duration LOGIN_TTL = Duration.ofMinutes(10);
    private static final int MAX_OPEN_LOGINS = 500;
    private static final String SCOPES = String.join(" ", "openid", "email", "profile",
            GoogleAuthService.SCOPE_CALENDAR, GoogleAuthService.SCOPE_GMAIL_SEND, GoogleAuthService.SCOPE_GMAIL_READONLY);

    record Identity(String subject, String email, String name) {}

    record Result(Identity identity, GoogleTokens tokens) {}

    record Started(String state, String url) {}

    private record OpenLogin(String nonce, String verifier, long expiresAtMillis) {}

    private final String clientId;
    private final String clientSecret;
    private final URI tokenEndpoint;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, OpenLogin> open = new LinkedHashMap<>();

    GoogleWebLogin(String clientId, String clientSecret) {
        this(clientId, clientSecret, TOKEN_ENDPOINT, Clock.systemUTC());
    }

    GoogleWebLogin(String clientId, String clientSecret, URI tokenEndpoint, Clock clock) {
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.tokenEndpoint = tokenEndpoint;
        this.clock = clock;
    }

    String clientId() {
        return clientId;
    }

    String clientSecret() {
        return clientSecret;
    }

    /** Starts a login; the caller must tie {@code state} to the browser with a cookie. */
    Started start(String redirectUri) {
        String state = WebSessions.randomToken();
        String nonce = WebSessions.randomToken();
        String verifier = WebSessions.randomToken();
        synchronized (open) {
            long now = clock.millis();
            open.values().removeIf(l -> l.expiresAtMillis() <= now);
            while (open.size() >= MAX_OPEN_LOGINS) open.remove(open.keySet().iterator().next());
            open.put(state, new OpenLogin(nonce, verifier, now + LOGIN_TTL.toMillis()));
        }
        Map<String, String> q = new LinkedHashMap<>();
        q.put("client_id", clientId);
        q.put("redirect_uri", redirectUri);
        q.put("response_type", "code");
        q.put("scope", SCOPES);
        q.put("access_type", "offline");
        q.put("prompt", "consent select_account"); // consent: otherwise Google omits the refresh token
        q.put("state", state);
        q.put("nonce", nonce);
        q.put("code_challenge", WebSessions.sha256(verifier));
        q.put("code_challenge_method", "S256");
        return new Started(state, AUTH_ENDPOINT + "?" + form(q));
    }

    /** Finishes a login. Each state works once. */
    Result finish(String state, String code, String redirectUri) throws Exception {
        OpenLogin login;
        synchronized (open) {
            login = state == null ? null : open.remove(state);
        }
        if (login == null || login.expiresAtMillis() <= clock.millis()) {
            throw new IllegalStateException("login expired or unknown state");
        }
        Map<String, String> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("client_id", clientId);
        body.put("client_secret", clientSecret);
        body.put("redirect_uri", redirectUri);
        body.put("grant_type", "authorization_code");
        body.put("code_verifier", login.verifier());
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(tokenEndpoint)
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(body))).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            String reason;
            try {
                reason = mapper.readTree(response.body()).path("error").asText();
            } catch (Exception e) {
                reason = "unreadable answer";
            }
            throw new IllegalStateException("token endpoint answered " + response.statusCode() + " " + reason);
        }
        JsonNode json = mapper.readTree(response.body());
        Identity identity = identity(json.path("id_token").asText(), login.nonce());
        GoogleTokens tokens = new GoogleTokens(json.path("access_token").asText(),
                json.hasNonNull("refresh_token") ? json.get("refresh_token").asText() : null,
                clock.millis() + json.path("expires_in").asLong(3600) * 1000,
                json.path("scope").asText(""));
        return new Result(identity, tokens);
    }

    /**
     * Checks the ID token claims. Its signature need not be verified here: the token came straight
     * from Google's token endpoint over TLS (OpenID Connect Core 3.1.3.7, point 6).
     */
    private Identity identity(String idToken, String nonce) throws Exception {
        String[] parts = idToken.split("\\.");
        if (parts.length != 3) throw new IllegalStateException("no ID token");
        JsonNode c = mapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
        String issuer = c.path("iss").asText();
        if (!issuer.equals("https://accounts.google.com") && !issuer.equals("accounts.google.com")) {
            throw new IllegalStateException("ID token from a wrong issuer");
        }
        if (!clientId.equals(c.path("aud").asText())) throw new IllegalStateException("ID token for another app");
        if (!nonce.equals(c.path("nonce").asText())) throw new IllegalStateException("ID token nonce mismatch");
        if (c.path("exp").asLong() * 1000 <= clock.millis()) throw new IllegalStateException("ID token expired");
        if (!c.path("email_verified").asBoolean(false)) throw new IllegalStateException("e-mail not verified");
        String subject = c.path("sub").asText();
        if (!subject.matches("[0-9]{1,64}")) throw new IllegalStateException("unexpected subject");
        return new Identity(subject, c.path("email").asText(), c.path("name").asText(""));
    }

    private static String form(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
