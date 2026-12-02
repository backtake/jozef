package com.jozef.google.auth;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class GoogleAuthServiceTest {

    @Test
    void toolTimeoutFiresBeforeTheHttpTimeoutSoASlowSendIsReportedAsUnknownNotFailed(@TempDir Path dir) {
        GoogleAuthService auth = new GoogleAuthService("id", "secret", new GoogleTokenStore(dir.resolve("t.json").toString()));
        auth.adoptTokens(new GoogleTokens("at", "rt", System.currentTimeMillis() + 3_600_000, ""));
        Duration http = auth.authorizedRequest("https://gmail.googleapis.com/").build().timeout().orElseThrow();

        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("src/main/resources/application.yml"));
        int toolSeconds = Integer.parseInt(yaml.getObject().get("jozef.agent.tool-timeout-seconds").toString());
        assertThat(http).isGreaterThan(Duration.ofSeconds(toolSeconds + 20)); // + a token refresh before the call
    }
}
