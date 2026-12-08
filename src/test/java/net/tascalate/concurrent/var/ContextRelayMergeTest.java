package net.tascalate.concurrent.var;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Structural relay merging: flattening, right-biased dedup by variable identity,
 * flavor normalization, and composite conversions.
 */
public class ContextRelayMergeTest {

    private ThreadLocal<String> tlStore;
    private ThreadLocal<String> customStore;

    private ContextVar<String> platform;
    private ContextVar<String> threadLocal;
    private ContextVar<String> custom;
    private ContextVar<String> extra;

    @Before
    public void setUp() {
        platform    = ContextVar.newInstance("platform");
        tlStore     = new ThreadLocal<String>();
        threadLocal = ThreadLocalVar.of("threadLocal", tlStore);
        customStore = new ThreadLocal<String>();
        custom      = CustomContextVar.define("custom", customStore::get, customStore::set, customStore::remove);
        extra       = ContextVar.newInstance("extra");
    }

    @After
    public void tearDown() {
        tlStore.remove();
        customStore.remove();
    }

    // ====================================================================
    // Major scenario: override a live relay with an explicitly bound value
    // ====================================================================

    @Test
    public void boundValueOverridesLiveRelayForSameVariable() {
        ContextVar<String> varA = ContextVar.newInstance("VAR_A");
        ContextRelay<String> defaultRelay = varA.relay();

        ContextRelay<?> altered = defaultRelay.and(varA.bind("New Value").relay());

        altered.contextual(() -> assertEquals("New Value", varA.get())).run();
    }

    @Test
    public void boundValueOverrideWinsOverAnyAmbientContext() {
        ContextVar<String> varA = ContextVar.newInstance("VAR_A");
        ContextRelay<?> altered = varA.relay().and(varA.bind("New Value").relay());

        varA.runWith("Ambient", () ->
            altered.contextual(() -> assertEquals("New Value", varA.get())).run()
        );
        assertNull("override must not leak", varA.get());
    }

    @Test
    public void boundValueOverrideIsStableAcrossRepeatedUse() {
        ContextVar<String> varA = ContextVar.newInstance("VAR_A");
        ContextRelay<?> altered = varA.relay().and(varA.bind("New Value").relay());
        Runnable action = altered.contextual(() -> assertEquals("New Value", varA.get()));

        action.run();
        varA.runWith("One", action);
        varA.runWith("Two", action);
    }

    @Test
    public void reverseOrderLetsLiveRelayWinForSameVariable() {
        ContextVar<String> varA = ContextVar.newInstance("VAR_A");
        ContextRelay<?> altered = varA.bind("Bound").relay().and(varA.relay());

        varA.runWith("Ambient", () ->
            altered.contextual(() -> assertEquals("Ambient", varA.get())).run()
        );
    }

    @Test
    public void rightmostOfThreeRelaysWinsForSameVariable() {
        ContextRelay<?> altered = platform.relay()
            .and(platform.bind("First").relay())
            .and(platform.bind("Second").relay());

        altered.contextual(() -> assertEquals("Second", platform.get())).run();
    }

    // ====================================================================
    // Same-flavor merges
    // ====================================================================

    @Test
    public void twoDynamicRelaysPropagateBothVariables() {
        ContextRelay<?> merged = platform.relay().and(threadLocal.relay());

        platform.runWith("P", () -> threadLocal.runWith("T", () ->
            merged.contextual(() -> {
                assertEquals("P", platform.get());
                assertEquals("T", threadLocal.get());
            }).run()
        ));
    }

    @Test
    public void twoDynamicRelaysStayLive() {
        ContextRelay<?> merged = platform.relay().and(threadLocal.relay());

        platform.runWith("P1", () -> threadLocal.runWith("T1", () ->
            merged.contextual(() -> assertEquals("P1/T1", platform.get() + "/" + threadLocal.get())).run()
        ));
        platform.runWith("P2", () -> threadLocal.runWith("T2", () ->
            merged.contextual(() -> assertEquals("P2/T2", platform.get() + "/" + threadLocal.get())).run()
        ));
    }

