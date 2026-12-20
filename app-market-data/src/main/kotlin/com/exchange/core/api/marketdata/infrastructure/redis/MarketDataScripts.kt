package com.exchange.core.api.marketdata.infrastructure.redis

internal object MarketDataScripts {
    val READ_MARKET =
        """
        local raw = redis.call('GET', KEYS[1])
        local wantFrame = ARGV[2] ~= ''
        if not raw then
            if ARGV[3] == '1' or (#KEYS > 2 and redis.call('EXISTS', unpack(KEYS, 3)) > 0) then
                local frame = wantFrame and redis.call('GET', KEYS[2])
                return {false, frame, '1'}
            end
            return {false, false, false}
        end
        if not wantFrame then return {raw, false, false} end
        local decoded, catalog = pcall(cjson.decode, raw)
        if not decoded or type(catalog) ~= 'table' then return {raw, false, false} end
        local version = catalog.configurationVersion
        if type(version) ~= 'string' or not string.match(version, '^[1-9][0-9]*$') then return {raw, false, false} end
        local frame = redis.call('GET', ARGV[1] .. version .. ARGV[2])
        return {raw, frame, false}
        """.trimIndent()

    private val VERIFY_STREAMS =
        """
        for i = 3, #KEYS do
            local value = redis.call('GET', KEYS[i])
            local verified = redis.call('HGET', KEYS[2], 'verified:' .. KEYS[i])
            if not value or not verified or redis.sha1hex(value) ~= verified then return 0 end
        end
        """.trimIndent()

    val VERIFY_CATALOG =
        """
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
        $VERIFY_STREAMS
        return 1
        """.trimIndent()

    // Lua 숫자만으로 64비트 구성 버전을 모두 정확히 비교할 수 없다.
    val PUBLISH_CATALOG =
        """
        local now = redis.call('TIME')
        if tonumber(ARGV[3]) <= tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000) then return 0 end
        local current = redis.pcall('GET', KEYS[1])
        if current == ARGV[2] then return 1 end
        if type(current) == 'string' then
            local decoded, catalog = pcall(cjson.decode, current)
            if decoded and type(catalog) == 'table' then
                local version = catalog.configurationVersion
                if type(version) == 'string' then
                    if #version > #ARGV[1] or (#version == #ARGV[1] and version > ARGV[1]) then return 0 end
                    local policy = catalog.policyVersion or '0'
                    if type(policy) ~= 'string' then return 0 end
                    if #policy > #ARGV[5] or (#policy == #ARGV[5] and policy > ARGV[5]) then return 0 end
                    if policy == ARGV[5] and policy ~= '0' then
                        if version ~= ARGV[1] or catalog.publicHash ~= ARGV[6] then return 0 end
                    end
                    if version == ARGV[1] and policy == ARGV[5] and current ~= ARGV[4] then return 0 end
                end
            end
        end
        $VERIFY_STREAMS
        redis.call('SET', KEYS[1], ARGV[2])
        return 1
        """.trimIndent()

    /** 순번은 후퇴를 막고, 지문은 공개 시점까지 검사한 시세 원문이 유지됐는지 확인한다. */
    val WRITE_NEWER_SNAPSHOT =
        """
        local function lower(next, previous)
            return #next < #previous or (#next == #previous and next < previous)
        end
        local expires = tonumber(ARGV[2])
        local now = redis.call('TIME')
        if expires <= tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000) then return 0 end
        if redis.call('PEXPIRETIME', KEYS[1]) > expires then return 0 end
        local sequence = ARGV[3]
        local source = ARGV[4]
        if sequence ~= '' then
            local previous = redis.call('HGET', KEYS[2], KEYS[1])
            if previous then
                local priorSequence, priorSource = string.match(previous, '^([0-9]+):([0-9]*)$')
                if not priorSequence or lower(sequence, priorSequence) or lower(source, priorSource) then return 0 end
            end
        end
        if sequence ~= '' and ARGV[5] == '1' then
            redis.call('HSET', KEYS[2], KEYS[1], sequence .. ':' .. source, 'verified:' .. KEYS[1], redis.sha1hex(ARGV[1]))
        else
            redis.call('HDEL', KEYS[2], 'verified:' .. KEYS[1])
        end
        redis.call('SET', KEYS[1], ARGV[1], 'PXAT', ARGV[2])
        return 1
        """.trimIndent()
}
