package com.aihub.gateway.config;

import org.springframework.data.redis.core.script.RedisScript;

final class ConfigSnapshotRedisScripts {

    private static final String VERSIONS = """
            local function magnitude_less(left, right)
                if #left ~= #right then
                    return #left < #right
                end
                return left < right
            end

            local function version_less(left, right)
                local left_negative = string.sub(left, 1, 1) == '-'
                local right_negative = string.sub(right, 1, 1) == '-'
                if left_negative ~= right_negative then
                    return left_negative
                end
                if left_negative then
                    return magnitude_less(string.sub(right, 2), string.sub(left, 2))
                end
                return magnitude_less(left, right)
            end

            local function snapshot_version(payload)
                local sign, digits = string.match(payload, '^#v1|([+-]?)([0-9]+)|')
                if not digits then
                    return nil
                end
                digits = string.gsub(digits, '^0+', '')
                if digits == '' then
                    return '0'
                end
                return sign == '-' and '-' .. digits or digits
            end

            local function wrong_type(reply)
                return type(reply) == 'table' and string.match(reply.err, '^WRONGTYPE ')
            end
            """;

    /** ARGV 为失效版本、TTL 毫秒数。返回删除的快照键数量。 */
    static final RedisScript<Long> INVALIDATE = RedisScript.of(VERSIONS + """
            local floor = redis.call('GET', KEYS[2])
            local advance = not floor or version_less(floor, ARGV[1])
            local current = redis.pcall('GET', KEYS[1])
            if type(current) == 'table' and not wrong_type(current) then
                return current
            end
            if advance then
                floor = ARGV[1]
                redis.call('SET', KEYS[2], floor, 'PX', ARGV[2])
            end
            local version = type(current) == 'string' and snapshot_version(current)
            if current and (not version or version_less(version, floor)) then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    /** ARGV 为候选版本、编码载荷、TTL 毫秒数。 */
    static final RedisScript<String> WRITE_IF_NOT_OLDER = RedisScript.of(VERSIONS + """
            local floor = redis.call('GET', KEYS[2])
            if floor and version_less(ARGV[1], floor) then
                return nil
            end

            local current = redis.pcall('GET', KEYS[1])
            if type(current) == 'table' then
                if not wrong_type(current) then
                    return current
                end
            elseif current and current ~= '' then
                local version = snapshot_version(current)
                if not version or version_less(ARGV[1], version) then
                    return current
                end
            end

            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            return ''
            """, String.class);

    /** ARGV 为观察到的载荷、替代载荷、TTL 毫秒数、候选版本。 */
    static final RedisScript<Long> REPLACE_CORRUPT = RedisScript.of(VERSIONS + """
            local floor = redis.call('GET', KEYS[2])
            if floor and version_less(ARGV[4], floor) then
                return 0
            end

            local current = redis.pcall('GET', KEYS[1])
            if type(current) == 'table' and not wrong_type(current) then
                return current
            end
            if current ~= ARGV[1] then
                return 0
            end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            return 1
            """, Long.class);

    private ConfigSnapshotRedisScripts() {
    }
}
