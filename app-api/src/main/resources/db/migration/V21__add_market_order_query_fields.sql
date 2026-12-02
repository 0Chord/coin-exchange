-- 기존 LIMIT 조회 사실에 새 필드의 비해당 값을 명시한다. 원래 필드와 잘못된 타입은 변경하지 않는다.
update order_query.order_record
set record_payload = '{"quoteBudget":null,"executedQuoteAmount":null,"actualFee":null,"unusedQuoteBudget":null,"terminationReason":null,"referencePrice":null}'::jsonb || record_payload;

-- 같은 batch의 재전송 비교에도 같은 조회 기록 형식을 사용한다.
update order_query.applied_batch b
set batch_payload = jsonb_set(
    b.batch_payload,
    '{records}',
    coalesce(
        (select jsonb_agg(
            '{"quoteBudget":null,"executedQuoteAmount":null,"actualFee":null,"unusedQuoteBudget":null,"terminationReason":null,"referencePrice":null}'::jsonb || item.record
            order by item.position
        ) from jsonb_array_elements(b.batch_payload -> 'records') with ordinality as item(record, position)),
        '[]'::jsonb
    )
);

-- 보호 비율이 없던 마켓은 계속 시장가 비활성이다. 기존 소스 정체성 비교에도 이 null을 명시한다.
update order_query.feed_consumer c
set configuration_payload = jsonb_set(
    c.configuration_payload,
    '{contexts}',
    coalesce((select jsonb_object_agg(entry.key,
        case
            when jsonb_typeof(entry.value -> 'market') = 'object'
                and not (entry.value -> 'market' ? 'marketOrderProtectionBps')
            then jsonb_set(entry.value, '{market,marketOrderProtectionBps}', 'null'::jsonb)
            else entry.value
        end
    ) from jsonb_each(c.configuration_payload -> 'contexts') as entry(key, value)), '{}'::jsonb)
)
where jsonb_typeof(c.configuration_payload -> 'contexts') = 'object';
