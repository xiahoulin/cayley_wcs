package com.cayleywcs.auth;

import com.cayleywcs.config.SecurityConfig;
import com.cayleywcs.openapi.ApplicationTokenFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class JwksControllerTest {
    private static final String PATH = "/.well-known/jwks.json";
    private final AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, JwtAuthenticationFilter.class, JwtKeyConfiguration.class,
            JwtService.class, JwksController.class})
    static class App { }

    private MockMvc mvc(String mode, String directory, String kid) {
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "cayleywcs.auth.jwt-secret", UUID.randomUUID().toString(),
                "cayleywcs.auth.jwt-mode", mode, "cayleywcs.auth.jwt-key-dir", directory,
                "cayleywcs.auth.jwt-kid", kid)));
        context.addBeanFactoryPostProcessor(factory -> {
            // No token or storage dependencies. Discovery must bypass authentication even if sent a bearer.
            factory.registerSingleton("auth", new AuthService(null, null, null, null, 120, 1440,
                    null, LoginPolicy.standalone(), null, PasswordAttemptFixture.isolated()));
            factory.registerSingleton("applicationFilter", new ApplicationTokenFilter(null));
        });
        context.register(App.class);
        context.refresh();
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    @AfterEach void close() { context.close(); }

    @Test void disabledIs404WithoutAChallenge() throws Exception {
        mvc("HS256", "", "").perform(get(PATH)).andExpect(status().isNotFound()).andExpect(content().string(""));
    }

    @Test void discoveryIsAnExactAnonymousGetAndNeverPublishesPrivateMaterial(@TempDir Path dir) throws Exception {
        WcsTestKeys.create(dir);
        var mvc = mvc("PUBLISH", dir.toString(), "");
        var response = mvc.perform(get(PATH).header("Authorization", "Bearer ignored"))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith("application/json"))
                .andReturn().getResponse();
        var json = new ObjectMapper();
        var body = json.readTree(response.getContentAsByteArray());
        assertEquals(json.valueToTree(WcsTestKeys.rsa(dir, 0).jwks()), body);
        assertEquals(1, body.size());
        assertEquals(6, body.at("/keys/0").size());
        assertEquals(WcsTestKeys.KID, body.at("/keys/0/kid").asText());
        assertEquals("RS256", body.at("/keys/0/alg").asText());
        for (var other : java.util.List.of(post(PATH), head(PATH), get(PATH + "/"), get(PATH + "?kid=other"),
                get("/.well-known/other"), get("/.well-known/JWKS.json"), get("/.well-known/jwks.json/extra"))) {
            mvc.perform(other).andExpect(status().isUnauthorized());
        }
    }

    @Test void springWiresTheSamePublishedKeyIntoTheSigner(@TempDir Path dir) throws Exception {
        WcsTestKeys.create(dir);
        var mvc = mvc("RS256", dir.toString(), WcsTestKeys.KID);
        mvc.perform(get(PATH)).andExpect(status().isOk());
        var jwt = context.getBean(JwtService.class);
        String access = jwt.issue(new JwtUser(3L, "t3", "tester", "admin", 2L, 1L), 3, jwt.generateRefreshToken());
        assertTrue(jwt.parseSession(access).orElseThrow().rsaSigned());
        assertNotNull(WcsTestKeys.rsa(dir, 0).verify(access, java.time.Instant.now().getEpochSecond(), false));
    }
}
