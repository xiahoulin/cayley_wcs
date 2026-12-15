-- External subjects have no WCS privileges until an administrator binds an active account.
create table wcs_sso_member (
    id bigint generated always as identity primary key,
    tenant_id bigint not null check (tenant_id > 0),
    issuer varchar(512) not null,
    subject varchar(255) not null,
    username varchar(255) not null,
    status varchar(16) not null default 'PENDING',
    version bigint not null default 1 check (version > 0),
    user_id bigint references wcs_user(id),
    previous_user_id bigint,
    decided_by bigint,
    created_at timestamp with time zone not null default current_timestamp,
    updated_at timestamp with time zone not null default current_timestamp,
    constraint wcs_sso_subject_unique unique (tenant_id, issuer, subject),
    constraint wcs_sso_account_unique unique (tenant_id, user_id),
    constraint wcs_sso_state check (
        (status = 'PENDING' and user_id is null and decided_by is null)
        or (status = 'BOUND' and user_id is not null and decided_by is not null)
        or (status = 'DISABLED' and user_id is null and decided_by is not null)
    )
);
create index wcs_sso_by_site on wcs_sso_member (tenant_id, issuer, id);
