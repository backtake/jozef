package com.jozef.server;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ServerSettingsTest {

    private static ServerSettings from(Map<String, String> env) {
        return ServerSettings.fromEnv(env::get);
    }

    @Test
    void defaultsToThisComputerOnly() {
        ServerSettings s = from(Map.of());
        assertThat(s.publicUrl()).hasToString("http://localhost:8787");
        assertThat(s.isLocal()).isTrue();
        assertThat(s.mayLogIn("anyone@example.com")).isTrue();
    }

    @Test
    void publicAddressNeedsHttpsAndAListOfPeople() {
        assertThatThrownBy(() -> from(Map.of("JOZEF_SERVER_URL", "https://jozef.example.com")))
                .hasMessageContaining("JOZEF_SERVER_ALLOWED_EMAILS");
        assertThatThrownBy(() -> from(Map.of("JOZEF_SERVER_URL", "http://jozef.example.com",
                "JOZEF_SERVER_ALLOWED_EMAILS", "a@b.pl"))).hasMessageContaining("https");
        ServerSettings s = from(Map.of("JOZEF_SERVER_URL", "https://Jozef.example.com/",
                "JOZEF_SERVER_ALLOWED_EMAILS", "Ania@b.pl, jan@b.pl"));
        assertThat(s.authority()).isEqualTo("jozef.example.com");
        assertThat(s.isLocal()).isFalse();
        assertThat(s.mayLogIn("ania@B.pl")).isTrue();
        assertThat(s.mayLogIn("obcy@b.pl")).isFalse();
        assertThat(s.mayLogIn(null)).isFalse();
    }

    @Test
    void lookalikeLocalAddressesAreNotLocal() {
        assertThatThrownBy(() -> from(Map.of("JOZEF_SERVER_URL", "http://localhost.evil.com"))).hasMessageContaining("https");
        assertThatThrownBy(() -> from(Map.of("JOZEF_SERVER_URL", "https://a.pl/sciezka", "JOZEF_SERVER_ALLOWED_EMAILS", "a@b.pl")))
                .hasMessageContaining("bez ścieżki");
        assertThatThrownBy(() -> from(Map.of("JOZEF_SERVER_PORT", "abc"))).hasMessageContaining("JOZEF_SERVER_PORT");
    }
}
