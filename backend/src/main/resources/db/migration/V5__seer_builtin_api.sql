-- Preserve protocol/point identities, program bindings, labels and customer settings.
WITH changes(field_name, wire_address, old_type, new_type) AS (
    VALUES
    ('loc_correction_errs','1004:/correction_errs','STRING','ARRAY<JSON>'),
    ('loc_reliabilities','1004:/reliabilities','STRING','ARRAY<JSON>'),
    ('nav_containers','1020:/containers','STRING','ARRAY<OBJECT>'),
    ('jack_jack_mode',NULL,'FLOAT64','BOOL')
)
UPDATE wcs_protocol_point p
SET data_type=x.new_type, logical_type=x.new_type,
    constraints=CASE WHEN x.old_type='STRING'
        THEN ((p.constraints::jsonb - 'encoding' - 'max_length') || '{"max_items":4096}'::jsonb)::text
        ELSE p.constraints END,
    row_version=p.row_version+1, last_update_time=now()
FROM changes x
WHERE p.is_valid AND p.template_code='agv' AND p.field_name=x.field_name
  AND p.direction='response' AND p.data_type=x.old_type AND p.logical_type=x.old_type
  AND ((p.template_version IN (2,3,4) AND p.address=x.wire_address)
    OR (p.template_version=5 AND p.address='rm:collect/' || x.field_name));

INSERT INTO wcs_protocol_point(protocol_id,tenant_id,template_code,template_version,field_name,
    symbol_name,address,data_type,logical_type,direction,operation,point_scope,required,nullable,
    sort,description,constraints,active_identity,creator)
SELECT p.protocol_id,p.tenant_id,'agv',4,'source_id','起始站点（自动定位）','3051:/source_id',
    'STRING','STRING','request','driver','internal',true,false,3,
    '从下发前 1004 当前站点生成，非站点位置使用 SELF_POSITION',
    '{"encoding":"UTF-8","min_length":1,"max_length":128}','agv/4/driver/request/source_id','seer-api-3051'
FROM wcs_protocol_point p
WHERE p.is_valid AND p.template_code='agv' AND p.template_version=4 AND p.direction='request'
  AND p.field_name='nav_station' AND p.address='3051:/id'
  AND NOT EXISTS (SELECT 1 FROM wcs_protocol_point s WHERE s.protocol_id=p.protocol_id AND s.is_valid
      AND (s.field_name='source_id' OR s.address='3051:/source_id'));

WITH supplement(code, level, name, message, suggestion) AS (
    VALUES
    (52235, 'error', '占用空间校验失败', '驱离请求的占用区域无效，控制器拒绝提交。', '核对 occupiedSpaceResource 的区域参数和当前地图。'),
    (54233, 'warn', '驱离任务失败', '驱离执行失败，或等待复位期间原快照失效。', '查看告警 desc 中的阶段和原因，核对驱离路径及原始快照。'),
    (54234, 'warn', '复位任务失败', '控制器已受理复位，但未能完成复位任务。', '查看告警 desc 中的阶段和原因，核对复位路径及目标位置。')
)
INSERT INTO wcs_fault_code(app_id,tenant_id,code,level,name,message,suggestion,source_ref,creator)
SELECT a.id,a.tenant_id,s.code,s.level,s.name,s.message,s.suggestion,
       '仙工 Robokit TCP/IP API 1050 驱离和复位','seer-api-1050'
FROM wcs_application a CROSS JOIN supplement s
WHERE a.is_valid AND a.adapter_type IN ('seer_agv','robot_manager')
  AND EXISTS (SELECT 1 FROM wcs_fault_code f WHERE f.app_id=a.id AND f.creator='seer-manual-20261115')
  AND NOT EXISTS (SELECT 1 FROM wcs_fault_code f WHERE f.app_id=a.id AND f.code=s.code);
