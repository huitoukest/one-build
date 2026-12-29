package com.onebuild.common;

import com.onebuild.config.AppProperties;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * 雪花 ID 生成器（2.5）：1 位符号 0 + 41 位毫秒时间戳 + 5 位数据中心 + 5 位工作节点 + 12 位序列号。
 *
 * <p>epoch 固定 2025-01-01T00:00:00Z；单机默认 datacenter=0/worker=0；
 * 线程安全、同毫秒序列递增、时钟回拨小幅等待/大幅拒绝，删除后不可复用。</p>
 */
@Component
public class SnowflakeIdGenerator {

    public static final long EPOCH_MILLIS = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli();
    private static final long WORKER_BITS = 5L;
    private static final long DATACENTER_BITS = 5L;
    private static final long SEQUENCE_BITS = 12L;
    private static final long MAX_WORKER = (1L << WORKER_BITS) - 1;
    private static final long MAX_DATACENTER = (1L << DATACENTER_BITS) - 1;
    private static final long SEQUENCE_MASK = (1L << SEQUENCE_BITS) - 1;
    private static final long WORKER_SHIFT = SEQUENCE_BITS;
    private static final long DATACENTER_SHIFT = SEQUENCE_BITS + WORKER_BITS;
    private static final long TIMESTAMP_SHIFT = SEQUENCE_BITS + WORKER_BITS + DATACENTER_BITS;
    private static final long MAX_CLOCK_BACKWARD_WAIT_MILLIS = 5L;

    private final long datacenterId;
    private final long workerId;
    private long lastTimestamp = -1L;
    private long sequence = 0L;

    public SnowflakeIdGenerator(AppProperties props) {
        int dc = props.getId() == null ? 0 : props.getId().getDatacenterId();
        int wk = props.getId() == null ? 0 : props.getId().getWorkerId();
        if (dc < 0 || dc > MAX_DATACENTER) {
            throw new IllegalStateException("one-build.id.datacenter-id 必须在 0..31");
        }
        if (wk < 0 || wk > MAX_WORKER) {
            throw new IllegalStateException("one-build.id.worker-id 必须在 0..31");
        }
        this.datacenterId = dc;
        this.workerId = wk;
    }

    /** 当前毫秒时钟（可覆写以测试时钟回拨）。 */
    protected long currentTimeMillis() {
        return System.currentTimeMillis();
    }

    /** 生成下一个雪花 ID（正数 long）。 */
    public synchronized long nextId() {
        long timestamp = currentTimeMillis();
        if (timestamp < lastTimestamp) {
            long diff = lastTimestamp - timestamp;
            if (diff > MAX_CLOCK_BACKWARD_WAIT_MILLIS) {
                throw new IllegalStateException("系统时钟回拨过大，拒绝生成雪花 ID: " + diff + "ms");
            }
            timestamp = waitNextMillis(lastTimestamp);
        }
        if (timestamp == lastTimestamp) {
            sequence = (sequence + 1) & SEQUENCE_MASK;
            if (sequence == 0) {
                timestamp = waitNextMillis(lastTimestamp);
            }
        } else {
            sequence = 0L;
        }
        lastTimestamp = timestamp;
        return ((timestamp - EPOCH_MILLIS) << TIMESTAMP_SHIFT)
                | (datacenterId << DATACENTER_SHIFT)
                | (workerId << WORKER_SHIFT)
                | sequence;
    }

    private long waitNextMillis(long last) {
        long timestamp = currentTimeMillis();
        while (timestamp <= last) {
            Thread.onSpinWait();
            timestamp = currentTimeMillis();
        }
        return timestamp;
    }
}
