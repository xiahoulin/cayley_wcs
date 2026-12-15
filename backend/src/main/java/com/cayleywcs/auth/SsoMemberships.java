package com.cayleywcs.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** A Keycloak name is only a display hint. Only the approved WCS account supplies roles and permissions. */
@Repository
public class SsoMemberships {
    public record Member(long id, long version, @JsonProperty("user_id") Long userId, String status,
                         String issuer, String subject, String username) {
        boolean bound() { return "BOUND".equals(status) && userId != null; }
    }

    private static final String SITE = """
            select id, version, user_id, status, issuer, subject, username
            from wcs_sso_member where tenant_id = ? and issuer = ?
            """;
    private static final RowMapper<Member> MEMBER = (rs, index) -> new Member(rs.getLong("id"),
            rs.getLong("version"), rs.getObject("user_id", Long.class), rs.getString("status"),
            rs.getString("issuer"), rs.getString("subject"), rs.getString("username"));
    private final LoginPolicy policy;
    private final JdbcTemplate jdbc;

    public SsoMemberships(LoginPolicy policy, JdbcTemplate jdbc) {
        this.policy = policy;
        this.jdbc = jdbc;
    }

    private static BrowserSessions.Failure denied() { return new BrowserSessions.Failure(403, "sso_denied"); }
    private static BrowserSessions.Failure changed() { return new BrowserSessions.Failure(409, "member_changed"); }

    @Transactional
    public Member arrive(OidcLogin.Identity identity) {
        if (!policy.sso() || identity.tenantId() != policy.tenantId()
                || !policy.issuer().equals(identity.issuer())) throw denied();
        try {
            jdbc.update("""
                    insert into wcs_sso_member (tenant_id, issuer, subject, username)
                    values (?, ?, ?, ?) on conflict do nothing
                    """, policy.tenantId(), policy.issuer(), identity.subject(), identity.username());
            var row = jdbc.queryForObject(SITE + " and subject = ?", MEMBER,
                    policy.tenantId(), policy.issuer(), identity.subject());
            if (row == null || "DISABLED".equals(row.status())) throw denied();
            return row;
        } catch (DataAccessException failure) {
            throw new SessionUnavailableException();
        }
    }

    boolean current(BrowserSessions.Key key) {
        if (!policy.sso() || key.tenantId() != policy.tenantId() || key.sso() == null) return false;
        try {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    select exists (select 1 from wcs_sso_member
                    where tenant_id = ? and issuer = ? and id = ? and version = ? and user_id = ?
                    and status = 'BOUND')
                    """, Boolean.class, key.tenantId(), policy.issuer(), key.sso().memberId(),
                    key.sso().version(), key.userId()));
        } catch (DataAccessException failure) {
            throw new SessionUnavailableException();
        }
    }

    private long admin(AuthService.SessionGrant grant) {
        if (!policy.sso() || grant == null || grant.sid() == null || grant.user() == null
                || !"admin".equals(grant.user().userRole()) || grant.user().tenantId() != policy.tenantId()
                || grant.user().userId() <= 0) throw denied();
        return grant.user().userId();
    }

    List<Member> list(AuthService.SessionGrant grant) {
        admin(grant);
        try {
            return jdbc.query(SITE + " order by id", MEMBER, policy.tenantId(), policy.issuer());
        } catch (DataAccessException failure) {
            throw new SessionUnavailableException();
        }
    }

    @Transactional
    public Member bind(AuthService.SessionGrant grant, long id, long version, long userId) {
        long operator = admin(grant);
        try {
            // Recheck both WCS account and role in the write. The unique constraints arbitrate races.
            int rows = jdbc.update("""
                    update wcs_sso_member set status = 'BOUND', user_id = ?, decided_by = ?,
                        updated_at = current_timestamp, version = version + 1
                    where tenant_id = ? and issuer = ? and id = ? and version = ?
                      and status in ('PENDING','DISABLED')
                      and exists (select 1 from wcs_user u join wcs_userrole r
                            on r.tenant_id = u.tenant_id and r.role_name = u.user_role
                            where u.tenant_id = ? and u.id = ? and u.is_valid and r.is_valid)
                    """, userId, operator, policy.tenantId(), policy.issuer(), id, version, policy.tenantId(), userId);
            return updated(id, rows);
        } catch (DuplicateKeyException conflict) {
            throw changed();
        } catch (DataAccessException failure) {
            throw new SessionUnavailableException();
        }
    }

    @Transactional
    public Member disable(AuthService.SessionGrant grant, long id, long version) {
        long operator = admin(grant);
        try {
            int rows = jdbc.update("""
                    update wcs_sso_member set status = 'DISABLED', previous_user_id = user_id, user_id = null,
                        decided_by = ?, updated_at = current_timestamp, version = version + 1
                    where tenant_id = ? and issuer = ? and id = ? and version = ?
                      and status in ('PENDING','BOUND')
                    """, operator, policy.tenantId(), policy.issuer(), id, version);
            return updated(id, rows);
        } catch (DataAccessException failure) {
            throw new SessionUnavailableException();
        }
    }

    private Member updated(long id, int rows) {
        if (rows != 1) throw changed();
        return jdbc.queryForObject(SITE + " and id = ?", MEMBER, policy.tenantId(), policy.issuer(), id);
    }
}
