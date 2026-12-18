create schema trading_policy;
set local search_path = trading_policy, pg_catalog;

create domain fingerprint as text check (value ~ '^[0-9a-f]{64}$');

create table asset (
    venue_id text not null,
    asset_id text not null,
    scale int not null check (scale between 0 and 18),
    primary key (venue_id, asset_id)
);

create table market (
    venue_id text not null,
    market_id text not null,
    base_asset_id text not null,
    quote_asset_id text not null,
    execution_step bigint not null check (execution_step > 0),
    primary key (venue_id, market_id),
    unique (venue_id, base_asset_id, quote_asset_id),
    check (base_asset_id <> quote_asset_id),
    foreign key (venue_id, base_asset_id) references asset,
    foreign key (venue_id, quote_asset_id) references asset
);

create table topology_release (
    venue_id text not null,
    c bigint not null check (c > 0),
    lineage text not null,
    topology_hash fingerprint not null,
    parent_c bigint check(parent_c + 1 = c),
    canonical bytea,
    created_xid xid8 not null default pg_current_xact_id(),
    check(parent_c is null or canonical is not null),
    check(canonical is null or encode(sha256(canonical),'hex') = topology_hash),
    foreign key (venue_id, parent_c) references topology_release,
    primary key (venue_id, c),
    unique (venue_id, c, lineage),
    unique (venue_id, c, topology_hash)
);

create table tier (
    venue_id text not null,
    tier_id text not null,
    primary key (venue_id, tier_id)
);

create table fee_schedule (
    venue_id text not null,
    schedule_id text not null,
    version bigint not null check (version > 0),
    schedule_hash fingerprint not null,
    product text not null default 'SPOT' check (product = 'SPOT'),
    calculation_version int not null default 1 check (calculation_version = 1),
    created_xid xid8 not null default pg_current_xact_id(),
    primary key (venue_id, schedule_id, version)
);

create table fee_rate (
    venue_id text not null,
    schedule_id text not null,
    version bigint not null,
    tier_id text not null,
    maker_ppm int not null check (maker_ppm between 0 and 1000000),
    taker_ppm int not null check (taker_ppm between 0 and 1000000),
    primary key (venue_id, schedule_id, version, tier_id),
    foreign key (venue_id, schedule_id, version) references fee_schedule,
    foreign key (venue_id, tier_id) references tier
);

-- P0은 엔진과 함께 고정한 초기 기준점이다.
create table policy_release (
    venue_id text not null,
    p bigint not null check (p >= 0),
    parent_p bigint check (parent_p < p),
    c bigint not null,
    topology_hash fingerprint not null,
    default_tier_id text not null,
    canonical bytea not null,
    release_hash fingerprint not null,
    author text not null,
    approver text not null,
    reason text not null check (length(reason) between 1 and 1024),
    draft_id text,
    draft_revision bigint,
    format_version int not null default 1,
    calculation_version int not null default 1,
    approved_at timestamptz not null default now(),
    created_xid xid8 not null default pg_current_xact_id(),
    primary key (venue_id, p),
    unique (venue_id, p, c),
    foreign key (venue_id, parent_p) references policy_release,
    foreign key (venue_id, c, topology_hash) references topology_release(venue_id, c, topology_hash),
    check (parent_p is null or author <> approver)
);
create unique index initial_policy on policy_release(venue_id) where parent_p is null;

create table tier_rule (
    venue_id text not null,
    p bigint not null,
    tier_id text not null,
    display_name text not null,
    assignable boolean not null,
    primary key (venue_id, p, tier_id),
    foreign key (venue_id, p) references policy_release,
    foreign key (venue_id, tier_id) references tier
);
alter table policy_release add foreign key (venue_id, p, default_tier_id)
    references tier_rule deferrable initially deferred;

create table asset_rule (
    venue_id text not null,
    p bigint not null,
    asset_id text not null,
    display_name text not null,
    enabled boolean not null,
    primary key (venue_id, p, asset_id),
    foreign key (venue_id, p) references policy_release,
    foreign key (venue_id, asset_id) references asset
);

create table tick_table (
    venue_id text not null,
    p bigint not null,
    table_id text not null,
    quote_asset_id text not null,
    primary key (venue_id, p, table_id),
    foreign key (venue_id, p, quote_asset_id) references asset_rule
);

create table tick_band (
    venue_id text not null,
    p bigint not null,
    table_id text not null,
    from_atoms bigint not null check (from_atoms > 0),
    tick_atoms bigint not null check (tick_atoms > 0 and from_atoms % tick_atoms = 0),
    primary key (venue_id, p, table_id, from_atoms),
    foreign key (venue_id, p, table_id) references tick_table
);

create table limit_table (
    venue_id text not null,
    p bigint not null,
    limit_id text not null,
    quote_asset_id text not null,
    primary key (venue_id, p, limit_id),
    foreign key (venue_id, p, quote_asset_id) references asset_rule
);

