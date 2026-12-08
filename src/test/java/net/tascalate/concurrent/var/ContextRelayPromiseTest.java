package net.tascalate.concurrent.var;

import static org.junit.Assert.*;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.tascalate.concurrent.CompletableTask;
import net.tascalate.concurrent.DependentPromise;
import net.tascalate.concurrent.Promise;

/**
 * Relay decoration of Promise chains: per-registration resolution for dynamic
 * relays, one fixed snapshot for snapshot relays, and undecoration via unwrap().
 */
public class ContextRelayPromiseTest {

    private static final long TIMEOUT = 10;

    private ThreadLocal<String> store;
    private ContextVar<String> var;
    private ContextRelay<String> relay;
    private ExecutorService executor;

    @Before
    public void setUp() {
        store    = new ThreadLocal<String>();
        var      = ThreadLocalVar.of("promise", store);
        relay    = var.relay();
        executor = Executors.newFixedThreadPool(2);
    }

    @After
    public void tearDown() throws Exception {
        store.remove();
        executor.shutdownNow();
        executor.awaitTermination(TIMEOUT, TimeUnit.SECONDS);
    }

    private Promise<String> asyncBase() {
        return CompletableTask.supplyAsync(() -> "x", executor);
    }

    private <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(TIMEOUT, TimeUnit.SECONDS);
    }

    @Test(timeout = 30_000)
    public void contextualPromisePropagatesContextToCallback() throws Exception {
        Promise<String> contextual = relay.contextualPromise(asyncBase());

        store.set("A");
        CompletionStage<String> mapped = contextual.thenApply(s -> s + var.get());
        store.remove();

        assertEquals("xA", await(mapped));
    }

    @Test(timeout = 30_000)
    public void dynamicRelayCapturesContextPerChainedStage() throws Exception {
        Promise<String> contextual = relay.contextualPromise(asyncBase());

        store.set("A");
        CompletionStage<String> first = contextual.thenApply(s -> var.get());
        store.set("B");
        CompletionStage<String> second = first.thenApply(s -> s + var.get());
        store.remove();

        assertEquals("AB", await(second));
    }

    @Test(timeout = 30_000)
    public void snapshotRelayAppliesOneValueToAllStages() throws Exception {
        store.set("Frozen");
        ContextRelay<String> frozen = relay.snapshot();
        Promise<String> contextual = frozen.contextualPromise(asyncBase());

        store.set("A");
        CompletionStage<String> first = contextual.thenApply(s -> var.get());
        store.set("B");
        CompletionStage<String> second = first.thenApply(s -> s + var.get());
        store.remove();

        assertEquals("FrozenFrozen", await(second));
    }

    @Test(timeout = 30_000)
    public void boundValueRelayAppliesOverrideToPromiseChain() throws Exception {
        ContextRelay<?> altered = relay.and(var.bind("New Value").relay());
        Promise<String> contextual = altered.contextualPromise(asyncBase());

        store.set("Ambient");
        CompletionStage<String> mapped = contextual.thenApply(s -> var.get());
        store.remove();

        assertEquals("New Value", await(mapped));
    }

    @Test(timeout = 30_000)
    public void contextualPromisesFunctionDecoratesPromise() throws Exception {
        Function<Promise<String>, Promise<String>> decorator = relay.contextualPromises();
        Promise<String> contextual = decorator.apply(asyncBase());

        store.set("A");
        CompletionStage<String> mapped = contextual.thenApply(s -> var.get());
        store.remove();

        assertEquals("A", await(mapped));
    }

    @Test(timeout = 30_000)
    public void contextualPromisesFunctionIsReusableAcrossPromises() throws Exception {
        store.set("Frozen");
        Function<Promise<String>, Promise<String>> decorator = relay.snapshot().contextualPromises();
        store.remove();

        store.set("A");
        CompletionStage<String> first = decorator.apply(asyncBase()).thenApply(s -> var.get());
        store.set("B");
        CompletionStage<String> second = decorator.apply(asyncBase()).thenApply(s -> var.get());
        store.remove();

        assertEquals("Frozen", await(first));
        assertEquals("Frozen", await(second));
    }

    @Test(timeout = 30_000)
    public void dependentPromiseDecorationPreservesType() throws Exception {
        DependentPromise<String> base = asyncBase().dependent();
        DependentPromise<String> contextual = relay.contextualDependentPromise(base);
        assertNotNull(contextual);

        store.set("A");
        CompletionStage<String> mapped = contextual.thenApply(s -> var.get());
        store.remove();

        assertEquals("A", await(mapped));
    }

    @Test(timeout = 30_000)
    public void contextualDependentPromisesFunctionDecorates() throws Exception {
        Function<DependentPromise<String>, DependentPromise<String>> decorator =
            relay.contextualDependentPromises();
        DependentPromise<String> contextual = decorator.apply(asyncBase().dependent());

        store.set("A");
        CompletionStage<String> mapped = contextual.thenApply(s -> var.get());
        store.remove();

        assertEquals("A", await(mapped));
    }

    @Test(timeout = 30_000)
    public void compositeRelayPropagatesLiveAndFrozenMembersToCallbacks() throws Exception {
        ThreadLocal<String> otherStore = new ThreadLocal<String>();
        ContextVar<String> other = ThreadLocalVar.of("promise-other", otherStore);
        ContextRelay<?> mixed = var.relay().and(other.bind("Frozen").relay());

        Promise<String> contextual = mixed.contextualPromise(asyncBase());

        store.set("Live");
        otherStore.set("Ambient");
        CompletionStage<String> mapped = contextual.thenApply(s -> var.get() + "/" + other.get());
        store.remove();
        otherStore.remove();

        assertEquals("Live/Frozen", await(mapped));
    }

    @Test(timeout = 30_000)
    public void unwrapStopsContextPropagation() throws Exception {
        // Gate the source so callbacks are guaranteed to run on a worker thread.
        CountDownLatch gate = new CountDownLatch(1);
        Promise<String> base = CompletableTask.supplyAsync(() -> {
            VarFixtures.awaitQuietly(gate);
            return "x";
        }, executor);

        Promise<String> contextual = relay.contextualPromise(base);
        Promise<String> plain = contextual.unwrap();

        store.set("A");
        CompletionStage<String> mapped = plain.thenApply(s -> var.get());
        store.remove();
        gate.countDown();

        assertNull("undecorated stage must not see relayed context", await(mapped));
    }

    @Test(timeout = 30_000)
    public void contextDoesNotLeakOnPromiseWorkerThread() throws Exception {
        Promise<String> contextual = relay.contextualPromise(asyncBase());

        store.set("A");
        CompletionStage<String> mapped = contextual.thenApply(s -> var.get());
        store.remove();
        assertEquals("A", await(mapped));

        // Undecorated follow-up on the same pool must observe no residual context.
        CompletionStage<String> plain = mapped.thenApplyAsync(s -> var.get(), executor);
        assertNull(await(plain));
    }
}