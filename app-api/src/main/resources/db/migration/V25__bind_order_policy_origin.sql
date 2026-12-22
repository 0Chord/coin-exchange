create table order_query.order_policy_origin (
    namespace varchar(64) not null,
    admission_sequence bigint not null check (admission_sequence > 0),
    market_id varchar(256) not null,
    order_id varchar(256) not null,
    configuration_version bigint not null check (configuration_version > 0),
    policy_version bigint not null check (policy_version > 0),
    market_revision bigint not null check (market_revision between 1 and policy_version),
    member_revision bigint not null check (member_revision >= 0),
    tier_id text not null,
    assigned boolean not null,
    schedule_id text not null,
    schedule_version bigint not null check (schedule_version > 0),
    maker_ppm int not null check (maker_ppm between 0 and 1000000),
    taker_ppm int not null check (taker_ppm between 0 and 1000000),
    release_hash text not null check (release_hash ~ '^[0-9a-f]{64}$'),
    configuration_hash text not null check (configuration_hash ~ '^[0-9a-f]{64}$'),
    terms_hash text not null check (terms_hash ~ '^[0-9a-f]{64}$'),
    canonical_context bytea not null check (octet_length(canonical_context) between 1 and 2048),
    source_kind varchar(16) not null default 'ADMISSION' check (source_kind = 'ADMISSION'),
    source_key varchar(256) not null default 'funds' check (source_key = 'funds'),
    primary key (namespace, admission_sequence),
    unique (namespace, market_id, order_id),
    foreign key (namespace,source_kind,source_key,admission_sequence)
        references order_query.source_receipt deferrable initially deferred
);

create function order_query.reject_policy_origin_change() returns trigger language plpgsql as $$
begin
    raise exception 'order policy origin is immutable';
end;
$$;

create trigger immutable before update or delete or truncate on order_query.order_policy_origin
    for each statement execute function order_query.reject_policy_origin_change();
