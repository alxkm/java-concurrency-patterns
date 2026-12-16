package org.alxkm.benchmark;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.GroupThreads;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

/**
 * Four ways to read two numbers that belong together, measured.
 * <p>
 * Readers of a ReentrantReadWriteLock do not wait for each other, which sounds as if they cost each other
 * nothing. But each of them writes to the lock, once to say it is reading and once to say it is done, and
 * those writes all go to the same cache line. An optimistic read of a StampedLock writes nothing at all.
 * Neither does reading an immutable pair through a volatile field.
 * <p>
 * With one thread the read lock costs as much as synchronized. With eight it is slower than synchronized,
 * although its readers never wait for each other, while the two that write nothing get faster with every
 * thread. The read lock pays when a read takes long, not when there are many short ones.
 * <p>
 * The first four only read, so run them at two thread counts. In the groups seven threads read and one
 * writes, with some work of its own between two writes; the read line of each group is the one to compare.
 * <pre>
 *   ./gradlew jmh -PjmhArgs="PairReadBenchmark.readOnly -t 1"
 *   ./gradlew jmh -PjmhArgs="PairReadBenchmark.readOnly -t 8"
 *   ./gradlew jmh -PjmhArgs="PairReadBenchmark.*Writer"
 * </pre>
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
public class PairReadBenchmark {

    /**
     * What the writer does between two writes, in JMH's units of work.
     */
    private static final int WORK_BETWEEN_WRITES = 500;

    private record Pair(long left, long right) {
    }

    private final Object monitor = new Object();
    private final ReentrantReadWriteLock readWriteLock = new ReentrantReadWriteLock();
    private final StampedLock stampedLock = new StampedLock();
    private long left;
    private long right;
    private volatile Pair pair = new Pair(0, 0);

    @Benchmark
    public long readOnlySynchronized() {
        synchronized (monitor) {
            return left + right;
        }
    }

    @Benchmark
    public long readOnlyReadLock() {
        readWriteLock.readLock().lock();
        try {
            return left + right;
        } finally {
            readWriteLock.readLock().unlock();
        }
    }

    @Benchmark
    public long readOnlyOptimistic() {
        long stamp = stampedLock.tryOptimisticRead();
        long sum = left + right;
        if (stampedLock.validate(stamp)) {
            return sum;
        }
        stamp = stampedLock.readLock();
        try {
            return left + right;
        } finally {
            stampedLock.unlockRead(stamp);
        }
    }

    @Benchmark
    public long readOnlyVolatilePair() {
        Pair now = pair;
        return now.left() + now.right();
    }

    @Benchmark
    @Group("synchronizedWithAWriter")
    @GroupThreads(7)
    public long synchronizedRead() {
        return readOnlySynchronized();
    }

    @Benchmark
    @Group("synchronizedWithAWriter")
    @GroupThreads(1)
    public void synchronizedWrite() {
        Blackhole.consumeCPU(WORK_BETWEEN_WRITES);
        synchronized (monitor) {
            left++;
            right--;
        }
    }

    @Benchmark
    @Group("readLockWithAWriter")
    @GroupThreads(7)
    public long readLockRead() {
        return readOnlyReadLock();
    }

    @Benchmark
    @Group("readLockWithAWriter")
    @GroupThreads(1)
    public void readLockWrite() {
        Blackhole.consumeCPU(WORK_BETWEEN_WRITES);
        readWriteLock.writeLock().lock();
        try {
            left++;
            right--;
        } finally {
            readWriteLock.writeLock().unlock();
        }
    }

    @Benchmark
    @Group("optimisticWithAWriter")
    @GroupThreads(7)
    public long optimisticRead() {
        return readOnlyOptimistic();
    }

    @Benchmark
    @Group("optimisticWithAWriter")
    @GroupThreads(1)
    public void optimisticWrite() {
        Blackhole.consumeCPU(WORK_BETWEEN_WRITES);
        long stamp = stampedLock.writeLock();
        try {
            left++;
            right--;
        } finally {
            stampedLock.unlockWrite(stamp);
        }
    }

    @Benchmark
    @Group("volatilePairWithAWriter")
    @GroupThreads(7)
    public long volatilePairRead() {
        return readOnlyVolatilePair();
    }

    /**
     * Only one thread writes, so reading the pair and replacing it needs no compare-and-set.
     */
    @Benchmark
    @Group("volatilePairWithAWriter")
    @GroupThreads(1)
    public void volatilePairWrite() {
        Blackhole.consumeCPU(WORK_BETWEEN_WRITES);
        Pair now = pair;
        pair = new Pair(now.left() + 1, now.right() - 1);
    }
}
