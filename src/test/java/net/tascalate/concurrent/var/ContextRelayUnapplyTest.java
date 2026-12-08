package net.tascalate.concurrent.var;

import static org.junit.Assert.*;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * Verifies that relay merging correctly "unapplies" (flattens) grouped context variables
 * so that duplicate variables across group boundaries are deduplicated, preventing
 * nested group execution and redundant variable reads/writes.
 * <p>
 * These tests rely on {@link VarFixtures.RecordingStore} to observe the exact number
 * of read/write/clear operations performed by the underlying storage, providing
 * observable proof that the {@code unapply()} optimization is functioning.
 */
public class ContextRelayUnapplyTest {

    /**
     * Proves that merging a grouped snapshot relay with a single-variable override
     * flattens the group, deduplicates the shared variable, and applies each variable
     * exactly once.
     * <p>
     * Without {@code unapply()}, the merge would treat the group as an opaque atom,
     * resulting in a nested execution where the shared variable is written twice
     * (once by the group, once by the override).
     */
    @Test
    public void flattenedSnapshotMergeAppliesEachVariableExactlyOnce() {
        VarFixtures.RecordingStore storeA = new VarFixtures.RecordingStore();
        VarFixtures.RecordingStore storeB = new VarFixtures.RecordingStore();
        ContextVar<String> a = storeA.var("unapply-a");
        ContextVar<String> b = storeB.var("unapply-b");

        // 1. Create a grouped snapshot relay containing both 'a' and 'b'
        ContextRelay<?> groupRelay = ContextVar.bind(a, "A_group").bind(b, "B_group").relay();

        // 2. Create an override relay for 'b'
        ContextRelay<?> overrideRelay = b.bind("B_override").relay();

        // 3. Merge them. 'b' should be deduped, keeping "B_override".
        ContextRelay<?> merged = groupRelay.and(overrideRelay);

        // 4. Execute and verify values
        merged.contextual(() -> {
            assertEquals("A_group", a.get());
            assertEquals("B_override", b.get());
        }).run();

        // 5. Verify flattening: each variable must be written exactly once.
        // If unapply failed, 'b' would be written by the group AND by the override (2 writes).
        assertEquals("Variable 'a' must be written exactly once", 1, storeA.writes.get());
        assertEquals("Variable 'b' must be written exactly once (deduped, not nested)", 1, storeB.writes.get());

        // And cleaned up exactly once
        assertEquals("Variable 'a' must be cleared/restored exactly once", 1, storeA.clears.get());
        assertEquals("Variable 'b' must be cleared/restored exactly once", 1, storeB.clears.get());
    }

    /**
     * Proves that merging two overlapping dynamic groups flattens both, deduplicates
     * the shared variable, and reads the ambient context exactly once per variable.
     * <p>
     * Without {@code unapply()}, the shared variable 'b' would be read twice during
     * context capture (once for the left group, once for the right group).
     */
    @Test
    public void overlappingDynamicGroupsReadSharedVariableExactlyOnce() {
        VarFixtures.RecordingStore storeA = new VarFixtures.RecordingStore();
        VarFixtures.RecordingStore storeB = new VarFixtures.RecordingStore();
        VarFixtures.RecordingStore storeC = new VarFixtures.RecordingStore();
        
        ContextVar<String> a = storeA.var("overlap-a");
        ContextVar<String> b = storeB.var("overlap-b");
        ContextVar<String> c = storeC.var("overlap-c");

        ContextRelay<?> leftGroup = ContextVar.relay(a, b);
        ContextRelay<?> rightGroup = ContextVar.relay(b, c);

        ContextRelay<?> merged = leftGroup.and(rightGroup);

        storeA.store.set("A_amb");
        storeB.store.set("B_amb");
        storeC.store.set("C_amb");

        try {
            // Trigger context capture explicitly to measure reads
            merged.captureContext(); 
            
            assertEquals("Shared variable 'b' must be read exactly once (flattened)", 1, storeB.reads.get());
            assertEquals("Variable 'a' must be read exactly once", 1, storeA.reads.get());
            assertEquals("Variable 'c' must be read exactly once", 1, storeC.reads.get());
        } finally {
            storeA.reset();
            storeB.reset();
            storeC.reset();
        }
    }

