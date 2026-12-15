package com.cayleywcs.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class LoginReleaseCheckTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMAND = "check-login-release";
    private static final String SECRET = "CAYLEYWCS_JWT_SECRET";
    private static final String MOUNT = "/run/cayleywcs-jwt";
    private final ObjectNode input = JSON.createObjectNode().put("service","backend").putNull("previous");
    private final ObjectNode services = input.putObject("model").putObject("services");
    private final ObjectNode backend = services.putObject("backend");
    private final ObjectNode env = backend.putObject("environment").put(SECRET, UUID.randomUUID().toString());
    private final ArrayNode volumes = backend.putArray("volumes");

    private static String execute(boolean ok, byte[] bytes, String... args) {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        int status = LoginReleaseCheck.run(args, new ByteArrayInputStream(bytes),
                new PrintStream(output), new PrintStream(errors));
        String line = output.toString(StandardCharsets.UTF_8);
        if (ok) {
            assertEquals(0, status);
            assertEquals(0, errors.size());
            assertTrue(line.endsWith("\n"));
            assertEquals(1, line.lines().count());
        } else {
            assertNotEquals(0, status);
            assertTrue(line.isEmpty());
            assertEquals("WCS login release check failed" + System.lineSeparator(),
                    errors.toString(StandardCharsets.UTF_8));
        }
        return line;
    }

    private void invalid() { execute(false, input.toString().getBytes(StandardCharsets.UTF_8), COMMAND); }
    private ObjectNode valid() throws Exception {
        String line = execute(true, JSON.writeValueAsBytes(input), COMMAND);
        assertFalse(line.contains(env.path(SECRET).asText()));
        var result = (ObjectNode) JSON.readTree(line);
        assertEquals(5, result.size());
        for (var key : List.of("policy_version","auth_mode","binding_hash","local_epoch","sso_epoch"))
            assertTrue(result.has(key));
        return result;
    }

    @Test void forcedSignInPreviewRequiresAnExplicitMatchingVersionAndUnchangedBinding() throws Exception {
        LoginPolicyTest.values().forEach(env::put);
        env.put("AUTH_REAUTH_VERSION","0");
        var first = valid();
        env.put("AUTH_POLICY_VERSION","2");
        env.put("AUTH_REAUTH_VERSION","2");
        invalid();
        input.set("previous",first);
        env.remove("AUTH_MODE");
        invalid();
        env.put("AUTH_MODE","SSO_ONLY");
        invalid();
        env.put("AUTH_MODE","HYBRID");
        for (String invalid : List.of("","00","02","1","3"," 2")) {
            env.put("AUTH_REAUTH_VERSION",invalid);
            invalid();
        }
        env.put("AUTH_REAUTH_VERSION","2");
        var forced = valid();
        assertEquals(first.get("binding_hash"),forced.get("binding_hash"));
        for (String key : List.of("policy_version","local_epoch","sso_epoch")) {
            assertEquals(2,forced.get(key).asInt());
        }
        input.set("previous",forced);
        assertEquals(forced,valid());
        env.put("AUTH_POLICY_VERSION","3");
        invalid();
        env.put("AUTH_REAUTH_VERSION","3");
        env.put("KEYCLOAK_CLIENT_ID","different");
        invalid();
    }

    @Test void processPropertiesAndUnsetComposeVariablesCannotChangeTheDecision() throws Exception {
        var prior = System.getProperty("AUTH_MODE");
        try {
            System.setProperty("AUTH_MODE", "SSO_ONLY");
            env.putNull("AUTH_MODE").putNull("AUTH_POLICY_VERSION");
            var first = valid();
            assertEquals("LOCAL", first.get("auth_mode").asText());
            assertEquals(1, first.get("policy_version").asLong());
            assertEquals(LoginPolicyLedger.NO_BINDING, first.get("binding_hash").asText());
            assertEquals(0, first.get("local_epoch").asLong());
            assertEquals(1, first.get("sso_epoch").asLong());
            input.set("previous", first);
            assertEquals(first, valid());
            env.put("AUTH_MODE", "");
            invalid();
            env.putNull("AUTH_MODE").put("AUTH_POLICY_VERSION", "2");
            invalid();
        } finally {
            if (prior == null) System.clearProperty("AUTH_MODE");
            else System.setProperty("AUTH_MODE", prior);
        }
    }

    @Test void realPolicyBindingAndEpochTransitionsAreReproducedWithoutWritingALedger() throws Exception {
        var first = valid();
        input.set("previous", first);
        LoginPolicyTest.values().forEach(env::put);
        invalid();
        env.put("AUTH_POLICY_VERSION","3");
        invalid();
        env.put("AUTH_POLICY_VERSION","2");
        var hybrid = valid();
        assertEquals(LoginPolicy.from(LoginPolicyTest.values()).fingerprint(), hybrid.path("binding_hash").asText());
        input.set("previous", hybrid);
        assertEquals(hybrid, valid());
        env.put("KEYCLOAK_CLIENT_ID","another-client");
        invalid();
        env.put("KEYCLOAK_CLIENT_ID","wcs-web").put("AUTH_MODE","SSO_ONLY").put("AUTH_POLICY_VERSION","3");
        var only = valid();
        assertEquals(3, only.path("local_epoch").asLong());
        assertEquals(1, only.path("sso_epoch").asLong());
        input.set("previous", only);
        env.put("AUTH_POLICY_VERSION","2");
        invalid();
        env.put("AUTH_POLICY_VERSION","4").put("AUTH_MODE","HYBRID");
        var reopened = valid();
        assertEquals(3, reopened.path("local_epoch").asLong());
        assertEquals(1, reopened.path("sso_epoch").asLong());
        input.set("previous", reopened);
        env.put("AUTH_POLICY_VERSION","5").put("KEYCLOAK_CLIENT_ID","another-client");
        assertEquals(5, valid().path("sso_epoch").asLong());
    }

    @Test void requiredEnvelopeHistoryTypesAndServiceAreStrict() throws Exception {
        ObjectNode prior = valid();
        input.remove("previous");
        invalid();
        input.putNull("previous").put("service","frontend");
        services.putObject("frontend").set("environment", env.deepCopy());
        invalid();
        input.put("service","backend").put("extra",true);
        invalid();
        input.remove("extra");
        for (ObjectNode bad : List.of(prior.deepCopy().put("extra",1), prior.deepCopy().put("policy_version","1"),
                prior.deepCopy().put("local_epoch",false), prior.deepCopy().put("policy_version",1.0),
                prior.deepCopy().put("local_epoch",-1), prior.deepCopy().put("sso_epoch",2),
                prior.deepCopy().put("binding_hash","z".repeat(64)), prior.deepCopy().put("sso_epoch",0),
                prior.deepCopy().put("binding_hash","f".repeat(64)), prior.deepCopy().put("auth_mode","OTHER"),
                prior.deepCopy().put("auth_mode","UNSET").put("policy_version",0).put("sso_epoch",0))) {
            input.set("previous",bad);
            invalid();
        }
        input.putNull("previous");
        env.put("AUTH_POLICY_VERSION",1);
        invalid();
        env.putNull("AUTH_POLICY_VERSION");
        backend.putArray("environment");
        invalid();
    }

    @Test void strictUtf8DuplicatesTrailingInputAndArgumentsNeverEchoDiagnostics() {
        assertTrue(LoginReleaseCheck.requested(new String[]{"--flag",COMMAND}));
        assertFalse(LoginReleaseCheck.requested(new String[]{"--spring.profiles.active=prod"}));
        byte[] bytes = input.toString().getBytes(StandardCharsets.UTF_8);
        execute(false, bytes);
        execute(false, bytes, COMMAND, "secret");
        execute(false, bytes, "--" + COMMAND);
        for (String malformed : List.of("", "null", "[]", "{} {}", input + "{}", input + " extra",
                "{\"service\":\"backend\"," + input.toString().substring(1), "\ufeff" + input)) {
            execute(false, malformed.getBytes(StandardCharsets.UTF_8), COMMAND);
        }
        bytes[bytes.length-4] = (byte)0xff;
        execute(false,bytes,COMMAND);
    }

    @Test void deliveryRejectsWeakIdentitySecretsAndInvalidWindows() {
        String good = env.path(SECRET).asText();
        env.remove(SECRET);
        invalid();
        for (String malformed : List.of("", " ", "a".repeat(64), "aB".repeat(23),
                "local-cayleywcs-development-secret-change-me", "short-identity-secret")) {
            env.put(SECRET,malformed);
            invalid();
        }
        env.put(SECRET,good);
        for (String key : List.of("CAYLEYWCS_JWT_MODE", "CAYLEYWCS_JWT_HS_ACCEPT_UNTIL",
                "CAYLEYWCS_AUTH_LEGACY_ACCESS_UNTIL", "CAYLEYWCS_REFRESH_TOKEN_MINUTES", "AUTH_POLICY_VERSION")) {
            for (String value : List.of("", "-1", "01", "2.0")) {
                env.put(key,value);
                invalid();
            }
            env.remove(key);
        }
        env.put("CAYLEYWCS_ACCESS_TOKEN_MINUTES","120").put("CAYLEYWCS_REFRESH_TOKEN_MINUTES","120");
        invalid();
    }

    @Test void bothLocalAndSsoBrowserSettingsHaveToWork() throws Exception {
        env.put("CAYLEYWCS_BROWSER_ORIGIN","http://example.test");
        invalid();
        env.put("CAYLEYWCS_BROWSER_ORIGIN","");
        var args = services.putObject("frontend").putObject("build").putObject("args");
        args.put("VITE_BROWSER_SESSION_V2","true");
        invalid();
        args.put("VITE_BROWSER_SESSION_V2","false");
        valid();
        LoginPolicyTest.values().forEach(env::put);
        args.put("VITE_BROWSER_SESSION_V2","true");
        valid();
        env.put("CAYLEYWCS_BROWSER_ORIGIN","https://other.example.test");
        invalid();
    }

    @Test void signingUsesOnlyTheExactReadOnlyHostBindAndChecksTheActualKeyPair(@TempDir Path directory)
            throws Exception {
        WcsTestKeys.create(directory);
        var mount = volumes.addObject().put("type","bind").put("source",directory.toString())
                .put("target",MOUNT).put("read_only",true);
        valid(); // HS mode ignores the disabled placeholder bind.
        env.put("CAYLEYWCS_JWT_MODE","PUBLISH").put("CAYLEYWCS_JWT_KEY_DIR",MOUNT);
        valid();
        env.put("CAYLEYWCS_JWT_MODE","RS256");
        invalid();
        env.put("CAYLEYWCS_JWT_KID", WcsTestKeys.KID);
        valid();
        env.put("CAYLEYWCS_JWT_HS_ACCEPT_UNTIL",Long.toString(Instant.now().getEpochSecond()+31L*86400));
        invalid();
        env.put("CAYLEYWCS_JWT_HS_ACCEPT_UNTIL","1");
        valid();
        env.put("CAYLEYWCS_JWT_KEY_DIR",directory.toString());
        invalid();
        env.put("CAYLEYWCS_JWT_KEY_DIR",MOUNT);
        mount.put("read_only",false);
        invalid();
        mount.put("read_only","true");
        invalid();
        mount.put("read_only",true).put("type","volume");
        invalid();
        mount.put("type","bind").put("source","relative");
        invalid();
        mount.put("source",directory.toString()).put("target","/run/other");
        invalid();
        mount.put("target",MOUNT);
        volumes.add(mount.deepCopy());
        invalid();
        volumes.remove(1);
        volumes.add(mount.deepCopy().put("target",MOUNT+"/wcs-verify.key.pem"));
        invalid();
        volumes.remove(1);
        var other = Files.createDirectory(directory.resolve("other"));
        WcsTestKeys.create(other);
        var privateFile = directory.resolve(WcsTestKeys.KID + ".key.pem");
        Files.write(privateFile, Files.readAllBytes(other.resolve(privateFile.getFileName())));
        invalid();
        Files.delete(privateFile);
        invalid();
    }
}
