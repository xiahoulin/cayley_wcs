alter table wcs_program add column project_path varchar(512);
create unique index uk_program_project_path on wcs_program(tenant_id,project_path);
