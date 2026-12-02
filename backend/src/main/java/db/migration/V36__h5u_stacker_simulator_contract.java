package db.migration;

import com.cayleywcs.adapter.plc4x.H5uStackerContract;
import com.cayleywcs.protocol.contract.impl.ProtocolContractServiceImpl;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.cayleywcs.protocol.impl.ProtocolServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.slf4j.LoggerFactory;

/** Upgrade only the loopback simulator seed. Published history and point identities remain addressable. */
public class V36__h5u_stacker_simulator_contract extends BaseJavaMigration {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private record Simulator(long app, long tenant, long protocol, long version, String configuration) {}

    @Override public void migrate(Context context) throws Exception {
        Connection db = context.getConnection();
        List<Simulator> targets = new ArrayList<>();
        try (var stmt = db.prepareStatement("""
                select a.id, a.tenant_id, p.id, p.row_version, a.conn_params
                from wcs_application a join wcs_protocol p on p.id=a.protocol_id and p.app_id=a.id and a.tenant_id=p.tenant_id
                where a.is_valid=true and p.is_valid=true and a.direction='downstream'
                  and a.device_type in ('stacker','palletizer') and a.adapter_type='standard'
                  and a.app_code='PALLET_SIM' and p.protocol_code='PALLET_SIM_OPCUA'
                  and p.protocol_type='opcua' and p.lifecycle_state='published'
                """); var rs = stmt.executeQuery()) {
            while (rs.next()) targets.add(new Simulator(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getString(5)));
        }
        for (var target : targets) {
            if (!isLoopbackSimulator(target.configuration())) continue;
            if (referencedByActiveExecution(db, target.app())) {
                LoggerFactory.getLogger(getClass()).warn("PALLET_SIM appId={} 存在活动执行或固定授权，保留原协议", target.app());
                continue;
            }
            upgrade(db, target);
        }
    }

