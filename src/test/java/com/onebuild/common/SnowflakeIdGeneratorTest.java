package com.onebuild.common;

import com.onebuild.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnowflakeIdGeneratorTest {

    private static AppProperties props(int datacenter, int worker) {
        AppProperties props = new AppProperties();
        props.getId().setDatacenterId(datacenter);
        props.getId().setWorkerId(worker);
        return props;
    }

    @Test
    void layoutAndBitsMatchConfiguredDatacenterAndWorker() {
        SnowflakeIdGenerator generator = new SnowflakeIdGenerator(props(3, 7));
        long before = System.currentTimeMillis();
        long id = generator.nextId();
        long after = System.currentTimeMillis();
        assertTrue(id > 0, "雪花 ID 必须为正数");
        assertEquals(3L, (id >> 17) & 31L, "datacenterId 位于 5 位");
        assertEquals(7L, (id >> 12) & 31L, "workerId 位于 5 位");
        long timestamp = (id >> 22) + SnowflakeIdGenerator.EPOCH_MILLIS;
        assertTrue(timestamp >= before && timestamp <= after,
                "41 位时间戳应基于 2025-01-01T00:00:00Z epoch");
        assertEquals(0L, id & 0xFFFL, "首个 ID 序列号为 0");
    }

    @Test
    void sequentialIdsAreUniqueAndMonotonic() {
        SnowflakeIdGenerator generator = new SnowflakeIdGenerator(props(0, 0));
        Set<Long> ids = new HashSet<>();
        long previous = -1L;
        for (int i = 0; i < 20000; i++) {
            long id = generator.nextId();
            assertTrue(id > previous, "单线程序列应严格递增");
            previous = id;
            assertTrue(ids.add(id), "不得产生重复 ID");
        }
        assertEquals(20000, ids.size());
    }

    @Test
    void concurrentGenerationHasNoDuplicates() throws Exception {
        SnowflakeIdGenerator generator = new SnowflakeIdGenerator(props(1, 2));
        int threads = 8;
        int perThread = 2000;
        Set<Long> ids = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        long id = generator.nextId();
                        assertTrue(id > 0);
                        ids.add(id);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals(threads * perThread, ids.size(), "并发生成不得重复");
    }

    @Test
    void sameMillisecondIncrementsSequence() {
        long t = 1_800_000_000_000L;
        FixedClockGenerator generator = new FixedClockGenerator(t);
        long first = generator.nextId();
        long second = generator.nextId();
        assertEquals(0L, first & 0xFFFL);
        assertEquals(1L, second & 0xFFFL);
        assertTrue(second > first);
    }

    @Test
    void smallClockRollbackWaitsForNextMillis() {
        long t = 1_800_000_000_000L;
        FakeClockGenerator generator = new FakeClockGenerator(t, t - 2, t + 1);
        long first = generator.nextId();
        long second = generator.nextId();
        long firstTs = (first >> 22) + SnowflakeIdGenerator.EPOCH_MILLIS;
        long secondTs = (second >> 22) + SnowflakeIdGenerator.EPOCH_MILLIS;
        assertEquals(t, firstTs);
        assertEquals(t + 1, secondTs, "小幅回拨应等待到大于 lastTimestamp 的新毫秒");
        assertTrue(second > first);
    }

    @Test
    void largeClockRollbackIsRejected() {
        long t = 1_800_000_000_000L;
        FakeClockGenerator generator = new FakeClockGenerator(t, t - 50);
        generator.nextId();
        IllegalStateException error = assertThrows(IllegalStateException.class, generator::nextId);
        assertTrue(error.getMessage().contains("时钟回拨"));
    }

    @Test
    void invalidWorkerOrDatacenterConfigRejected() {
        assertThrows(IllegalStateException.class, () -> new SnowflakeIdGenerator(props(32, 0)));
        assertThrows(IllegalStateException.class, () -> new SnowflakeIdGenerator(props(0, 32)));
        assertThrows(IllegalStateException.class, () -> new SnowflakeIdGenerator(props(-1, 0)));
    }

    private static class FixedClockGenerator extends SnowflakeIdGenerator {
        private final long time;

        FixedClockGenerator(long time) {
            super(props(0, 0));
            this.time = time;
        }

        @Override
        protected long currentTimeMillis() {
            return time;
        }
    }

    private static class FakeClockGenerator extends SnowflakeIdGenerator {
        private final long[] times;
        private int index = 0;

        FakeClockGenerator(long... times) {
            super(props(0, 0));
            this.times = times;
        }

        @Override
        protected long currentTimeMillis() {
            int i = Math.min(index++, times.length - 1);
            return times[i];
        }
    }
}
