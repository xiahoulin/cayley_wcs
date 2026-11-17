create table wcs_program (
 id varchar(64) primary key, tenant_id bigint not null, name varchar(160) not null,
 version bigint not null default 1, definition text not null, updated_at bigint not null
);
create table wcs_program_parameter (
 tenant_id bigint not null, scope_id varchar(64) not null, name varchar(64) not null,
 value_type varchar(16) not null, value_json text not null, version bigint not null default 1,
 primary key(tenant_id,scope_id,name)
);
create table wcs_program_run (
 id varchar(64) primary key, tenant_id bigint not null, program_id varchar(64) not null references wcs_program(id),
 request_id varchar(64) not null, state varchar(32) not null, snapshot text not null,
 current_node varchar(64), current_stack text, parameters text, error_code varchar(128), error_source varchar(32),
 message varchar(2048), started_at bigint not null, finished_at bigint,
 unique(tenant_id,request_id)
);
create table wcs_program_event (
 run_id varchar(64) not null references wcs_program_run(id), seq bigint not null, node_id varchar(64),
 event_type varchar(32) not null, detail text not null, created_at bigint not null,
 primary key(run_id,seq)
);
create table wcs_program_app_lease (
 app_id bigint primary key references wcs_application(id), run_id varchar(64) not null references wcs_program_run(id),
 node_id varchar(64) not null, invocation_id bigint, uncertain boolean not null default false
);
create index idx_program_runs_tenant on wcs_program_run(tenant_id,started_at);
create index idx_program_refs on wcs_program_app_lease(run_id);
-- Historical task/chain rows remain for audit; no new queue scheduler consumes them.
update wcs_task set status='cancelled',held_reason='旧队列已退役；请转换为程序后显式启动'
 where status in ('pending','waiting') and (physical_started=false or physical_started is null)
 and dispatch_time is null and id not in (select task_id from wcs_device_task_number_lease);
update wcs_task_chain set status='cancelled' where status in ('pending','running')
 and id not in (select chain_id from wcs_task where status in ('dispatched','executing') and chain_id is not null);