    private static boolean isLoopbackSimulator(String configuration) throws Exception {
        if (configuration == null) return false;
        try {
            var endpoint = URI.create(JSON.readTree(configuration).path("endpoint").asText());
            return "opc.tcp".equals(endpoint.getScheme())
                    && ("127.0.0.1".equals(endpoint.getHost()) || "localhost".equals(endpoint.getHost()))
                    && "/cayleywcs/stacker".equals(endpoint.getPath());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean referencedByActiveExecution(Connection db, long app) throws SQLException {
        try (var stmt = statement(db, """
                select case when
                    exists(select 1 from wcs_task where is_valid=true and (app_id=? or caller_app_id=?)
                        and status not in ('completed','failed','cancelled'))
                    or exists(select 1 from wcs_device_task_number_lease where app_id=?)
                    or exists(select 1 from wcs_program_app_lease where app_id=?)
                    or exists(select 1 from wcs_app_binding where downstream_app_id=? and enabled=true
                        and is_valid=true and downstream_revision_id is not null)
                then 1 else 0 end
                """, app, app, app, app, app); var rs = stmt.executeQuery()) {
            return rs.next() && rs.getInt(1) != 0;
        }
    }

    private static void upgrade(Connection db, Simulator target) throws Exception {
        Map<String, ProtocolPointEntity> active = new HashMap<>();
        try (var stmt = statement(db, """
                select id, field_name, sort, creator, row_version, template_version, create_time
                from wcs_protocol_point where protocol_id=? and is_valid=true
                """, target.protocol()); var rs = stmt.executeQuery()) {
            while (rs.next()) {
                if (rs.getLong("template_version") != 1) return;
                var point = new ProtocolPointEntity();
                point.setId(rs.getLong("id"));
                point.setProtocol_id(target.protocol());
                point.setSort(rs.getLong("sort"));
                point.setCreator(rs.getString("creator"));
                point.setCreate_time(rs.getTimestamp("create_time").toLocalDateTime());
                point.setTenant_id(target.tenant());
                point.setIs_valid(true);
                point.setRow_version(rs.getLong("row_version") + 1);
                if (active.put(rs.getString("field_name"), point) != null) {
                    throw new SQLException("PALLET_SIM 存在同名有效点位");
                }
            }
        }
        if (active.size() != H5uStackerContract.POINTS.size()
                || H5uStackerContract.POINTS.stream().anyMatch(point -> !active.containsKey(point.field()))) {
            LoggerFactory.getLogger(V36__h5u_stacker_simulator_contract.class)
                    .warn("PALLET_SIM appId={} 已配置自定义点位，保留原协议", target.app());
            return;
        }
        var points = H5uStackerContract.POINTS.stream()
                .map(field -> H5uStackerContract.apply(field, active.get(field.field()), H5uStackerContract.SIM_NAMESPACE_INDEX))
                .sorted(Comparator.comparing(ProtocolPointEntity::getActive_identity))
                .toList();
        ProtocolServiceImpl.validatePublication("opcua", points);
        for (var point : points) {
            update(db, """
                    update wcs_protocol_point set symbol_name=?,address=?,data_type=?,logical_type=?,value_range='',
                      template_version=?,direction=?,point_scope=?,operation=?,required=true,nullable=false,scale=1,
                      constraints=?,default_value=null,active_identity=?,description=?,row_version=?,last_update_time=current_timestamp
                    where id=? and protocol_id=?
                    """, point.getSymbol_name(), point.getAddress(), point.getData_type(), point.getLogical_type(),
                    point.getTemplate_version(), point.getDirection(), point.getPoint_scope(), point.getOperation(),
                    JSON.writeValueAsString(point.getConstraints()), point.getActive_identity(), point.getDescription(),
                    point.getRow_version(), point.getId(), target.protocol());
        }
        long version = target.version() + 1;
        String encoded = JSON.writeValueAsString(points);
        long revision;
        try (var stmt = db.prepareStatement("""
                insert into wcs_protocol_revision(protocol_id,revision,protocol_type,fingerprint,points,creator,tenant_id)
                values(?,?,'opcua',?,?,'migration-V36',?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            set(stmt, target.protocol(), version, ProtocolContractServiceImpl.hash(encoded), encoded, target.tenant());
            stmt.executeUpdate();
            try (var keys = stmt.getGeneratedKeys()) {
                if (!keys.next()) throw new SQLException("未取得汇川仿真发布版本");
                revision = keys.getLong(1);
            }
        }
        update(db, """
                update wcs_protocol set protocol_name='西安理工堆垛机 · 汇川 H5U OPC UA 仿真',
                    data_format=?, version='2.0', row_version=?, published_revision_id=?, last_update_time=current_timestamp
                where id=?
                """, JSON.writeValueAsString(Map.of("device", "Inovance H5U", "commandArea", "D100-D111",
                        "statusArea", "D150-D170", "nodeId", "OPC UA")), version, revision, target.protocol());
        update(db, """
                update wcs_application set protocol_revision_id=?,configuration_epoch=configuration_epoch+1,
                    collection_epoch=collection_epoch+1,last_update_time=current_timestamp
                where id=?
                """, revision, target.app());
        update(db, "update wcs_collection_binding set acquisition_mode='SUBSCRIBE' where app_id=? and protocol_id=?",
                target.app(), target.protocol());
        installFaults(db, target);
    }

    private static void installFaults(Connection db, Simulator target) throws Exception {
        update(db, """
                update wcs_fault_code set is_valid=false,last_update_time=current_timestamp
                where tenant_id=? and is_valid=true and (app_id=? or protocol_id=?)
                """, target.tenant(), target.app(), target.protocol());
        try (var input = V36__h5u_stacker_simulator_contract.class.getResourceAsStream("/stacker/h5u-fault-codes.tsv");
             var reader = new BufferedReader(new InputStreamReader(java.util.Objects.requireNonNull(input), StandardCharsets.UTF_8));
             var stmt = db.prepareStatement("""
                     insert into wcs_fault_code(app_id,code,level,name,message,source_ref,creator,tenant_id)
                     values(?,?,'error',?,?,?,'migration-V36',?)
                     """)) {
            String line;
            while ((line = reader.readLine()) != null) {
                var values = line.split("\t", 2);
                int code = Integer.parseInt(values[0]);
                int row = 60 + code;
                set(stmt, target.app(), code, values[1], values[1],
                        "西安理工汇川 OPC UA · WCS对接流程 A" + row + ":B" + row, target.tenant());
                stmt.addBatch();
            }
            if (stmt.executeBatch().length != 47) throw new SQLException("汇川故障表条数不符");
        }
    }

    private static void update(Connection db, String sql, Object... args) throws SQLException {
        try (var stmt = statement(db, sql, args)) { stmt.executeUpdate(); }
    }

    private static PreparedStatement statement(Connection db, String sql, Object... args) throws SQLException {
        var stmt = db.prepareStatement(sql);
        set(stmt, args);
        return stmt;
    }

    private static void set(PreparedStatement stmt, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
    }
}
