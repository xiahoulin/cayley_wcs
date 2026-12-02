package com.cayleywcs.adapter.readonly;

import com.cayleywcs.common.exception.WcsException;
import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * Network locations come from the endpoint table first and fall back to deployment configuration;
 * database rows still only carry host/port/timeout, the owning tenant is derived from the application.
 */
@Component
public class DeviceEndpoints {
    private static final RowMapper<Endpoint> STORED = (rs, row) -> new Endpoint(rs.getString(1), rs.getInt(2),
            rs.getInt(3), false);

    private final Environment environment;
    private final JdbcTemplate jdbc;

    @org.springframework.beans.factory.annotation.Autowired
    public DeviceEndpoints(Environment environment, JdbcTemplate jdbc) {
        this.environment = environment;
        this.jdbc = jdbc;
    }

    /** 纯配置场景（无数据库）：只看部署配置，供单元测试与工具使用。 */
    public DeviceEndpoints(Environment environment) { this(environment, null); }

    public record Endpoint(String host, int port, int timeoutMs, boolean allowMissingRetCode) { }

    public Endpoint resolve(String reference) {
        return find(reference).orElseThrow(() -> new WcsException(4223, "端点尚未配置: " + reference));
    }

    public Endpoint resolveForTenant(String reference, Long tenantId) {
        return findForTenant(reference, tenantId).orElseThrow(() -> new WcsException(4223, "端点尚未配置: " + reference));
    }

    /** 租户内查找：端点表命中即用；同名端点属于其他租户按不存在处理；都未配置时回落部署配置。 */
    public java.util.Optional<Endpoint> findForTenant(String reference, Long tenantId) {
        validate(reference);
        Endpoint stored = stored(reference, tenantId);
        if (stored != null) return java.util.Optional.of(stored);
        if (stored(reference, null) != null) throw new WcsException(404, "端点不存在或不可访问");
        String prefix = "cayleywcs.endpoints." + reference + ".";
        // 只登记了归属、尚未填地址的引用同样有主人，不能被其他租户认领。
        boolean known = environment.containsProperty(prefix + "host")
                || environment.containsProperty(prefix + "port")
                || environment.containsProperty(prefix + "tenant-id");
        if (!known) return java.util.Optional.empty();
        long owner = environment.getProperty(prefix + "tenant-id", Long.class, 1L);
        if (!Long.valueOf(owner).equals(tenantId)) throw new WcsException(404, "端点不存在或不可访问");
        return configured(reference);
    }

    /** 不受租户约束：端点表任意租户命中，其次部署配置。用于保存时的地址冲突检查。 */
    public java.util.Optional<Endpoint> find(String reference) {
        validate(reference);
        Endpoint stored = stored(reference, null);
        return stored != null ? java.util.Optional.of(stored) : configured(reference);
    }

    private Endpoint stored(String reference, Long tenantId) {
        if (jdbc == null) return null;
        try {
            List<Endpoint> rows = tenantId == null
                    ? jdbc.query("select host,port,timeout_ms from wcs_device_endpoint"
                            + " where ref=? and is_valid=true order by id limit 1", STORED, reference)
                    : jdbc.query("select host,port,timeout_ms from wcs_device_endpoint"
                            + " where ref=? and tenant_id=? and is_valid=true order by id limit 1", STORED, reference, tenantId);
            return rows.isEmpty() ? null : rows.getFirst();
        } catch (DataAccessException ex) {
            // 端点表尚未迁移（旧库/夹具）时按未登记处理，继续走部署配置。
            return null;
        }
    }

    private java.util.Optional<Endpoint> configured(String reference) {
        String prefix = "cayleywcs.endpoints." + reference + ".";
        String host = environment.getProperty(prefix + "host", "");
        int port = environment.getProperty(prefix + "port", Integer.class, 0);
        int timeout = environment.getProperty(prefix + "timeout-ms", Integer.class, 3000);
        if (host.isBlank() && port == 0) return java.util.Optional.empty();
        if (host.isBlank() || port < 1 || port > 65535 || timeout < 100 || timeout > 10000) {
            throw new WcsException(4223, "端点运行配置不存在或无效: " + reference);
        }
        return java.util.Optional.of(new Endpoint(host, port, timeout,
                environment.getProperty(prefix + "allow-missing-ret-code", Boolean.class, false)));
    }

    private static void validate(String reference) {
        if (reference == null || !reference.matches("[a-z][a-z0-9-]{0,47}")) {
            throw new WcsException(4223, "端点引用只能包含小写字母、数字和短横线");
        }
    }
}
