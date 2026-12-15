package com.cayleywcs.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The database, not the login token, decides which policy is current.
 * A booting node never resets an existing ledger or recreates a lost row.
 */
@Component
@DependsOnDatabaseInitialization
public class LoginPolicyLedger {
    static final String NO_BINDING = "0".repeat(64);
    static final long MAX_VERSION = 9007199254740991L;
    private final JdbcTemplate jdbc;

    public LoginPolicyLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record State(long version, String mode, String binding, long localEpoch, long ssoEpoch) {
        State {
            if (version < 0 || version > MAX_VERSION || mode == null || binding == null
                    || !binding.matches("[a-f0-9]{64}") || localEpoch < 0 || localEpoch > version
                    || ssoEpoch < 0 || ssoEpoch > version) throw conflict();
            boolean valid = switch (mode) {
                case "UNSET" -> version == 0 && NO_BINDING.equals(binding);
                case "LOCAL" -> version > 0 && NO_BINDING.equals(binding) && ssoEpoch > 0;
                case "HYBRID" -> version > 0 && !NO_BINDING.equals(binding);
                case "SSO_ONLY" -> version > 0 && !NO_BINDING.equals(binding) && localEpoch > 0;
                default -> false;
            };
            if (!valid) throw conflict();
        }

        State next(long requested, String target, String hash, boolean reauthenticate) {
            if (reauthenticate) {
                // A forced sign-in is a separate release. Only a peer of that exact release can replay it.
                if (version == 0 || requested <= 1 || !mode.equals(target) || !binding.equals(hash)) throw conflict();
                if (requested == version && localEpoch == version && ssoEpoch == version) return this;
                if (requested != version + 1) throw conflict();
                return new State(requested, mode, binding, requested, requested);
            }
            if (requested == version && version > 0 && mode.equals(target) && binding.equals(hash)) return this;
            if (requested != version + 1 || target == null || hash == null) throw conflict();
            // Revocation generations survive a return to the same mode or issuer.
            // An unchanged source keeps its old generation when the other source changes.
            boolean disableLocal = "SSO_ONLY".equals(target) && !"SSO_ONLY".equals(mode);
            boolean disableSso = "LOCAL".equals(target) && !"LOCAL".equals(mode);
            boolean replaceBinding = !NO_BINDING.equals(binding) && !binding.equals(hash);
            return new State(requested, target, hash,
                    disableLocal ? requested : localEpoch,
                    disableSso || replaceBinding ? requested : ssoEpoch);
        }
    }

    private static IllegalStateException conflict() {
        return new IllegalStateException("Business login policy conflict. Check AUTH_POLICY_VERSION and deployed policy");
    }

    private static State row(ResultSet rs, int index) throws SQLException {
        return new State(rs.getLong("policy_version"), rs.getString("auth_mode"), rs.getString("binding_hash"),
                rs.getLong("local_epoch"), rs.getLong("sso_epoch"));
    }

    /** Serialize simultaneous boots. An identical peer never advances either generation. */
    @Transactional
    public State activate(long version, String mode, String binding) {
        return activate(version, mode, binding, false);
    }

    @Transactional
    public State activate(long version, String mode, String binding, boolean reauthenticate) {
        var old = jdbc.queryForObject("select policy_version,auth_mode,binding_hash,local_epoch,sso_epoch "
                + "from wcs_login_policy where singleton_id=1 for update", LoginPolicyLedger::row);
        if (old == null) throw conflict();
        var active = old.next(version, mode, binding, reauthenticate);
        if (active != old && jdbc.update("update wcs_login_policy set policy_version=?,auth_mode=?,binding_hash=?,"
                + "local_epoch=?,sso_epoch=?,changed_at=current_timestamp where singleton_id=1 and policy_version=?",
                active.version(),active.mode(),active.binding(),active.localEpoch(),active.ssoEpoch(),old.version()) != 1) {
            throw conflict();
        }
        return active;
    }

    /** No positive cache. Once the transaction commits a superseded node cannot keep authenticating. */
    public boolean current(State expected) {
        return expected.equals(jdbc.queryForObject("select policy_version,auth_mode,binding_hash,local_epoch,sso_epoch "
                + "from wcs_login_policy where singleton_id=1", LoginPolicyLedger::row));
    }
}
