-- Fault definitions belong to a physical application, independently of its function protocols.
alter table wcs_fault_code add column app_id bigint;
alter table wcs_fault_code add column source_ref varchar(1024) not null default '';
alter table wcs_fault_code alter column protocol_id drop not null;

-- Preserve every original row; select the active protocol's definition when old protocols repeat a code.
with ranked as (
    select f.id,p.app_id,row_number() over(partition by p.app_id,f.code
        order by case when p.id=a.protocol_id then 0 else 1 end,f.last_update_time desc,f.id desc) as priority
    from wcs_fault_code f join wcs_protocol p on p.id=f.protocol_id
    join wcs_application a on a.id=p.app_id and a.tenant_id=f.tenant_id
    where f.is_valid=true and p.is_valid=true
)
update wcs_fault_code f set app_id=r.app_id from ranked r where f.id=r.id and r.priority=1;

create unique index ux_fault_code_application on wcs_fault_code(app_id,code) where is_valid=true and app_id is not null;
create index idx_fault_code_application on wcs_fault_code(app_id);
