package com.aihub.gateway.config;

import org.springframework.data.redis.core.script.RedisScript;

final class ConfigSnapshotRedisScripts {

    /** ARGV 为候选版本、编码载荷、TTL 毫秒数。需要 Java 检查当前载荷时返回该值。 */
    static final RedisScript<String> WRITE_IF_NOT_OLDER = RedisScript.of("""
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

            local current = redis.pcall('GET', KEYS[1])
            if type(current) == 'table' then
                if not string.match(current.err, '^WRONGTYPE ') then
                    return current
                end
            elseif current and current ~= '' then
                local sign, digits = string.match(current, '^#v1|([+-]?)([0-9]+)|')
                if not digits then
                    return current
                end
                digits = string.gsub(digits, '^0+', '')
                local current_version = '0'
                if digits ~= '' then
                    current_version = sign == '-' and '-' .. digits or digits
                end
                if version_less(ARGV[1], current_version) then
                    return current
                end
            end

            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            return ''
            """, String.class);

    /** ARGV 为观察到的载荷、替代载荷、TTL 毫秒数。 */
    static final RedisScript<Long> REPLACE_CORRUPT = RedisScript.of("""
            local current = redis.pcall('GET', KEYS[1])
            if type(current) == 'table' and not string.match(current.err, '^WRONGTYPE ') then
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
