-- PostgreSQL, BEFORE V44, on the migration copy. No writes, addresses or credentials.
WITH owners AS (
 SELECT p.id, p.tenant_id, p.app_id, coalesce(a.conn_params,'{}')::jsonb params
 FROM wcs_protocol p LEFT JOIN wcs_application a ON (a.id,a.tenant_id)=(p.app_id,p.tenant_id)
), candidates AS (
 SELECT o.id, x.key AS source, x.value AS ms FROM owners o CROSS JOIN LATERAL jsonb_each_text(o.params) x
 WHERE x.key IN ('timeoutMs','timeout_ms','requestTimeoutMs','connectTimeoutMs')
 UNION ALL
 SELECT o.id,'endpoint', e.timeout_ms::text FROM owners o JOIN wcs_device_endpoint e ON e.tenant_id=o.tenant_id AND e.is_valid
 WHERE e.ref=o.params->>'endpointRef' OR EXISTS (
 SELECT 1 FROM wcs_sensor_gateway g JOIN wcs_sensor_application s ON (s.gateway_id,s.tenant_id)=(g.id,g.tenant_id)
 WHERE g.tenant_id=o.tenant_id AND s.app_id=o.app_id AND g.is_valid AND g.endpoint_ref=e.ref)
), parsed AS (
 SELECT id,source,CASE WHEN ms ~ '^[+-]?([0-9]+([.][0-9]*)?|[.][0-9]+)([eE][+-]?[0-9]+)?$'
   AND pg_input_is_valid(ms,'numeric') THEN ms::numeric END AS n FROM candidates
), normalized AS (
 SELECT id,source,CASE WHEN n=trunc(n) AND n BETWEEN 100 AND 3600000 THEN n::int END AS v FROM parsed
)
SELECT o.tenant_id,o.app_id,o.id AS protocol_id,string_agg(n.source||'='||coalesce(n.v::text,'invalid'),', ' ORDER BY n.source) AS candidates,
 CASE WHEN count(n.source)=0 THEN 'default 60000'
      WHEN count(n.v)<>count(n.source) OR min(n.v)<100 OR max(n.v)>3600000 OR min(n.v)<>max(n.v) THEN 'review required'
      ELSE 'single legacy value '||min(n.v) END AS result
FROM owners o LEFT JOIN normalized n ON n.id=o.id GROUP BY o.tenant_id,o.app_id,o.id ORDER BY o.tenant_id,o.id;

SELECT a.tenant_id,a.id AS unassigned_application_id
FROM wcs_application a WHERE a.is_valid AND coalesce(a.conn_params,'{}')::jsonb ?| ARRAY['timeoutMs','timeout_ms','requestTimeoutMs','connectTimeoutMs']
AND NOT EXISTS(SELECT 1 FROM wcs_protocol p WHERE (p.app_id,p.tenant_id)=(a.id,a.tenant_id));
-- Review deployment-only endpoint timeout settings separately. They are not stored in this database.
