package com.aihub.common.config;

/** 一次脚本执行返回每个渠道熔断键的存在状态。 */
public final class ChannelCircuitScript {

    /** 按 KEYS 的原始顺序返回 0 或 1。 */
    public static final String READ_FLAGS = """
            local flags = {}
            for i, key in ipairs(KEYS) do
                flags[i] = redis.call('EXISTS', key)
            end
            return flags
            """;

    private ChannelCircuitScript() {
    }
}
