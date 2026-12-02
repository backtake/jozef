package com.jozef.server;

import com.jozef.bootstrap.SingleInstance;
import com.jozef.configuration.JozefProperties;
import com.jozef.google.auth.GoogleCredentialsFile;
import com.jozef.llm.LLMCapability;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;

/**
 * Backend of the phone app, started with {@code --server} (see {@code jozef-serwer.cmd}).
 * Independent of the desktop Jozef: it has its own data directory and no PC tools, and both
 * can run at the same time.
 */
@Slf4j
public final class JozefServer {

    private JozefServer() {}

    /** Only binds application.yml; none of the desktop beans are created. */
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(JozefProperties.class)
    static class ServerConfiguration {}

    public static void run(String[] args) {
        try {
            start(args);
        } catch (java.net.BindException e) {
            fail("Port jest zajęty przez inny program. Ustaw inny w JOZEF_SERVER_PORT.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            fail(e.getMessage());
        } catch (Exception e) {
            log.error("Server failed to start", e);
            fail(e.toString());
        }
    }

    private static void fail(String message) {
        System.err.println("Serwer Jozefa nie wystartował: " + message);
        System.exit(1);
    }

    private static void start(String[] args) throws Exception {
        ServerSettings settings = ServerSettings.fromEnv(System::getenv);
        if (!SingleInstance.acquire(settings.dataDir().resolve("server.lock").toAbsolutePath())) {
            throw new IllegalStateException("już działa — otwórz " + settings.publicUrl());
        }
        WebServer.limitSlowClients();

        SpringApplication app = new SpringApplication(ServerConfiguration.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        ConfigurableApplicationContext context =
                app.run(Arrays.stream(args).filter(a -> !a.equals("--server")).toArray(String[]::new));
        JozefProperties props = context.getBean(JozefProperties.class);

        LLMCapability llm = new LLMCapability(props.llm());
        llm.initialize();
        GoogleWebLogin login = googleLogin(props);
        UserStore users = new UserStore(settings.dataDir().resolve("users"), login, llm.provider(), props,
                context.getEnvironment().getProperty("jozef.weather.city", ""));
        WebSessions sessions = new WebSessions(settings.dataDir().resolve("sessions.json"), Clock.systemUTC());
        WebServer server = new WebServer(settings, users, sessions, login);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "jozef-web-stop"));
        server.start();

        log.info("Serwer Jozefa działa: {} (model: {}, logowanie Google: {})", settings.publicUrl(),
                llm.provider().name(), login == null ? "nieskonfigurowane" : "włączone");
    }

    /** Env variables first, then the OAuth client for the web app, then the desktop one (fine for localhost). */
    private static GoogleWebLogin googleLogin(JozefProperties props) {
        String id = System.getenv("GOOGLE_CLIENT_ID");
        String secret = System.getenv("GOOGLE_CLIENT_SECRET");
        if (id != null && !id.isBlank() && secret != null && !secret.isBlank()) return new GoogleWebLogin(id, secret);
        GoogleCredentialsFile file = GoogleCredentialsFile.load(Path.of("data", "google-credentials-web.json").toString());
        if (file == null) file = GoogleCredentialsFile.load(props.google().credentialsFile());
        return file == null ? null : new GoogleWebLogin(file.clientId(), file.clientSecret());
    }
}
