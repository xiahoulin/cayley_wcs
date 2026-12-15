package com.cayleywcs.auth;

import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;

/** Exercise the entire V2 login, rotation, logout, WS, activity and account-revision suite in RSA-only mode. */
class RsaBrowserAuthIntegrationTest extends BrowserAuthIntegrationTest {
    private static BusinessJwtKeys keys;

    @BeforeAll static void createKeys(@TempDir Path directory) throws Exception {
        WcsTestKeys.create(directory);
        keys = WcsTestKeys.rsa(directory, 0);
    }

    @Override JwtService signingService() {
        return new JwtService(UUID.randomUUID().toString(), keys);
    }
}
