package net.tascalate.concurrent.var;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/**
 * Relay behaviour that must hold identically for every context-variable kind:
 * capture timing, snapshot/dynamic conversion, binding-chain relays, functional wrappers.
 */
@RunWith(Parameterized.class)
public class ContextVarRelayTest {

    private static final String NOT_RUN = "<not-run>";

    @Parameterized.Parameters(name = "{0}")
    public static List<Object[]> parameters() {
        return Arrays.asList(
            new Object[] { "platform-default", (VarFixtures.Factory) VarFixtures::platform },
            new Object[] { "thread-local",     (VarFixtures.Factory) VarFixtures::threadLocal },
            new Object[] { "custom",           (VarFixtures.Factory) VarFixtures::custom }
        );
    }

    @Parameterized.Parameter(0) public String kind;
    @Parameterized.Parameter(1) public VarFixtures.Factory factory;

    private ContextVar<String> var;
    private ContextRelay<String> relay;
    private final AtomicReference<String> seen = new AtomicReference<String>(NOT_RUN);

    @Before
    public void setUp() {
        var   = factory.create("primary");
        relay = var.relay();
        seen.set(NOT_RUN);
    }

    private Runnable probe() {
        return () -> seen.set(var.get());
    }

    private void runProbe(Runnable action) {
        seen.set(NOT_RUN);
        action.run();
    }

    // ====================================================================
    // Dynamic relay: capture happens at contextual(...) invocation
    // ====================================================================

    @Test
    public void dynamicRelayCapturesAtWrapTimeNotAtRunTime() {
        Runnable wrapped = var.supplyWith("A", () -> relay.contextual(probe()));
        var.runWith("B", () -> runProbe(wrapped));
        assertEquals("A", seen.get());
    }

    @Test
    public void dynamicRelayWorksWithoutAmbientAtRunTime() {
        Runnable wrapped = var.supplyWith("A", () -> relay.contextual(probe()));
        runProbe(wrapped);
        assertEquals("A", seen.get());
    }

    @Test
    public void wrappedActionReusesSameSnapshotOnEveryInvocation() {
        Runnable wrapped = var.supplyWith("A", () -> relay.contextual(probe()));

        var.runWith("B", () -> runProbe(wrapped));
        assertEquals("A", seen.get());

        runProbe(wrapped);
        assertEquals("A", seen.get());

        var.runWith("C", () -> runProbe(wrapped));
        assertEquals("A", seen.get());
    }

    @Test
    public void dynamicRelayWithNoAmbientCapturesNull() {
        Runnable wrapped = relay.contextual(probe());
        var.runWith("B", () -> runProbe(wrapped));
        assertNull(seen.get());
    }

    @Test
    public void eachWrapCallTakesItsOwnSnapshot() {
        Runnable first  = var.supplyWith("A", () -> relay.contextual(probe()));
        Runnable second = var.supplyWith("B", () -> relay.contextual(probe()));

        runProbe(first);
        assertEquals("A", seen.get());
        runProbe(second);
        assertEquals("B", seen.get());
    }

    // ====================================================================
    // snapshot() / dynamic()
    // ====================================================================

    @Test
    public void snapshotFreezesCurrentValue() {
        ContextRelay<String> frozen = var.supplyWith("A", () -> relay.snapshot());
        var.runWith("B", () -> runProbe(frozen.contextual(probe())));
        assertEquals("A", seen.get());
    }

    @Test
    public void snapshotWithoutAmbientFreezesNull() {
        ContextRelay<String> frozen = relay.snapshot();
        var.runWith("B", () -> runProbe(frozen.contextual(probe())));
        assertNull(seen.get());
    }

    @Test
    public void snapshotOfSnapshotRefreshesFromAmbient() {
        ContextRelay<String> first  = var.supplyWith("A", () -> relay.snapshot());
        ContextRelay<String> second = var.supplyWith("B", () -> first.snapshot());

        assertNotSame("snapshot() must re-capture, not return this", first, second);
        runProbe(second.contextual(probe()));
        assertEquals("B", seen.get());

        runProbe(first.contextual(probe()));
        assertEquals("A", seen.get());
    }

    @Test
    public void dynamicOnDynamicRelayIsIdentity() {
        assertSame(relay, relay.dynamic());
    }

    @Test
    public void dynamicFromSnapshotReadsLiveValueAgain() {
        ContextRelay<String> frozen = var.supplyWith("A", () -> relay.snapshot());
        ContextRelay<String> live   = frozen.dynamic();

        var.runWith("B", () -> runProbe(live.contextual(probe())));
        assertEquals("B", seen.get());
    }

    @Test
    public void dynamicSnapshotDynamicRoundTripStaysLive() {
        ContextRelay<String> back = var.supplyWith("A", () -> relay.snapshot()).dynamic();
        var.runWith("C", () -> runProbe(back.contextual(probe())));
        assertEquals("C", seen.get());
    }

