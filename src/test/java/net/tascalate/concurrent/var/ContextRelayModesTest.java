package net.tascalate.concurrent.var;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Propagation-mode contract. Restricted to ThreadLocal-backed variables so the
 * destructive semantics of optimized() are observable on every JDK.
 */
public class ContextRelayModesTest {

    private ThreadLocal<String> tlStore;
    private ThreadLocal<String> customStore;
    private ContextVar<String> threadLocal;
    private ContextVar<String> custom;

    @Before
    public void setUp() {
        tlStore     = new ThreadLocal<String>();
        threadLocal = ThreadLocalVar.of("modes-tl", tlStore);
        customStore = new ThreadLocal<String>();
        custom      = CustomContextVar.define("modes-custom", customStore::get, customStore::set, customStore::remove);
    }

    @After
    public void tearDown() {
        tlStore.remove();
        customStore.remove();
    }

    @Test
    public void strictSnapshotRestoresAmbient_threadLocal() {
        tlStore.set("Captured");
        ContextRelay<String> frozen = threadLocal.relay().snapshot().strict();

        tlStore.set("Ambient");
        frozen.contextual(() -> assertEquals("Captured", threadLocal.get())).run();
        assertEquals("Ambient", tlStore.get());
    }

    @Test
    public void optimizedSnapshotClearsAmbient_threadLocal() {
        tlStore.set("Captured");
        ContextRelay<String> frozen = threadLocal.relay().snapshot().optimized();

        tlStore.set("Ambient");
        frozen.contextual(() -> assertEquals("Captured", threadLocal.get())).run();
        assertNull("optimized mode is destructive to ambient values", tlStore.get());
    }

    @Test
    public void strictSnapshotRestoresAmbient_custom() {
        customStore.set("Captured");
        ContextRelay<String> frozen = custom.relay().snapshot().strict();

        customStore.set("Ambient");
        frozen.contextual(() -> assertEquals("Captured", custom.get())).run();
        assertEquals("Ambient", customStore.get());
    }

    @Test
    public void optimizedSnapshotClearsAmbient_custom() {
        customStore.set("Captured");
        ContextRelay<String> frozen = custom.relay().snapshot().optimized();

        customStore.set("Ambient");
        frozen.contextual(() -> assertEquals("Captured", custom.get())).run();
        assertNull(customStore.get());
    }

    @Test
    public void strictOnDynamicRelayStillCapturesFreshValue() {
        ContextRelay<String> strict = threadLocal.relay().strict();
        tlStore.set("A");
        Runnable wrapped = strict.contextual(() -> assertEquals("A", threadLocal.get()));
        tlStore.set("B");
        wrapped.run();
        assertEquals("B", tlStore.get());
    }

    @Test
    public void modeSwitchKeepsCapturedValue() {
        tlStore.set("Captured");
        ContextRelay<String> frozen = threadLocal.relay().snapshot();

        tlStore.set("Ambient");
        frozen.strict().contextual(() -> assertEquals("Captured", threadLocal.get())).run();
        assertEquals("Ambient", tlStore.get());

        frozen.optimized().contextual(() -> assertEquals("Captured", threadLocal.get())).run();
        assertNull(tlStore.get());
    }

    @Test
    public void strictRestoresAmbientAfterException() {
        tlStore.set("Captured");
        ContextRelay<String> frozen = threadLocal.relay().snapshot().strict();

        tlStore.set("Ambient");
        try {
            frozen.contextual((Runnable)() -> { throw new IllegalStateException("boom"); }).run();
            fail("exception must propagate");
        } catch (IllegalStateException expected) {
            assertEquals("boom", expected.getMessage());
        }
        assertEquals("Ambient", tlStore.get());
    }

    @Test
    public void optimizedClearsAmbientAfterException() {
        tlStore.set("Captured");
        ContextRelay<String> frozen = threadLocal.relay().snapshot().optimized();

        tlStore.set("Ambient");
        try {
            frozen.contextual((Runnable)() -> { throw new IllegalStateException("boom"); }).run();
            fail("exception must propagate");
        } catch (IllegalStateException expected) {
            // expected
        }
        assertNull(tlStore.get());
    }

    @Test
    public void nestedStrictBlocksUnwindInOrder() {
        tlStore.set("Outer");
        ContextRelay<String> outer = threadLocal.relay().snapshot().strict();
        tlStore.set("Middle");
        ContextRelay<String> middle = threadLocal.relay().snapshot().strict();

        tlStore.set("Ambient");
        outer.contextual(() -> {
            assertEquals("Outer", threadLocal.get());
            middle.contextual(() -> assertEquals("Middle", threadLocal.get())).run();
            assertEquals("Outer", threadLocal.get());
        }).run();
        assertEquals("Ambient", tlStore.get());
    }

    @Test
    public void strictMergedRelayRestoresEveryAmbientValue() {
        ContextRelay<?> merged = threadLocal.relay().and(custom.relay());
        ContextRelay<?> frozen = tlStore.get() == null
            ? withAmbient("P", "C", () -> merged.snapshot().strict())
            : withAmbient("P", "C", () -> merged.snapshot().strict());

        tlStore.set("AmbientT");
        customStore.set("AmbientC");
        frozen.contextual(() -> {
            assertEquals("P", threadLocal.get());
            assertEquals("C", custom.get());
        }).run();
        assertEquals("AmbientT", tlStore.get());
        assertEquals("AmbientC", customStore.get());
    }

    private ContextRelay<?> withAmbient(String tl, String cu, java.util.function.Supplier<ContextRelay<?>> body) {
        tlStore.set(tl);
        customStore.set(cu);
        try {
            return body.get();
        } finally {
            tlStore.remove();
            customStore.remove();
        }
    }
}