    @Test
    public void twoSnapshotRelaysPropagateBothBoundValues() {
        ContextRelay<?> merged = platform.bind("P").relay().and(threadLocal.bind("T").relay());

        platform.runWith("AmbientP", () -> threadLocal.runWith("AmbientT", () ->
            merged.contextual(() -> {
                assertEquals("P", platform.get());
                assertEquals("T", threadLocal.get());
            }).run()
        ));
    }

    @Test
    public void snapshotMergeIsRightBiasedForSameVariable() {
        ContextRelay<?> merged = platform.bind("Left").relay().and(platform.bind("Right").relay());
        merged.contextual(() -> assertEquals("Right", platform.get())).run();
    }

    @Test
    public void dynamicMergeDeduplicatesSameVariable() {
        ContextRelay<?> merged = platform.relay().and(platform.relay());
        platform.runWith("P", () ->
            merged.contextual(() -> assertEquals("P", platform.get())).run()
        );
    }

    // ====================================================================
    // Mixed flavors -> composite
    // ====================================================================

    @Test
    public void compositeReadsLiveMemberAndReusesFrozenMember() {
        ContextRelay<?> mixed = platform.relay().and(threadLocal.bind("Frozen").relay());

        platform.runWith("Live1", () ->
            mixed.contextual(() -> {
                assertEquals("Live1", platform.get());
                assertEquals("Frozen", threadLocal.get());
            }).run()
        );
        platform.runWith("Live2", () ->
            mixed.contextual(() -> {
                assertEquals("Live2", platform.get());
                assertEquals("Frozen", threadLocal.get());
            }).run()
        );
    }

    @Test
    public void compositeSnapshotFreezesLiveMembersToo() {
        ContextRelay<?> mixed  = platform.relay().and(threadLocal.bind("Frozen").relay());
        ContextRelay<?> frozen = platform.supplyWith("Now", () -> mixed.snapshot());

        platform.runWith("Later", () ->
            frozen.contextual(() -> {
                assertEquals("Now", platform.get());
                assertEquals("Frozen", threadLocal.get());
            }).run()
        );
    }

    @Test
    public void compositeDynamicDiscardsAllFrozenValues() {
        ContextRelay<?> mixed = platform.relay().and(threadLocal.bind("Frozen").relay());
        ContextRelay<?> live  = mixed.dynamic();

        platform.runWith("P", () -> threadLocal.runWith("T", () ->
            live.contextual(() -> {
                assertEquals("P", platform.get());
                assertEquals("T", threadLocal.get());
            }).run()
        ));
    }

    @Test
    public void compositeStrictPreservesBothValuesAndRestoresAmbient() {
        ContextRelay<?> mixed = platform.relay().and(threadLocal.bind("Frozen").relay());
        ContextRelay<?> strict = mixed.strict();

        tlStore.set("AmbientT");
        platform.runWith("P", () -> {
            strict.contextual(() -> {
                assertEquals("P", platform.get());
                assertEquals("Frozen", threadLocal.get());
            }).run();
            assertEquals("AmbientT", tlStore.get());
        });
    }

    @Test
    public void compositeOptimizedPreservesBothValues() {
        ContextRelay<?> mixed = platform.relay().and(threadLocal.bind("Frozen").relay());
        ContextRelay<?> optimized = mixed.optimized();

        platform.runWith("P", () ->
            optimized.contextual(() -> {
                assertEquals("P", platform.get());
                assertEquals("Frozen", threadLocal.get());
            }).run()
        );
    }

    @Test
    public void compositeOfCompositesPropagatesEveryVariable() {
        ContextRelay<?> left  = platform.relay().and(threadLocal.bind("T").relay());
        ContextRelay<?> right = custom.relay().and(extra.bind("E").relay());
        ContextRelay<?> all   = left.and(right);

        platform.runWith("P", () -> custom.runWith("C", () ->
            all.contextual(() -> {
                assertEquals("P", platform.get());
                assertEquals("T", threadLocal.get());
                assertEquals("C", custom.get());
                assertEquals("E", extra.get());
            }).run()
        ));
    }