    @Test
    public void snapshotIsStableAcrossRepeatedInvocations() {
        ContextRelay<String> frozen = var.supplyWith("A", () -> relay.snapshot());
        Runnable wrapped = frozen.contextual(probe());

        var.runWith("B", () -> runProbe(wrapped));
        assertEquals("A", seen.get());
        var.runWith("C", () -> runProbe(wrapped));
        assertEquals("A", seen.get());
    }

    // ====================================================================
    // Binding-chain relay (explicit values)
    // ====================================================================

    @Test
    public void bindingRelayIgnoresAmbientContext() {
        ContextRelay<?> bound = var.bind("Bound").relay();
        var.runWith("Ambient", () -> runProbe(bound.contextual(probe())));
        assertEquals("Bound", seen.get());
    }

    @Test
    public void bindingRelayWorksWithoutAmbient() {
        ContextRelay<?> bound = var.bind("Bound").relay();
        runProbe(bound.contextual(probe()));
        assertEquals("Bound", seen.get());
    }

    @Test
    public void bindingRelaySnapshotRereadsAmbientAndDropsBoundValue() {
        // Documented gotcha: snapshot() on a bound-value relay refreshes from the variable.
        ContextRelay<?> bound     = var.bind("Bound").relay();
        ContextRelay<?> refreshed = var.supplyWith("Ambient", () -> bound.snapshot());

        runProbe(refreshed.contextual(probe()));
        assertEquals("Ambient", seen.get());
    }

    @Test
    public void bindingRelayDynamicSwitchesToLiveReads() {
        ContextRelay<?> bound = var.bind("Bound").relay();
        ContextRelay<?> live  = bound.dynamic();

        var.runWith("Ambient", () -> runProbe(live.contextual(probe())));
        assertEquals("Ambient", seen.get());
    }

    @Test
    public void bindingRelayPropagatesNullValue() {
        ContextRelay<?> bound = var.bind(null).relay();
        var.runWith("Ambient", () -> runProbe(bound.contextual(probe())));
        assertNull(seen.get());
    }

    @Test
    public void twoLinkBindingChainRunAppliesEveryVariable() {
        ContextVar<String> second = factory.create("second");
        ContextVar.bind(var, "A").bind(second, "B").run(() -> {
            assertEquals("A", var.get());
            assertEquals("B", second.get());
        });
    }

    @Test
    public void twoLinkBindingChainRelayCarriesEveryVariable() {
        ContextVar<String> second = factory.create("second");
        ContextRelay<?> bound = ContextVar.bind(var, "A").bind(second, "B").relay();

        bound.contextual(() -> {
            assertEquals("first variable must survive chain flattening", "A", var.get());
            assertEquals("B", second.get());
        }).run();
    }

    @Test
    public void threeLinkBindingChainRelayCarriesEveryVariable() {
        ContextVar<String> second = factory.create("second");
        ContextVar<String> third  = factory.create("third");
        ContextRelay<?> bound = ContextVar.bind(var, "A").bind(second, "B").bind(third, "C").relay();

        bound.contextual(() -> {
            assertEquals("A", var.get());
            assertEquals("B", second.get());
            assertEquals("C", third.get());
        }).run();
    }

    @Test
    public void bindingChainSupplyReturnsResult() {
        String result = ContextVar.bind(var, "A").supply(() -> var.get());
        assertEquals("A", result);
    }

    @Test
    public void bindingChainCallReturnsResult() throws Exception {
        String result = ContextVar.bind(var, "A").call(() -> var.get());
        assertEquals("A", result);
    }

    // ====================================================================
    // Merged relays over several variables
    // ====================================================================

    @Test
    public void varargsRelayPropagatesAllVariables() {
        ContextVar<String> second = factory.create("second");
        ContextRelay<?> merged = ContextVar.relay(var, second);

        var.runWith("A", () -> second.runWith("B", () -> {
            seen.set(NOT_RUN);
            merged.contextual(() -> seen.set(var.get() + "/" + second.get())).run();
        }));
        assertEquals("A/B", seen.get());
    }

    @Test
    public void setRelayPropagatesAllVariables() {
        ContextVar<String> second = factory.create("second");
        Set<ContextVar<?>> vars = new LinkedHashSet<ContextVar<?>>();
        vars.add(var);
        vars.add(second);
        ContextRelay<?> merged = ContextVar.relay(vars);

        var.runWith("A", () -> second.runWith("B", () -> {
            seen.set(NOT_RUN);
            merged.contextual(() -> seen.set(var.get() + "/" + second.get())).run();
        }));
        assertEquals("A/B", seen.get());
    }

    @Test
    public void singleVariableVarargsRelayBehavesLikeVarRelay() {
        ContextRelay<?> merged = ContextVar.relay(var);
        Runnable wrapped = var.supplyWith("A", () -> merged.contextual(probe()));
        runProbe(wrapped);
        assertEquals("A", seen.get());
    }

    @Test
    public void emptyVarargsRelayIsPassThrough() {
        ContextRelay<?> empty = ContextVar.empty().relay();
        var.runWith("Ambient", () -> runProbe(empty.contextual(probe())));
        assertEquals("Ambient", seen.get());
    }

