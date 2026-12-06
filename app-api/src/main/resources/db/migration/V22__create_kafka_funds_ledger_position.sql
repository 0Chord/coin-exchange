create table order_query.kafka_funds_ledger_position (
    namespace varchar(64) primary key,
    funds_lineage_high bigint not null,
    funds_lineage_low bigint not null,
    kafka_cluster_id text not null check (length(kafka_cluster_id) > 0),
    topic_name text not null check (length(topic_name) > 0),
    topic_id text not null check (length(topic_id) > 0),
    partition_id integer not null check (partition_id >= 0),
    next_offset bigint not null check (next_offset > 0),
    ledger_through bigint not null check (ledger_through > 0),
    foreign key (namespace, ledger_through) references order_query.funds_ledger_batch(namespace, sequence)
);
