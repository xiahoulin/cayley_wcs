package com.cayleywcs.auth;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Site policy is set at startup. No request header, account or query parameter selects a tenant or issuer. */
@Component
public final class LoginPolicy implements SmartInitializingSingleton {
    static final String APP = "wcs";
    private static final String PREFIX = "CAYLEYWCS";
    private final String mode, issuer, client, redirect, origin, fingerprint;
    private final long tenant, version;
    private final boolean reauthenticate;
    private final LoginPolicyLedger ledger;
    private volatile LoginPolicyLedger.State active;

    @Autowired
    public LoginPolicy(Environment environment, LoginPolicyLedger ledger) {
        this(environment::getProperty, java.util.Objects.requireNonNull(ledger));
    }

    /** Pure configuration check for the preflight command. It must never advance the ledger. */
    public LoginPolicy(Environment environment) {
        this(environment::getProperty, null);
    }

    public static LoginPolicy standalone() { return from(Map.of()); }
    public static LoginPolicy from(Map<String,String> values) { return new LoginPolicy(values::get, null); }

    private LoginPolicy(Function<String,String> lookup, LoginPolicyLedger ledger) {
        this.ledger = ledger;
        String number = lookup.apply("AUTH_POLICY_VERSION");
        if (number == null) number = "1";
        if (!number.matches("[1-9][0-9]{0,15}")) throw invalid();
        version = Long.parseLong(number);
        String requested = lookup.apply("AUTH_MODE");
        if (version > LoginPolicyLedger.MAX_VERSION || (version > 1 && requested == null)) throw invalid();
        // Match the canonical policy number exactly. An empty or stale override must fail startup.
        String reauth = lookup.apply("AUTH_REAUTH_VERSION");
        reauthenticate = reauth != null && !"0".equals(reauth);
        if (reauthenticate && (version <= 1 || !number.equals(reauth))) throw invalid();
        mode = requested==null ? "LOCAL" : requested;
        if (!Set.of("LOCAL","HYBRID","SSO_ONLY").contains(mode)) throw invalid();
        String previous = get(lookup,PREFIX+"_KEYCLOAK_ENABLED");
        if (!previous.isEmpty() && !previous.equalsIgnoreCase(Boolean.toString(configuredSso()))) throw invalid();
        String legacy = get(lookup,PREFIX+"_KEYCLOAK_ISSUER_URI");
        String configured = get(lookup,"KEYCLOAK_ISSUER_URI");
        if (!legacy.isEmpty() && !configured.isEmpty() && !legacy.equals(configured)) throw invalid();
        issuer = configured.isEmpty() ? legacy : configured;
        client = get(lookup,"KEYCLOAK_CLIENT_ID");
        origin = get(lookup,PREFIX+"_BROWSER_ORIGIN");
        redirect = get(lookup,"KEYCLOAK_REDIRECT_URI");
        String id = lookup.apply("KEYCLOAK_TENANT_ID");
        if (id==null) id="1";
        if (!id.matches("[1-9][0-9]{0,15}")) throw invalid();
        tenant = Long.parseLong(id);
        if (tenant>9007199254740991L || ("rm".equals(APP) && tenant!=1)) throw invalid();
        if (configuredSso()) {
            URI realm = https(issuer);
            if (!realm.getRawPath().matches("(?:/[A-Za-z0-9._~-]+)*/realms/[A-Za-z0-9._~-]+")
                    || !client.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) throw invalid();
            URI callback = https(redirect);
            if (!origin.equals("https://"+callback.getRawAuthority())
                    || !callback.getRawPath().matches("/[A-Za-z0-9._~/-]*")) throw invalid();
        }
        fingerprint = digest(String.join("\n",APP,issuer,client,redirect,id));
    }

    private static String digest(String binding) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(binding.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException unavailable) { throw invalid(); }
    }

    private static String get(Function<String,String> lookup,String key) {
        String value = lookup.apply(key);
        return value==null ? "" : value;
    }
    private static URI https(String raw) {
        URI uri;
        try { uri = URI.create(raw); }
        catch (IllegalArgumentException ignored) { throw invalid(); }
        if (raw.length()>512 || !"https".equals(uri.getScheme()) || uri.getHost()==null ||
                uri.getPort()==0 || uri.getPort()>65535 || uri.getRawAuthority().endsWith(":") ||
                uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null ||
                raw.contains("%") || uri.getRawPath().contains("//") ||
                !uri.normalize().equals(uri)) throw invalid();
        return uri;
    }
    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid business login policy");
    }
    @Override
    public void afterSingletonsInstantiated() {
        if (ledger != null) {
            active = ledger.activate(version, mode, configuredBinding(), reauthenticate);
        }
    }

    private String configuredBinding() {
        return configuredSso() ? fingerprint : LoginPolicyLedger.NO_BINDING;
    }

    LoginPolicyLedger.State preview(LoginPolicyLedger.State previous) {
        return previous.next(version, mode, configuredBinding(), reauthenticate);
    }

    boolean configuredSso() { return !"LOCAL".equals(mode); }

    private boolean current() {
        if (ledger == null) return true;
        var snapshot = active;
        try {
            return snapshot != null && ledger.current(snapshot);
        } catch (org.springframework.dao.DataAccessException | IllegalStateException unavailable) {
            // The same sanitized 503 contract covers HTTP, browser refresh and WS handshakes.
            throw new SessionUnavailableException();
        }
    }

    // A stale process keeps its original snapshot and can never mint for a new generation.
    public long localEpoch() {
        if (ledger == null) return 0;
        var snapshot = active;
        if (snapshot == null) throw invalid();
        return snapshot.localEpoch();
    }

    public boolean local() { return !"SSO_ONLY".equals(mode) && current(); }
    public boolean sso() { return configuredSso() && current(); }
    public String mode() { return mode; }
    public String issuer() { return issuer; }
    public String clientId() { return client; }
    public String redirectUri() { return redirect; }
    public String origin() { return origin; }
    public long tenantId() { return tenant; }
    public String fingerprint() {
        var snapshot = active;
        if (ledger != null && snapshot == null) throw invalid();
        if (snapshot == null || snapshot.ssoEpoch() == 0) return fingerprint;
        return digest(fingerprint + "\nsso:" + snapshot.ssoEpoch());
    }
    public Map<String,Object> options() {
        if (!current()) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Login policy superseded");
        return Map.of("mode",mode,"local",!"SSO_ONLY".equals(mode),"sso",configuredSso());
    }
}