    @Test
    public void compositeMergeDeduplicatesAcrossFlattenedMembers() {
        ContextRelay<?> left  = platform.relay().and(threadLocal.bind("T").relay());
        ContextRelay<?> right = custom.relay().and(platform.bind("Override").relay());
        ContextRelay<?> all   = left.and(right);

        platform.runWith("Ambient", () -> custom.runWith("C", () ->
            all.contextual(() -> {
                assertEquals("Override", platform.get());
                assertEquals("T", threadLocal.get());
                assertEquals("C", custom.get());
            }).run()
        ));
    }

    // ====================================================================
    // Identity element and degenerate arguments
    // ====================================================================

    @Test
    public void andNullReturnsThis() {
        ContextRelay<String> relay = platform.relay();
        assertSame(relay, relay.and(null));
    }

    @Test
    public void andSelfReturnsThis() {
        ContextRelay<String> relay = platform.relay();
        assertSame(relay, relay.and(relay));
    }

    @Test
    public void andEmptyReturnsThis() {
        ContextRelay<String> relay = platform.relay();
        assertSame(relay, relay.and(ContextVar.empty().relay()));
    }

    @Test
    public void emptyAndReturnsOther() {
        ContextRelay<String> relay = platform.relay();
        assertSame(relay, ContextVar.empty().relay().and(relay));
    }

    @Test
    public void mergeSingleRelayReturnsSameInstance() {
        ContextRelay<String> relay = platform.relay();
        assertSame(relay, ContextRelay.merge(relay));
    }

    @Test
    public void mergeWithoutArgumentsProducesEmptyRelay() {
        ContextRelay<?> merged = ContextRelay.merge();
        assertTrue(merged.isEmptyRelay());
        platform.runWith("Ambient", () ->
            merged.contextual(() -> assertEquals("Ambient", platform.get())).run()
        );
    }

    @Test
    public void mergeSkipsNullElements() {
        ContextRelay<?> merged = ContextRelay.merge(platform.relay(), null, threadLocal.bind("T").relay());
        platform.runWith("P", () ->
            merged.contextual(() -> {
                assertEquals("P", platform.get());
                assertEquals("T", threadLocal.get());
            }).run()
        );
    }

    @Test
    public void mergeOfOnlyNullsProducesEmptyRelay() {
        assertTrue(ContextRelay.merge(null, null).isEmptyRelay());
    }

    @Test(expected = NullPointerException.class)
    public void mergeRejectsNullArray() {
        ContextRelay.merge((ContextRelay<?>[]) null);
    }

    @Test
    public void mergeThreeRelaysAcrossAllVariableKinds() {
        ContextRelay<?> merged = ContextRelay.merge(
            platform.relay(), threadLocal.relay(), custom.relay()
        );

        platform.runWith("P", () -> threadLocal.runWith("T", () -> custom.runWith("C", () ->
            merged.contextual(() -> {
                assertEquals("P", platform.get());
                assertEquals("T", threadLocal.get());
                assertEquals("C", custom.get());
            }).run()
        )));
    }

    // ====================================================================
    // Grouping does not leak context
    // ====================================================================

    @Test
    public void groupedSnapshotRelayLeavesNoResidualContext() {
        ContextRelay<?> all = ContextVar.relay(platform, threadLocal, custom);
        ContextRelay<?> frozen = platform.supplyWith("P", () ->
            threadLocal.supplyWith("T", () ->
                custom.supplyWith("C", () -> all.snapshot())));

        frozen.contextual(() -> {
            assertEquals("P", platform.get());
            assertEquals("T", threadLocal.get());
            assertEquals("C", custom.get());
        }).run();

        assertNull(tlStore.get());
        assertNull(customStore.get());
        assertNull(platform.get());
    }

    @Test
    public void customStoreIsClearedOrRestoredAfterContextualBlock() {
        VarFixtures.RecordingStore store = new VarFixtures.RecordingStore();
        ContextVar<String> var = store.var("recording");
        ContextRelay<?> frozen = var.supplyWith("V", () -> var.relay().snapshot().strict());

        frozen.contextual(() -> assertEquals("V", var.get())).run();

        assertNull(store.store.get());
        assertTrue("cleanup must have been invoked", store.clears.get() > 0);
    }
}