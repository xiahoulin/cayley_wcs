-- One row per service database. Initial installation, not application startup, creates it.
create table wcs_login_policy (
    singleton_id smallint primary key check (singleton_id = 1),
    policy_version bigint not null check (policy_version between 0 and 9007199254740991),
    auth_mode varchar(8) not null check (auth_mode in ('UNSET','LOCAL','HYBRID','SSO_ONLY')),
    binding_hash varchar(64) not null check (binding_hash ~ '^[0-9a-f]{64}$'),
    local_epoch bigint not null check (local_epoch between 0 and policy_version),
    sso_epoch bigint not null check (sso_epoch between 0 and policy_version),
    changed_at timestamp with time zone not null default current_timestamp,
    check ((policy_version = 0) = (auth_mode = 'UNSET')),
    check ((auth_mode in ('UNSET','LOCAL')) = (binding_hash = repeat('0',64))),
    check (auth_mode <> 'SSO_ONLY' or local_epoch > 0),
    check (auth_mode <> 'LOCAL' or sso_epoch > 0)
);
insert into wcs_login_policy(singleton_id,policy_version,auth_mode,binding_hash,local_epoch,sso_epoch)
values (1,0,'UNSET',repeat('0',64),0,0);
