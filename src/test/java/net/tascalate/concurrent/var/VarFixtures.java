package net.tascalate.concurrent.var;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Factories for the three context-variable kinds exercised by the relay tests.
 * All custom / thread-local stores are created fresh per call, so tests never share state.
 */
final class VarFixtures {

    /** Creates a named context variable of a particular kind. */
    interface Factory {
        ContextVar<String> create(String name);
    }

    private VarFixtures() {}

    /** Platform-default storage: ThreadLocal on JDK 8-24, ScopedValue on JDK 25+. */
    static ContextVar<String> platform(String name) {
        return ContextVar.newInstance(name);
    }

    /** Explicit thread-local storage on every JDK. */
    static ContextVar<String> threadLocal(String name) {
        return ThreadLocalVar.of(name, new ThreadLocal<String>());
    }

    /** Custom store adapted over a plain ThreadLocal. */
    static ContextVar<String> custom(String name) {
        ThreadLocal<String> store = new ThreadLocal<String>();
        return CustomContextVar.define(name, store::get, store::set, store::remove);
    }

    /** Custom store that records every read / write / clear, for leak and apply-count checks. */
    static final class RecordingStore {
        final ThreadLocal<String> store = new ThreadLocal<String>();
        final AtomicInteger reads  = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final AtomicInteger clears = new AtomicInteger();

        ContextVar<String> var(String name) {
            return CustomContextVar.define(
                name,
                () -> { reads.incrementAndGet(); return store.get(); },
                v  -> { writes.incrementAndGet(); store.set(v); },
                () -> { clears.incrementAndGet(); store.remove(); }
            );
        }

        void reset() {
            store.remove();
            reads.set(0);
            writes.set(0);
            clears.set(0);
        }
    }

    /** Unchecked await, usable inside a Supplier lambda. */
    static void awaitQuietly(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}