create table order_limit (
    venue_id text not null,
    p bigint not null,
    limit_id text not null,
    type text not null,
    side text not null,
    min_amount bigint,
    max_amount bigint,
    primary key (venue_id, p, limit_id, type, side),
    foreign key (venue_id, p, limit_id) references limit_table,
    check ((min_amount is null) = (max_amount is null)),
    check (0 < min_amount and min_amount <= max_amount)
);

create table market_rule (
    venue_id text not null,
    p bigint not null,
    market_id text not null,
    state text not null,
    market_revision bigint not null check (market_revision between 0 and p),
    entry_step bigint not null check (entry_step > 0),
    protection_bp int check (protection_bp between 0 and 9999),
    schedule_id text not null,
    version bigint not null,
    table_id text not null,
    limit_id text not null,
    primary key (venue_id, p, market_id),
    foreign key (venue_id, p) references policy_release,
    foreign key (venue_id, market_id) references market,
    foreign key (venue_id, p, table_id) references tick_table,
    foreign key (venue_id, p, limit_id) references limit_table,
    foreign key (venue_id, schedule_id, version) references fee_schedule
);
create index market_rate_impact on market_rule(venue_id, p, schedule_id, version);

create table allowed_order (
    venue_id text not null,
    p bigint not null,
    market_id text not null,
    type text not null,
    side text not null,
    tif text not null,
    primary key (venue_id, p, market_id, type, side, tif),
    foreign key (venue_id, p, market_id) references market_rule
);

create table market_assignment (
    venue_id text not null,
    c bigint not null,
    market_id text not null,
    ordinal int not null check (ordinal >= 0),
    matching_lineage text not null,
    ownership_epoch bigint not null,
    stream_version bigint not null check (stream_version between 1 and c),
    primary key (venue_id, c, market_id),
    unique (venue_id, c, ordinal),
    foreign key (venue_id, c) references topology_release,
    foreign key (venue_id, market_id) references market
);

create table policy_draft (
    venue_id text not null,
    draft_id text not null,
    revision bigint not null check (revision > 0),
    expected_c bigint not null,
    expected_p bigint not null,
    reason text not null check (length(reason) between 1 and 1024),
    author text not null,
    proposal bytea not null,
    sha256 fingerprint not null,
    created_at timestamptz not null default now(),
    primary key (venue_id, draft_id, revision),
    foreign key (venue_id, expected_p, expected_c) references policy_release(venue_id, p, c)
);

create table draft_approval (
    venue_id text not null,
    draft_id text not null,
    revision bigint not null,
    approver text not null,
    target_p bigint,
    approved_at timestamptz not null default now(),
    primary key (venue_id, draft_id, revision),
    foreign key (venue_id, draft_id, revision) references policy_draft,
    foreign key (venue_id, target_p) references policy_release
);

alter table policy_release add foreign key (venue_id, draft_id, draft_revision)
    references draft_approval deferrable initially deferred;

create table policy_head (
    venue_id text primary key,
    lineage text not null,
    c bigint not null,
    p bigint not null,
    last_seq bigint not null default 0,
    last_hash text not null default '',
    log_position bigint not null default 0,
    unique (venue_id, lineage),
    foreign key (venue_id, p, c) references policy_release(venue_id, p, c),
    foreign key (venue_id, c, lineage) references topology_release(venue_id, c, lineage)
);

create table change_request (
    venue_id text not null,
    change_id text not null,
    kind text not null check (kind in ('POLICY','MEMBERS','POLICY_WITH_MEMBERS','ADD_MARKETS')),
    draft_id text not null,
    revision bigint not null,
    sha256 fingerprint not null,
    expected_c bigint not null,
    expected_p bigint not null,
    requester text not null,
    requested_at timestamptz not null default now(),
    created_xid xid8 not null default pg_current_xact_id(),
    primary key (venue_id, change_id),
    foreign key (venue_id, draft_id, revision) references draft_approval,
    foreign key (venue_id, expected_p, expected_c) references policy_release(venue_id, p, c)
);

create table member_change (
    venue_id text not null,
    change_id text not null,
    user_id text not null,
    expected_revision bigint not null check (expected_revision >= 0),
    member_revision bigint not null check (member_revision = expected_revision + 1),
    tier_id text,
    primary key (venue_id, change_id, user_id),
    foreign key (venue_id, change_id) references change_request,
    foreign key (venue_id, tier_id) references tier
);

create table policy_outbox (
    venue_id text not null,
    lineage text not null,
    change_seq bigint not null check (change_seq > 0),
    change_id text not null,
    previous_hash text not null,
    command_hash fingerprint not null,
    command bytea not null check (octet_length(command) between 1 and 262144),
    stage text not null default 'REGISTERED'
        check (stage in ('REGISTERED','PREPARING','UNCONFIRMED','APPLIED','ABORTED','REJECTED')),
    abort_by text,
    lease_until timestamptz,
    attempts bigint not null default 0,
    primary key (venue_id, lineage, change_seq),
    unique (venue_id, change_id),
    unique (venue_id, lineage, change_seq, change_id, command_hash),
    foreign key (venue_id, lineage) references policy_head(venue_id, lineage),
    foreign key (venue_id, change_id) references change_request
);
create unique index one_unconfirmed on policy_outbox (venue_id, lineage)
    where stage in ('REGISTERED','PREPARING','UNCONFIRMED');

