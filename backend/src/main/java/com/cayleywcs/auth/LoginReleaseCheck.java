package com.cayleywcs.auth;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Offline delivery gate. Only a rendered service model, the last committed policy and local key files are inputs. */
public final class LoginReleaseCheck {
    private static final String COMMAND = "check-login-release";
    private static final String MOUNT = "/run/cayleywcs-jwt";
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    private LoginReleaseCheck() {}

    public static boolean requested(String[] args) {
        for (String arg : args) {
            String name = arg.toLowerCase(Locale.ROOT);
            if (name.startsWith(COMMAND) || name.startsWith("--" + COMMAND)) return true;
        }
        return false;
    }

    public static int run(String[] args, InputStream input, PrintStream output, PrintStream error) {
        try {
            require(args.length == 1 && COMMAND.equals(args[0]));
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            require(bytes.length <= MAX_BYTES);
            String document = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            LoginPolicyLedger.State state = candidate(json.readTree(document));
            byte[] line = json.writeValueAsBytes(json.createObjectNode()
                    .put("policy_version", state.version()).put("auth_mode", state.mode())
                    .put("binding_hash", state.binding()).put("local_epoch", state.localEpoch())
                    .put("sso_epoch", state.ssoEpoch()));
            output.write(line);
            output.write('\n');
            output.flush();
            return output.checkError() ? 2 : 0;
        } catch (Exception invalid) {
            // Never expose payloads, parser diagnostics, key paths or exception messages.
            error.println("WCS login release check failed");
            return 2;
        }
    }

    private static LoginPolicyLedger.State candidate(JsonNode input) {
        require(input.isObject() && input.size() == 3 && input.has("previous")
                && "backend".equals(text(input.path("service"))));
        JsonNode services = input.path("model").path("services");
        JsonNode backend = services.path("backend");
        Map<String, String> env = environment(backend.path("environment"));
        var policy = LoginPolicy.from(env);
        BrowserSessions.validateOrigin(policy.origin());
        var browser = services.path("frontend").path("build").path("args").path("VITE_BROWSER_SESSION_V2");
        if (!browser.isMissingNode() && !browser.isNull()) {
            String option = text(browser);
            require("false".equals(option) || "true".equals(option) && !policy.origin().isEmpty());
        }
        validateSigning(backend, env);
        return policy.preview(previous(input.get("previous")));
    }

    private static Map<String, String> environment(JsonNode rendered) {
        require(rendered.isObject());
        var values = new HashMap<String, String>();
        rendered.fields().forEachRemaining(field -> {
            // Compose emits JSON null for a pass-through variable that was never supplied.
            if (!field.getValue().isNull()) values.put(field.getKey(), text(field.getValue()));
        });
        return values;
    }

    private static LoginPolicyLedger.State previous(JsonNode prior) {
        if (prior.isNull()) return new LoginPolicyLedger.State(0, "UNSET", LoginPolicyLedger.NO_BINDING, 0, 0);
        require(prior.isObject() && prior.size() == 5);
        var state = new LoginPolicyLedger.State(number(prior.path("policy_version")), text(prior.path("auth_mode")),
                text(prior.path("binding_hash")), number(prior.path("local_epoch")), number(prior.path("sso_epoch")));
        // Explicit null is the only first-install marker. State validates all persisted fields.
        require(state.version() > 0);
        return state;
    }

    private static void validateSigning(JsonNode backend, Map<String, String> env) {
        // WCS also derives the login/role revision HMAC from this secret in strict RSA mode.
        String secret = env.getOrDefault("CAYLEYWCS_JWT_SECRET", "");
        String normalized = secret.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        require(JwtService.validIdentitySecret(secret.strip()) && !normalized.contains("changeme")
                && !normalized.contains("replaceme") && secret.codePoints().distinct().limit(4).count() >= 4);
        String mode = env.getOrDefault("CAYLEYWCS_JWT_MODE", "HS256");
        String directory = env.getOrDefault("CAYLEYWCS_JWT_KEY_DIR", "");
        String kid = env.getOrDefault("CAYLEYWCS_JWT_KID", "");
        long until = seconds(env.getOrDefault("CAYLEYWCS_JWT_HS_ACCEPT_UNTIL", "0"));
        seconds(env.getOrDefault("CAYLEYWCS_AUTH_LEGACY_ACCESS_UNTIL", "0"));
        int access = minutes(env.getOrDefault("CAYLEYWCS_ACCESS_TOKEN_MINUTES", "120"));
        require(minutes(env.getOrDefault("CAYLEYWCS_REFRESH_TOKEN_MINUTES", "1440")) > access);
        if (!"HS256".equals(mode)) {
            require(MOUNT.equals(directory) && ("PUBLISH".equals(mode) || "RS256".equals(mode)));
            directory = keyDirectory(backend.path("volumes"));
        }
        BusinessJwtKeys.load("wcs", mode, directory, kid, until);
    }

    private static String keyDirectory(JsonNode mounts) {
        require(mounts.isArray());
        String source = null;
        for (JsonNode mount : mounts) {
            String target = text(mount.path("target"));
            require(target.startsWith("/") && !target.contains("\\") && !target.contains("//")
                    && !(target + "/").contains("/../") && !(target + "/").contains("/./"));
            if (!target.equals(MOUNT)) {
                // A nested bind must not replace a file validated on the host.
                require(!target.startsWith(MOUNT + "/") && !MOUNT.startsWith(target + "/")
                        && !target.equals("/") && !target.endsWith("/"));
                continue;
            }
            require(source == null && "bind".equals(text(mount.path("type")))
                    && mount.path("read_only").isBoolean() && mount.path("read_only").booleanValue());
            source = text(mount.path("source"));
        }
        require(source != null && !source.startsWith("\\\\") && !source.startsWith("//"));
        Path root = Path.of(source);
        require(root.isAbsolute() && root.equals(root.normalize()) && root.getParent() != null);
        Path current = root.getRoot();
        for (Path part : root) {
            current = current.resolve(part);
            require(Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS));
        }
        return root.toString();
    }

    private static long seconds(String value) {
        require(value.matches("0|[1-9][0-9]{0,18}"));
        return Long.parseLong(value);
    }

    private static int minutes(String value) {
        require(value.matches("[1-9][0-9]{0,9}"));
        return Integer.parseInt(value);
    }

    private static long number(JsonNode field) {
        require(field.isIntegralNumber() && field.canConvertToLong());
        return field.longValue();
    }

    private static String text(JsonNode field) {
        require(field.isTextual() && field.textValue().indexOf(0) < 0
                && StandardCharsets.UTF_8.newEncoder().canEncode(field.textValue()));
        return field.textValue();
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException();
    }
}
