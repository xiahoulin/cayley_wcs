package db.migration;

import com.cayleywcs.telemetry.SharedGatewayProvisioner;
import org.flywaydb.core.api.migration.*;

public class V35__shared_sensor_gateway extends BaseJavaMigration {
    @Override public void migrate(Context context)throws Exception {
        var db=context.getConnection();
        try(var s=db.createStatement()) {
            s.execute("alter table wcs_application add column merged_into_app_id bigint references wcs_application(id)");
            s.execute("alter table wcs_sensor_gateway add column application_id bigint unique references wcs_application(id)");
            s.execute("alter table wcs_sensor_application drop constraint wcs_sensor_application_sensor_kind_check");
            s.execute("alter table wcs_sensor_application add constraint wcs_sensor_application_sensor_kind_check check(sensor_kind in ('vibration_sensor','noise_sensor','infrared_sensor','sensor_gateway'))");
            s.execute("insert into wcs_dict_item(type_code,item_code,item_name,item_value,sort) select 'device_type','sensor_gateway','共享采集网关','sensor_gateway',24 where not exists(select 1 from wcs_dict_item where type_code='device_type' and item_code='sensor_gateway')");
        }
        var gateways=new java.util.ArrayList<long[]>();
        try(var s=db.createStatement();var r=s.executeQuery("select g.id,g.tenant_id from wcs_sensor_gateway g join wcs_application a on a.id=g.agv_app_id and a.tenant_id=g.tenant_id where g.is_valid=true and a.is_valid=true order by g.id")) {
            while(r.next())gateways.add(new long[]{r.getLong(1),r.getLong(2)});
        }
        for(var g:gateways)SharedGatewayProvisioner.provision(db,g[0],g[1]);
    }
}
