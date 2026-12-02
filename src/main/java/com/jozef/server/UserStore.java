package com.jozef.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jozef.configuration.JozefProperties;
import com.jozef.core.util.AtomicFiles;
import com.jozef.google.auth.GoogleAuthService;
import com.jozef.google.auth.GoogleTokenStore;
import com.jozef.google.auth.GoogleTokens;
import com.jozef.llm.LLMProvider;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Users of the server, one directory each: {@code users/<id>/{profile,session,memory,google-tokens}.json}. */
@Slf4j
final class UserStore {

    static final String DEMO_ID = "demo";

    record Profile(String id, String email, String name) {
        boolean demo() {
            return DEMO_ID.equals(id);
        }
    }

    record User(Profile profile, UserAssistant assistant) {}

    private final Path root;
    private final GoogleWebLogin login;
    private final LLMProvider llm;
    private final JozefProperties props;
    private final String weatherCity;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, User> loaded = new HashMap<>();

    UserStore(Path root, GoogleWebLogin login, LLMProvider llm, JozefProperties props, String weatherCity) {
        this.root = root;
        this.login = login;
        this.llm = llm;
        this.props = props;
        this.weatherCity = weatherCity;
    }

    synchronized User demo() throws IOException {
        return loadOrCreate(new Profile(DEMO_ID, "", ""));
    }

    /** Not synchronized: storing tokens may wait for a running refresh, which must not hold up other users. */
    User signedIn(GoogleWebLogin.Identity who, GoogleTokens tokens) throws IOException {
        User user = loadOrCreate(new Profile("g" + who.subject(), who.email(), who.name()));
        user.assistant().google().adoptTokens(tokens);
        return user;
    }

    /** A known user, or {@code null}. */
    synchronized User find(String id) {
        User user = loaded.get(id);
        if (user != null) return user;
        if (id == null || !id.matches("demo|g[0-9]{1,64}")) return null;
        Path file = root.resolve(id).resolve("profile.json");
        if (!Files.exists(file)) return null;
        if (!DEMO_ID.equals(id) && login == null) return null; // Google credentials were removed
        try {
            return load(mapper.readValue(file.toFile(), Profile.class));
        } catch (IOException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
            return null;
        }
    }

    private synchronized User loadOrCreate(Profile profile) throws IOException {
        User known = find(profile.id());
        if (known != null && known.profile().equals(profile)) return known;
        AtomicFiles.write(root.resolve(profile.id()).resolve("profile.json"), profile, mapper);
        if (known != null) { // renamed account: keep the running assistant
            User updated = new User(profile, known.assistant());
            loaded.put(profile.id(), updated);
            return updated;
        }
        return load(profile);
    }

    private User load(Profile profile) {
        Path dir = root.resolve(profile.id());
        GoogleAuthService google = profile.demo() ? null
                : new GoogleAuthService(login.clientId(), login.clientSecret(),
                new GoogleTokenStore(dir.resolve("google-tokens.json").toString()));
        User user = new User(profile, new UserAssistant(dir, profile, google, llm, props, weatherCity));
        loaded.put(profile.id(), user);
        return user;
    }
}