create table policy_decision (
    venue_id text not null,
    lineage text not null,
    change_seq bigint not null,
    change_id text not null,
    command_hash fingerprint not null,
    outcome text not null check (outcome in ('APPLIED','REJECTED','ABORTED')),
    log_position bigint not null check (log_position > 0),
    c bigint not null,
    p bigint not null,
    reason text,
    decided_at timestamptz not null default now(),
    created_xid xid8 not null default pg_current_xact_id(),
    primary key (venue_id, lineage, change_seq),
    unique (venue_id, change_id, p, log_position),
    foreign key (venue_id, lineage, change_seq, change_id, command_hash)
        references policy_outbox(venue_id, lineage, change_seq, change_id, command_hash),
    foreign key (venue_id, p, c) references policy_release(venue_id, p, c)
);

create table member_assignment (
    venue_id text not null,
    user_id text not null,
    member_revision bigint not null check (member_revision > 0),
    tier_id text,
    change_id text not null,
    p bigint not null,
    log_position bigint not null,
    primary key (venue_id, user_id, member_revision),
    foreign key (venue_id, p, tier_id) references tier_rule,
    foreign key (venue_id, change_id, user_id) references member_change,
    foreign key (venue_id, change_id, p, log_position) references policy_decision(venue_id, change_id, p, log_position)
);

create table member_current (
    venue_id text not null,
    user_id text not null,
    member_revision bigint not null,
    tier_id text,
    primary key (venue_id, user_id),
    foreign key (venue_id, user_id, member_revision) references member_assignment
);
create index tier_member_impact on member_current(venue_id, tier_id, user_id);

create table publication_progress (
    venue_id text not null,
    lineage text not null,
    consumer text not null check (consumer in ('PUBLIC','PRIVATE')),
    change_seq bigint,
    p bigint not null,
    log_position bigint not null,
    sha256 fingerprint not null,
    check (change_seq is not null or (consumer='PUBLIC' and p=0 and log_position=0)),
    foreign key (venue_id, lineage) references policy_head(venue_id, lineage),
    primary key (venue_id, lineage, consumer),
    foreign key (venue_id, lineage, change_seq) references policy_decision,
    foreign key (venue_id, p) references policy_release
);

create function reject_rewrite() returns trigger language plpgsql as $$
begin
    raise exception 'immutable trading policy record: %', tg_table_name;
end;
$$;

-- 자식 행도 부모를 작성한 트랜잭션에서만 쓸 수 있다.
create function require_open_release() returns trigger language plpgsql as $$
declare
    owner_xid xid8;
begin
    if tg_table_name = 'fee_rate' then
        select created_xid into owner_xid from trading_policy.fee_schedule
        where venue_id=new.venue_id and schedule_id=new.schedule_id and version=new.version;
    elsif tg_table_name = 'member_assignment' then
        select d.created_xid into owner_xid from trading_policy.policy_decision d
        join trading_policy.member_change m using (venue_id,change_id)
        where d.venue_id=new.venue_id and d.change_id=new.change_id and d.outcome='APPLIED'
          and m.user_id=new.user_id and m.member_revision=new.member_revision
          and m.tier_id is not distinct from new.tier_id;
    elsif tg_table_name = 'market_assignment' then
        select created_xid into owner_xid from trading_policy.topology_release
        where venue_id=new.venue_id and c=new.c;
    elsif tg_table_name = 'member_change' then
        select created_xid into owner_xid from trading_policy.change_request
        where venue_id=new.venue_id and change_id=new.change_id;
    else
        select created_xid into owner_xid from trading_policy.policy_release
        where venue_id=new.venue_id and p=new.p;
    end if;
    if owner_xid is distinct from pg_current_xact_id() then
        raise exception 'closed trading policy record: %', tg_table_name;
    end if;
    return new;
end;
$$;

do $$
declare
    name text;
begin
    foreach name in array array['asset','market','topology_release','market_assignment','tier','fee_schedule',
        'fee_rate','policy_release','tier_rule','asset_rule','market_rule','allowed_order','tick_table',
        'tick_band','limit_table','order_limit','policy_draft','draft_approval','change_request',
        'member_change','policy_decision','member_assignment']
    loop
        execute format('create trigger immutable before update or delete or truncate on %I
            for each statement execute function trading_policy.reject_rewrite()', name);
    end loop;
    foreach name in array array['fee_rate','tier_rule','asset_rule','market_rule','allowed_order',
        'tick_table','tick_band','limit_table','order_limit','member_change','market_assignment','member_assignment']
    loop
        execute format('create trigger closed before insert on %I for each row
            execute function trading_policy.require_open_release()', name);
    end loop;
end;
$$;

create trigger immutable_identity before update of venue_id,lineage or delete or truncate on policy_head
    for each statement execute function reject_rewrite();

create trigger immutable before update of venue_id,lineage,change_seq,change_id,previous_hash,command_hash,command
    or delete or truncate on policy_outbox for each statement execute function reject_rewrite();

revoke all on all tables in schema trading_policy from public;
