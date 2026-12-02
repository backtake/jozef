package com.jozef.server;

import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Server settings, read from environment variables.
 *
 * <ul>
 *   <li>{@code JOZEF_SERVER_PORT} — loopback port (default 8787)</li>
 *   <li>{@code JOZEF_SERVER_URL} — the address people open, e.g. {@code https://jozef.example.com};
 *       default {@code http://localhost:PORT}. The server itself listens on loopback only, so a
 *       public address always goes through an HTTPS proxy or tunnel.</li>
 *   <li>{@code JOZEF_SERVER_ALLOWED_EMAILS} — comma-separated Google accounts that may sign in.
 *       Required for any address other than localhost.</li>
 * </ul>
 */
public record ServerSettings(int port, URI publicUrl, Set<String> allowedEmails, Path dataDir) {

    public static final int DEFAULT_PORT = 8787;

    public ServerSettings {
        allowedEmails = allowedEmails.stream().map(e -> e.trim().toLowerCase(Locale.ROOT))
                .filter(e -> !e.isEmpty()).collect(Collectors.toUnmodifiableSet());
        String scheme = publicUrl.getScheme();
        if (publicUrl.getHost() == null || !("https".equals(scheme) || "http".equals(scheme))
                || (publicUrl.getRawPath() != null && !publicUrl.getRawPath().isEmpty())
                || publicUrl.getRawQuery() != null || publicUrl.getRawUserInfo() != null) {
            throw new IllegalArgumentException("JOZEF_SERVER_URL musi mieć postać https://adres (bez ścieżki), a jest: " + publicUrl);
        }
        if (!isLocalHost(publicUrl.getHost())) {
            if (!"https".equals(scheme)) {
                throw new IllegalArgumentException("Adres inny niż localhost musi zaczynać się od https:// — jest: " + publicUrl);
            }
            if (allowedEmails.isEmpty()) {
                throw new IllegalArgumentException("Adres " + publicUrl + " jest dostępny spoza tego komputera, więc ustaw "
                        + "JOZEF_SERVER_ALLOWED_EMAILS (adresy Google, które mogą się zalogować).");
            }
        }
    }

    public static ServerSettings fromEnv(Function<String, String> env) {
        String rawPort = env.apply("JOZEF_SERVER_PORT");
        int port;
        try {
            port = blank(rawPort) ? DEFAULT_PORT : Integer.parseInt(rawPort.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("JOZEF_SERVER_PORT nie jest liczbą: " + rawPort);
        }
        String rawUrl = env.apply("JOZEF_SERVER_URL");
        String url = blank(rawUrl) ? "http://localhost:" + port
                : rawUrl.trim().replaceAll("/+$", "").toLowerCase(Locale.ROOT);
        String emails = env.apply("JOZEF_SERVER_ALLOWED_EMAILS");
        return new ServerSettings(port, URI.create(url),
                blank(emails) ? Set.of() : Arrays.stream(emails.split("[,;]")).collect(Collectors.toSet()),
                Path.of("data", "server"));
    }

    /** Only reachable from this computer: the no-Google trial mode is allowed. */
    public boolean isLocal() {
        return isLocalHost(publicUrl.getHost());
    }

    public boolean isHttps() {
        return "https".equals(publicUrl.getScheme());
    }

    /** "host" or "host:port", as browsers send it in the Host header. */
    public String authority() {
        return publicUrl.getRawAuthority();
    }

    public boolean mayLogIn(String email) {
        if (allowedEmails.isEmpty()) return isLocal();
        return email != null && allowedEmails.contains(email.toLowerCase(Locale.ROOT));
    }

    private static boolean isLocalHost(String host) {
        return "localhost".equals(host) || "127.0.0.1".equals(host);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
