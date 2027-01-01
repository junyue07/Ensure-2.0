package com.ensure.proxy.config;

import java.util.UUID;

/** UTC 分钟起点、实例内快照序号及该分钟的累计值。 */
public record Minute(String site, UUID instance, long minute, long seq, long first, long last,
                     long requests, long blocked, long alerts, long limited, long banned,
                     long masked, long partial, long replaced, long hidden, long fallback) {
    public Minute {
        if (instance==null || site==null || minute%60000!=0 || seq<1 || first<minute ||
            last<first || last>minute+60000 || requests<0 || blocked<0 || alerts<0 || limited<0 ||
            banned<0 || masked<0 || partial<0 || replaced<0 || hidden<0 || fallback<0 ||
            masked>requests || fallback>requests || blocked+alerts+limited+banned>requests)
            throw new IllegalArgumentException("分钟快照无效");
    }
}