    /**
     * Proves that a dynamic group overridden by a single snapshot variable correctly
     * flattens, allowing the snapshot to win while the rest of the group remains dynamic.
     */
    @Test
    public void dynamicGroupOverriddenBySingleSnapshotFlattens() {
        VarFixtures.RecordingStore storeA = new VarFixtures.RecordingStore();
        VarFixtures.RecordingStore storeB = new VarFixtures.RecordingStore();
        
        ContextVar<String> a = storeA.var("dyn-a");
        ContextVar<String> b = storeB.var("dyn-b");

        ContextRelay<?> dynamicGroup = ContextVar.relay(a, b);
        ContextRelay<?> snapshotB = b.bind("B_frozen").relay();

        ContextRelay<?> merged = dynamicGroup.and(snapshotB);

        storeA.store.set("A_live");
        storeB.store.set("B_live"); // This should be ignored by 'b' due to the snapshot override

        try {
            merged.contextual(() -> {
                assertEquals("A_live", a.get());
                assertEquals("B_frozen", b.get());
            }).run();

            // Strict mode applies the snapshot, then restores the non-null ambient values.
            // This requires 2 writes per variable. If NOT flattened, 'b' would have 4 writes.
            assertEquals("Dynamic 'a' written twice (apply + restore)", 2, storeA.writes.get());
            assertEquals("Snapshot 'b' written twice (apply + restore)", 2, storeB.writes.get());
            
            // No clears because the ambient values were non-null, so restore used set()
            assertEquals(0, storeA.clears.get());
            assertEquals(0, storeB.clears.get());
        } finally {
            storeA.reset();
            storeB.reset();
        }
    }

    /**
     * Proves that strict/optimized modes are preserved correctly across the flatten/dedup
     * boundary. An optimized member in a group should not destroy the ambient value of
     * a strict member in the same flattened merge.
     */
    @Test
    public void modePreservationAcrossFlattenedBoundary() {
        VarFixtures.RecordingStore storeStrict = new VarFixtures.RecordingStore();
        VarFixtures.RecordingStore storeOpt = new VarFixtures.RecordingStore();
        
        ContextVar<String> strictVar = storeStrict.var("strict-var").strict();
        ContextVar<String> optVar = storeOpt.var("opt-var").optimized();

        ContextRelay<?> relay1 = strictVar.bind("S_val").relay();
        ContextRelay<?> relay2 = optVar.bind("O_val").relay();

        ContextRelay<?> merged = relay1.and(relay2);

        storeStrict.store.set("S_amb");
        storeOpt.store.set("O_amb");

        try {
            merged.contextual(() -> {
                assertEquals("S_val", strictVar.get());
                assertEquals("O_val", optVar.get());
            }).run();

            // Strict var must restore ambient
            assertEquals("S_amb", storeStrict.store.get());
            // Optimized var must clear ambient
            assertNull("Optimized var must clear ambient", storeOpt.store.get());
        } finally {
            storeStrict.reset();
            storeOpt.reset();
        }
    }
    
    // Add to ContextRelayMergeTest.java

    @Test
    public void dynamicOverriddenBySnapshotDiscardsDynamicReads() {
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger clears = new AtomicInteger();
        ThreadLocal<String> store = new ThreadLocal<>();
        
        ContextVar<String> var = CustomContextVar.define("dyn-snap-efficiency",
            () -> { reads.incrementAndGet(); return store.get(); },
            v -> { writes.incrementAndGet(); store.set(v); },
            () -> { clears.incrementAndGet(); store.remove(); }
        );

        // Merge dynamic (left) with snapshot (right). Snapshot should win.
        ContextRelay<?> merged = var.relay().and(var.bind("Frozen").relay());

        store.set("Ambient");
        try {
            // contextual() captures context eagerly. 
            // If dedup failed, the dynamic part would trigger var.get() right here.
            Runnable action = merged.optimized().contextual(() -> {
                // Read directly from the underlying store to avoid incrementing the 'reads' counter
                assertEquals("Frozen", store.get());
            });
            
            // Verify no reads happened during captureContext()
            assertEquals("Dynamic read must be skipped when overridden by snapshot during capture", 0, reads.get());
            
            // Now execute the block
            action.run();

            assertEquals("Snapshot must write exactly once", 1, writes.get());
            assertEquals("Snapshot must clear exactly once", 1, clears.get());
        } finally {
            store.remove();
        }
    }

    @Test
    public void subsequentSnapshotsKeepOnlyRightmostWithoutMultiplyingWrites() {
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger clears = new AtomicInteger();
        ThreadLocal<String> store = new ThreadLocal<>();
        
        ContextVar<String> var = CustomContextVar.define("snap-snap-efficiency",
            () -> store.get(),
            v -> { writes.incrementAndGet(); store.set(v); },
            () -> { clears.incrementAndGet(); store.remove(); }
        );

        // Merge two snapshots for the same variable. Rightmost should win.
        ContextRelay<?> merged = var.bind("First").relay().and(var.bind("Second").relay());

        try {
            merged.optimized().contextual(() -> assertEquals("Second", var.get())).run();

            // If dedup failed, both bindings would be grouped/applied, resulting in 2 writes.
            assertEquals("Rightmost snapshot must win without multiplying writes", 1, writes.get());
            assertEquals("Must clear exactly once", 1, clears.get());
        } finally {
            store.remove();
        }
    }
}