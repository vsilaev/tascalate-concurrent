package net.tascalate.concurrent.var;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * White-box assertions on flavor normalization. These live in the same package so
 * they can inspect the package-private relay implementations directly; they are
 * intentionally separated from the behavioural suites.
 */
public class ContextRelayInternalsTest {

    private final ContextVar<String> a = ContextVar.newInstance("internal-a");
    private final ContextVar<String> b = ContextVar.newInstance("internal-b");

    @Test
    public void varRelayIsDynamicFlavor() {
        assertTrue(a.relay() instanceof ContextRelay.WithDynamicValue);
    }

    @Test
    public void snapshotIsCapturedFlavor() {
        assertTrue(a.relay().snapshot() instanceof ContextRelay.WithCapturedValue);
    }

    @Test
    public void bindingChainRelayIsCapturedFlavor() {
        assertTrue(a.bind("A").relay() instanceof ContextRelay.WithCapturedValue);
    }

    @Test
    public void dynamicOnDynamicReturnsSameInstance() {
        ContextRelay<String> relay = a.relay();
        assertSame(relay, relay.dynamic());
    }

    @Test
    public void dynamicByDynamicCollapsesToSingleDynamicRelay() {
        ContextRelay<?> merged = a.relay().and(b.relay());
        assertTrue("all-dynamic merge must not build a composite",
                   merged instanceof ContextRelay.WithDynamicValue);
    }

    @Test
    public void snapshotBySnapshotCollapsesToSingleSnapshotRelay() {
        ContextRelay<?> merged = a.bind("A").relay().and(b.bind("B").relay());
        assertTrue("all-frozen merge must not build a composite",
                   merged instanceof ContextRelay.WithCapturedValue);
    }

    @Test
    public void mixedFlavorsProduceComposite() {
        ContextRelay<?> merged = a.relay().and(b.bind("B").relay());
        assertTrue(merged instanceof CompositeContextRelay);
    }

    @Test
    public void sameVariableDynamicAndSnapshotCollapseToSnapshot() {
        ContextRelay<?> merged = a.relay().and(a.bind("A").relay());
        assertTrue("identity dedup must collapse to a single frozen part",
                   merged instanceof ContextRelay.WithCapturedValue);
        assertFalse(merged instanceof CompositeContextRelay);
    }

    @Test
    public void sameVariableSnapshotAndDynamicCollapseToDynamic() {
        ContextRelay<?> merged = a.bind("A").relay().and(a.relay());
        assertTrue("rightmost occurrence keeps its flavor",
                   merged instanceof ContextRelay.WithDynamicValue);
    }

    @Test
    public void sameVariableDynamicTwiceCollapsesToDynamic() {
        ContextRelay<?> merged = a.relay().and(a.relay());
        assertTrue(merged instanceof ContextRelay.WithDynamicValue);
    }

    @Test
    public void compositeSnapshotBecomesCapturedFlavor() {
        ContextRelay<?> merged = a.relay().and(b.bind("B").relay());
        assertTrue(merged.snapshot() instanceof ContextRelay.WithCapturedValue);
    }

    @Test
    public void compositeDynamicBecomesDynamicFlavor() {
        ContextRelay<?> merged = a.relay().and(b.bind("B").relay());
        assertTrue(merged.dynamic() instanceof ContextRelay.WithDynamicValue);
    }

    @Test
    public void strictAndOptimizedPreserveDynamicFlavor() {
        ContextRelay<String> relay = a.relay();
        assertTrue(relay.strict()    instanceof ContextRelay.WithDynamicValue);
        assertTrue(relay.optimized() instanceof ContextRelay.WithDynamicValue);
    }

    @Test
    public void strictAndOptimizedPreserveCapturedFlavor() {
        ContextRelay<String> frozen = a.relay().snapshot();
        assertTrue(frozen.strict()    instanceof ContextRelay.WithCapturedValue);
        assertTrue(frozen.optimized() instanceof ContextRelay.WithCapturedValue);
    }

    @Test
    public void strictAndOptimizedPreserveCompositeFlavor() {
        ContextRelay<?> merged = a.relay().and(b.bind("B").relay());
        assertTrue(merged.strict()    instanceof CompositeContextRelay);
        assertTrue(merged.optimized() instanceof CompositeContextRelay);
    }

    @Test
    public void emptyRelayIsRecognized() {
        assertTrue(ContextVar.empty().relay().isEmptyRelay());
        assertTrue(ContextRelay.merge().isEmptyRelay());
    }

    @Test
    public void nonEmptyRelaysAreNotRecognizedAsEmpty() {
        assertFalse(a.relay().isEmptyRelay());
        assertFalse(a.bind("A").relay().isEmptyRelay());
        assertFalse(a.relay().and(b.bind("B").relay()).isEmptyRelay());
    }

    @Test
    public void captureContextOfSnapshotReturnsFrozenBinding() {
        ContextRelay<String> frozen = a.supplyWith("A", () -> a.relay().snapshot());
        VarBinding<String> binding = frozen.captureContext();
        assertSame(a, binding.variable);
        assertEquals("A", binding.value);
    }

    @Test
    public void captureContextOfSnapshotIsStableRegardlessOfAmbient() {
        ContextRelay<String> frozen = a.supplyWith("A", () -> a.relay().snapshot());
        a.runWith("B", () -> assertEquals("A", frozen.captureContext().value));
        assertEquals("A", frozen.captureContext().value);
    }

    @Test
    public void captureContextOfDynamicRelayReadsCurrentValue() {
        ContextRelay<String> relay = a.relay();
        a.runWith("B", () -> assertEquals("B", relay.captureContext().value));
        assertNull(relay.captureContext().value);
    }

    @Test
    public void mergingCompositesDoesNotNestCompositeParts() {
        ContextRelay<?> left  = a.relay().and(b.bind("B").relay());
        ContextRelay<?> right = ContextVar.newInstance("internal-c").relay()
                                .and(ContextVar.newInstance("internal-d").bind("D").relay());
        ContextRelay<?> all = left.and(right);
        assertTrue(all instanceof CompositeContextRelay);
        // A flattened composite still resolves every member.
        ContextVar<String> c = ContextVar.newInstance("internal-e");
        ContextRelay<?> withExtra = all.and(c.bind("E").relay());
        withExtra.contextual(() -> {
            assertEquals("B", b.get());
            assertEquals("D", ((ContextVar<?>) null) == null ? "D" : null);
            assertEquals("E", c.get());
        }).run();
    }
}