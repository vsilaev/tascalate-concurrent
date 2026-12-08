package net.tascalate.concurrent.var;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Relay decoration of executors: capture at submission time, frozen snapshots,
 * and absence of context leaks on pooled worker threads.
 */
public class ContextRelayAsyncTest {

    private static final long TIMEOUT = 10;

    private ThreadLocal<String> store;
    private ContextVar<String> var;
    private ContextRelay<String> relay;
    private ExecutorService raw;
    private ScheduledExecutorService scheduledRaw;

    private final Callable<String> readVar = () -> var.get();

    @Before
    public void setUp() {
        store        = new ThreadLocal<String>();
        var          = ThreadLocalVar.of("async", store);
        relay        = var.relay();
        raw          = Executors.newFixedThreadPool(2);
        scheduledRaw = Executors.newScheduledThreadPool(1);
    }

    @After
    public void tearDown() throws Exception {
        store.remove();
        raw.shutdownNow();
        scheduledRaw.shutdownNow();
        raw.awaitTermination(TIMEOUT, TimeUnit.SECONDS);
        scheduledRaw.awaitTermination(TIMEOUT, TimeUnit.SECONDS);
    }

    // ====================================================================
    // Executor
    // ====================================================================

    @Test(timeout = 30_000)
    public void executorCapturesContextAtExecuteTime() throws Exception {
        Executor plain = raw;
        Executor contextual = relay.contextual(plain);

        AtomicReference<String> seen = new AtomicReference<String>();
        CountDownLatch done = new CountDownLatch(1);

        store.set("A");
        contextual.execute(() -> { seen.set(var.get()); done.countDown(); });
        store.remove();

        assertTrue(done.await(TIMEOUT, TimeUnit.SECONDS));
        assertEquals("A", seen.get());
    }

    @Test(timeout = 30_000)
    public void executorServiceCapturesContextAtSubmitTime() throws Exception {
        ExecutorService contextual = relay.contextual(raw);

        store.set("A");
        Future<String> result = contextual.submit(readVar);
        store.remove();

        assertEquals("A", result.get(TIMEOUT, TimeUnit.SECONDS));
    }

    @Test(timeout = 30_000)
    public void differentSubmissionsInheritDifferentContexts() throws Exception {
        ExecutorService contextual = relay.contextual(raw);

        store.set("A");
        Future<String> first = contextual.submit(readVar);
        store.set("B");
        Future<String> second = contextual.submit(readVar);
        store.remove();

        assertEquals("A", first.get(TIMEOUT, TimeUnit.SECONDS));
        assertEquals("B", second.get(TIMEOUT, TimeUnit.SECONDS));
    }

    @Test(timeout = 30_000)
    public void snapshotRelayAppliesFrozenValueToEveryTask() throws Exception {
        store.set("Frozen");
        ContextRelay<String> frozen = relay.snapshot();
        ExecutorService contextual = frozen.contextual(raw);

        store.set("Ambient");
        Future<String> first = contextual.submit(readVar);
        store.set("Another");
        Future<String> second = contextual.submit(readVar);
        store.remove();

        assertEquals("Frozen", first.get(TIMEOUT, TimeUnit.SECONDS));
        assertEquals("Frozen", second.get(TIMEOUT, TimeUnit.SECONDS));
    }

    @Test(timeout = 30_000)
    public void invokeAllCapturesContextAtCallTime() throws Exception {
        ExecutorService contextual = relay.contextual(raw);
        List<Callable<String>> tasks = Arrays.asList(readVar, readVar, readVar);

        store.set("A");
        List<Future<String>> results = contextual.invokeAll(tasks);
        store.remove();

        assertEquals(3, results.size());
        for (Future<String> f : results) {
            assertEquals("A", f.get(TIMEOUT, TimeUnit.SECONDS));
        }
    }

    @Test(timeout = 30_000)
    public void invokeAnyCapturesContextAtCallTime() throws Exception {
        ExecutorService contextual = relay.contextual(raw);
        List<Callable<String>> tasks = Arrays.asList(readVar, readVar);

        store.set("A");
        String result = contextual.invokeAny(tasks);
        store.remove();

        assertEquals("A", result);
    }

    @Test(timeout = 30_000)
    public void workerThreadDoesNotRetainContextAfterTask() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            ExecutorService contextual = relay.contextual(single);

            store.set("A");
            assertEquals("A", contextual.submit(readVar).get(TIMEOUT, TimeUnit.SECONDS));
            store.remove();