    @Test
    public void emptyContextVarRelayIsPassThrough() {
        ContextRelay<Object> empty = ContextVar.empty().relay();
        var.runWith("Ambient", () -> runProbe(empty.contextual(probe())));
        assertEquals("Ambient", seen.get());
    }

    // ====================================================================
    // Strict propagation contract (holds on ThreadLocal and ScopedValue)
    // ====================================================================

    @Test
    public void strictRelayRestoresAmbientAfterBlock() {
        ContextRelay<String> frozen = var.supplyWith("Captured", () -> relay.snapshot().strict());
        var.runWith("Ambient", () -> {
            runProbe(frozen.contextual(probe()));
            assertEquals("Captured", seen.get());
            assertEquals("Ambient", var.get());
        });
    }

    @Test
    public void strictRelayRestoresAmbientAfterException() {
        ContextRelay<String> frozen = var.supplyWith("Captured", () -> relay.snapshot().strict());
        var.runWith("Ambient", () -> {
            try {
                frozen.contextual((Runnable)() -> { throw new IllegalStateException("boom"); }).run();
                fail("exception must propagate");
            } catch (IllegalStateException expected) {
                assertEquals("boom", expected.getMessage());
            }
            assertEquals("Ambient", var.get());
        });
    }

    @Test
    public void strictRelayRestoresAbsenceOfAmbient() {
        ContextRelay<String> frozen = var.supplyWith("Captured", () -> relay.snapshot().strict());
        runProbe(frozen.contextual(probe()));
        assertEquals("Captured", seen.get());
        assertNull("no context may leak out of the block", var.get());
    }

    @Test
    public void nestedContextualBlocksUnwindInOrder() {
        ContextRelay<String> outer  = var.supplyWith("Outer",  () -> relay.snapshot().strict());
        ContextRelay<String> middle = var.supplyWith("Middle", () -> relay.snapshot().strict());

        var.runWith("Ambient", () -> {
            outer.contextual(() -> {
                assertEquals("Outer", var.get());
                middle.contextual(() -> assertEquals("Middle", var.get())).run();
                assertEquals("Outer", var.get());
            }).run();
            assertEquals("Ambient", var.get());
        });
    }

    // ====================================================================
    // All nine functional overloads
    // ====================================================================

    @Test
    public void runnableWrapperPropagatesContext() {
        Runnable original = () -> seen.set(var.get());
        Runnable wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        runProbe(wrapped);
        assertEquals("A", seen.get());
    }

    @Test
    public void callableWrapperPropagatesContext() throws Exception {
        Callable<String> original = () -> var.get();
        Callable<String> wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        assertEquals("A", wrapped.call());
    }

    @Test
    public void callableWrapperPropagatesException() {
        Callable<String> original = () -> { throw new IllegalArgumentException("call"); };
        Callable<String> wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        try {
            wrapped.call();
            fail("exception must propagate");
        } catch (Exception expected) {
            assertTrue(expected instanceof IllegalArgumentException);
        }
        assertNull(var.get());
    }

    @Test
    public void supplierWrapperPropagatesContext() {
        Supplier<String> original = () -> var.get();
        Supplier<String> wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        assertEquals("A", wrapped.get());
    }

    @Test
    public void consumerWrapperPropagatesContext() {
        Consumer<String> original = v -> seen.set(var.get() + ":" + v);
        Consumer<String> wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        wrapped.accept("x");
        assertEquals("A:x", seen.get());
    }

    @Test
    public void biConsumerWrapperPropagatesContext() {
        BiConsumer<String, String> original = (a, b) -> seen.set(var.get() + ":" + a + b);
        BiConsumer<String, String> wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        wrapped.accept("x", "y");
        assertEquals("A:xy", seen.get());
    }

    @Test
    public void functionWrapperPropagatesContext() {
        Function<String, String> original = v -> var.get() + ":" + v;
        Function<String, String> wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        assertEquals("A:x", wrapped.apply("x"));
    }

    @Test
    public void biFunctionWrapperPropagatesContext() {
        BiFunction<String, String, String> original = (a, b) -> var.get() + ":" + a + b;
        BiFunction<String, String, String> wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        assertEquals("A:xy", wrapped.apply("x", "y"));
    }

    @Test
    public void predicateWrapperPropagatesContext() {
        Predicate<String> original = v -> "A".equals(var.get()) && "x".equals(v);
        Predicate<String> wrapped  = var.supplyWith("A", () -> relay.contextual(original));
        assertTrue(wrapped.test("x"));
        assertFalse(wrapped.test("y"));
    }

    @Test
    public void biPredicateWrapperPropagatesContext() {
        BiPredicate<String, String> original =
            (a, b) -> "A".equals(var.get()) && "x".equals(a) && "y".equals(b);
        BiPredicate<String, String> wrapped = var.supplyWith("A", () -> relay.contextual(original));
        assertTrue(wrapped.test("x", "y"));
        assertFalse(wrapped.test("y", "x"));
    }
}