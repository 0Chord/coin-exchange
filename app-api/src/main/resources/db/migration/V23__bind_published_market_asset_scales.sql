create table order_query.published_asset_scale (
    namespace varchar(64) not null references order_query.feed_consumer(namespace),
    asset_id varchar(256) not null check (length(asset_id) > 0),
    scale integer not null check (scale between 0 and 18),
    primary key (namespace, asset_id)
);