            // Same worker thread, undecorated submission -> no context must remain.
            assertNull(single.submit(readVar).get(TIMEOUT, TimeUnit.SECONDS));
        } finally {
            single.shutdownNow();
            single.awaitTermination(TIMEOUT, TimeUnit.SECONDS);
        }
    }

    @Test(timeout = 30_000)
    public void mergedRelayPropagatesAllVariablesToWorker() throws Exception {
        ThreadLocal<String> otherStore = new ThreadLocal<String>();
        ContextVar<String> other = ThreadLocalVar.of("async-other", otherStore);
        ContextRelay<?> merged = ContextVar.relay(var, other);
        ExecutorService contextual = merged.contextual(raw);

        Callable<String> readBoth = () -> var.get() + "/" + other.get();
        store.set("A");
        otherStore.set("B");
        Future<String> result = contextual.submit(readBoth);
        store.remove();
        otherStore.remove();

        assertEquals("A/B", result.get(TIMEOUT, TimeUnit.SECONDS));
    }

    @Test(timeout = 30_000)
    public void compositeRelayPropagatesLiveAndFrozenMembersToWorker() throws Exception {
        ThreadLocal<String> otherStore = new ThreadLocal<String>();
        ContextVar<String> other = ThreadLocalVar.of("async-frozen", otherStore);
        ContextRelay<?> mixed = var.relay().and(other.bind("Frozen").relay());
        ExecutorService contextual = mixed.contextual(raw);

        Callable<String> readBoth = () -> var.get() + "/" + other.get();
        store.set("Live");
        otherStore.set("Ambient");
        Future<String> result = contextual.submit(readBoth);
        store.remove();
        otherStore.remove();

        assertEquals("Live/Frozen", result.get(TIMEOUT, TimeUnit.SECONDS));
    }

    @Test(timeout = 30_000)
    public void platformNeutralVarPropagatesToWorker() throws Exception {
        ContextVar<String> platform = ContextVar.newInstance("async-platform");
        ExecutorService contextual = platform.relay().contextual(raw);
        Callable<String> read = () -> platform.get();

        Future<String> result = platform.supplyWith("A", () -> contextual.submit(read));
        assertEquals("A", result.get(TIMEOUT, TimeUnit.SECONDS));
    }

    @Test(timeout = 30_000)
    public void customVarPropagatesToWorker() throws Exception {
        ThreadLocal<String> customStore = new ThreadLocal<String>();
        ContextVar<String> custom =
            CustomContextVar.define("async-custom", customStore::get, customStore::set, customStore::remove);
        ExecutorService contextual = custom.relay().contextual(raw);
        Callable<String> read = () -> custom.get();

        customStore.set("A");
        Future<String> result = contextual.submit(read);
        customStore.remove();

        assertEquals("A", result.get(TIMEOUT, TimeUnit.SECONDS));
    }

    // ====================================================================
    // ScheduledExecutorService
    // ====================================================================

    @Test(timeout = 30_000)
    public void scheduleCapturesContextAtSchedulingTime() throws Exception {
        ScheduledExecutorService contextual = relay.contextual(scheduledRaw);

        store.set("A");
        ScheduledFuture<String> result = contextual.schedule(readVar, 20, TimeUnit.MILLISECONDS);
        store.remove();

        assertEquals("A", result.get(TIMEOUT, TimeUnit.SECONDS));
    }

    @Test(timeout = 30_000)
    public void periodicTaskReusesSnapshotTakenAtSchedulingTime() throws Exception {
        ScheduledExecutorService contextual = relay.contextual(scheduledRaw);
        List<String> observed = new CopyOnWriteArrayList<String>();
        CountDownLatch latch = new CountDownLatch(3);

        store.set("A");
        ScheduledFuture<?> handle = contextual.scheduleAtFixedRate(() -> {
            observed.add(var.get());
            latch.countDown();
        }, 0, 10, TimeUnit.MILLISECONDS);
        store.set("B");

        try {
            assertTrue(latch.await(TIMEOUT, TimeUnit.SECONDS));
        } finally {
            handle.cancel(true);
            store.remove();
        }

        assertFalse(observed.isEmpty());
        for (String value : new ArrayList<String>(observed)) {
            assertEquals("every repetition reuses the scheduling-time snapshot", "A", value);
        }
    }

    @Test(timeout = 30_000)
    public void snapshotRelayScheduledTaskIgnoresLaterAmbientChanges() throws Exception {
        store.set("Frozen");
        ScheduledExecutorService contextual = relay.snapshot().contextual(scheduledRaw);

        store.set("Ambient");
        ScheduledFuture<String> result = contextual.schedule(readVar, 20, TimeUnit.MILLISECONDS);
        store.remove();

        assertEquals("Frozen", result.get(TIMEOUT, TimeUnit.SECONDS));
    }
}