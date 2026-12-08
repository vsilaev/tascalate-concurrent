/**
 * Copyright 2015-2026 Valery Silaev (http://vsilaev.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.tascalate.concurrent.var;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Mixed-flavor composite: a flat, deduplicated list of parts, each either a live
 * {@link ContextVar} (dynamic) or a frozen {@link VarBinding} (snapshot).
 * <p>
 * The group structure (per-{@code groupFactory()} buckets and the top-level group)
 * is built <b>once</b> at construction; every {@link #captureContext()} call only
 * reads values — live parts via {@code get()}, frozen parts from their binding —
 * and assembles the value lists matching the pre-built structure.
 * </p>
 * <p>
 * Invariant (maintained by {@code fromParts} and {@code withMode}): at least two parts,
 * mixed kinds, no duplicate variables, no empty variables.
 * </p>
 */
class CompositeContextRelay extends ContextRelay<Object> {

    /** Flat parts: {@code ContextVar<?>} (dynamic) or {@code VarBinding<?>} (snapshot). */
    private final List<Object> parts;

    /** Pre-built buckets, one per distinct {@code groupFactory()}, in stable order. */
    private final Slot[] slots;

    /** Pre-built top-level group over bucket variables; {@code null} for a single bucket. */
    private final ContextVar<Object> topVar;

    CompositeContextRelay(List<Object> parts) {
        this.parts = parts;
        Map<Object, List<Object>> buckets = new LinkedHashMap<>();
        for (Object part : parts) {
            buckets.computeIfAbsent(partVariable(part).groupFactory(), k -> new ArrayList<>(4))
                   .add(part);
        }
        this.slots = new Slot[buckets.size()];
        List<ContextVar<?>> topVars = new ArrayList<>(buckets.size());
        int i = 0;
        for (List<Object> bucket : buckets.values()) {
            ContextVar<Object> var;
            if (bucket.size() == 1) {
                var = castVar(partVariable(bucket.get(0)));
            } else {
                List<ContextVar<?>> variables = new ArrayList<>(bucket.size());
                for (Object member : bucket) {
                    variables.add(partVariable(member));
                }
                // All members share the same groupFactory() — take it from the first
                var = castVar(partVariable(bucket.get(0)).groupFactory().apply(variables));
            }
            slots[i++] = new Slot(var, bucket.toArray());
            topVars.add(var);
        }
        this.topVar = slots.length == 1
                    ? null
                    : castVar(new ContextVarGroup.Strict<>(topVars, true));
    }

    @Override
    boolean isEmptyRelay() {
        return false; // a normalized composite always carries >= 2 non-empty parts
    }

    @Override
    protected VarBinding<Object> captureContext() {
        if (slots.length == 1) {
            return VarBinding.create(slots[0].var, slots[0].capture());
        }
        List<Object> values = new ArrayList<>(slots.length);
        for (Slot slot : slots) {
            values.add(slot.capture());
        }
        return VarBinding.create(topVar, values);
    }

    @Override
    public ContextRelay<Object> strict() {
        return withMode(true);
    }

    @Override
    public ContextRelay<Object> optimized() {
        return withMode(false);
    }

    /** Live relay over all member variables; frozen values are discarded. */
    @Override
    @SuppressWarnings("unchecked")
    public ContextRelay<Object> dynamic() {
        List<Object> live = new ArrayList<>(parts.size());
        for (Object part : parts) {
            live.add(partVariable(part));
        }
        // All parts become dynamic -> fromParts collapses to one merged dynamic relay
        return (ContextRelay<Object>) fromParts(live);
    }

    /** Freezes the combined context (live parts read now, frozen parts kept as is). */
    @Override
    public ContextRelay<Object> snapshot() {
        return captureContext().toRelay();
    }

    private ContextRelay<Object> withMode(boolean strict) {
        List<Object> updated = new ArrayList<>(parts.size());
        boolean changed = false;
        for (Object part : parts) {
            Object next;
            if (part instanceof ContextVar) {
                ContextVar<?> v = (ContextVar<?>) part;
                ContextVar<?> m = strict ? v.strict() : v.optimized();
                changed |= m != v;
                next = m;
            } else {
                VarBinding<?> b = (VarBinding<?>) part;
                VarBinding<?> m = strict ? b.withStrictVar() : b.withOptimizedVar();
                changed |= m != b;
                next = m;
            }
            updated.add(next);
        }
        return changed ? new CompositeContextRelay(updated) : this;
    }

    private static Object currentValue(Object part) {
        return part instanceof ContextVar
             ? ((ContextVar<?>) part).get()
             : ((VarBinding<?>) part).value;
    }

    /** One groupFactory bucket: a pre-built (possibly grouped) variable + its value sources. */
    private static final class Slot {
        final ContextVar<Object> var;
        final Object[] members;

        Slot(ContextVar<Object> var, Object[] members) {
            this.var = var;
            this.members = members;
        }

        Object capture() {
            if (members.length == 1) {
                return currentValue(members[0]);
            }
            List<Object> values = new ArrayList<>(members.length);
            for (Object member : members) {
                values.add(currentValue(member));
            }
            return values;
        }
    }

    /**
     * Decomposes a relay into flat parts. Composites contribute their already-flat
     * member list — this is what keeps composite merges O(total members) instead of
     * building nested trees.
     *
     * @throws IllegalStateException if an unknown relay flavor is encountered
     */
    private static void collectParts(ContextRelay<?> relay, List<Object> parts) {
        if (relay == null) {
            return;
        }
        if (relay instanceof CompositeContextRelay) {
            parts.addAll(((CompositeContextRelay) relay).parts);
        } else if (relay instanceof WithDynamicValue) {
            flattenVar(((WithDynamicValue<?>) relay).contextVar, parts);
        } else if (relay instanceof WithCapturedValue) {
            flattenBinding(((WithCapturedValue<?>) relay).varBinding, parts);
        } else {
            parts.add(relay.captureContext());
        }
    }

    private static void flattenVar(ContextVar<?> var, List<Object> parts) {
        List<? extends ContextVar<?>> members = membersOf(var);
        if (members == null) {
            parts.add(var);                                   // leaf
        } else {
            for (ContextVar<?> member : members) {
                parts.add(member);                            // homogeneous group -> leaves
            }
        }
    }

    private static void flattenBinding(VarBinding<?> binding, List<Object> parts) {
        List<? extends ContextVar<?>> members = membersOf(binding.variable);
        if (members == null) {
            parts.add(binding);                               // leaf binding
            return;
        }
        // group binding: zip members with the positional value list
        List<?> values = (List<?>) binding.value;
        int n = Math.min(members.size(), values.size());
        for (int i = 0; i < n; i++) {
            parts.add(VarBinding.create(castVar(members.get(i)), values.get(i)));
        }
    }

    /** Members of a group variable, or {@code null} for a leaf. */
    private static List<? extends ContextVar<?>> membersOf(ContextVar<?> var) {
        if (var instanceof ReversibleContextVarGroup) {
            return ((ReversibleContextVarGroup) var).unapply();
        } else {
            return null;
        }
    }

    /**
     * Normalizes deduplicated parts into the cheapest equivalent relay:
     * empty, single-flavor solo, merged dynamic, merged snapshot, or flat composite.
     */
    private static ContextRelay<?> fromParts(List<Object> rawParts) {
        List<Object> parts = dedupParts(rawParts);
        if (parts.isEmpty()) {
            return ContextVar.empty().relay();
        }
        if (parts.size() == 1) {
            Object solo = parts.get(0);
            return solo instanceof ContextVar
                 ? new WithDynamicValue<>(castVar((ContextVar<?>) solo))
                 : ((VarBinding<?>) solo).toRelay();
        }
        boolean allDynamic  = true;
        boolean allCaptured = true;
        for (Object part : parts) {
            allDynamic  &= part instanceof ContextVar;
            allCaptured &= part instanceof VarBinding;
        }
        if (allDynamic) {
            // dynamic × dynamic fast path: one merged variable, one batched get()/apply
            return ContextVarHelper.merge(parts.toArray(new ContextVar<?>[0])).relay();
        }
        if (allCaptured) {
            // snapshot × snapshot fast path: bindings merged once, at construction time
            List<VarBinding<?>> bindings = new ArrayList<>(parts.size());
            for (Object part : parts) {
                bindings.add((VarBinding<?>) part);
            }
            return ContextVarHelper.mergeBindings(bindings.iterator()).toRelay();
        }
        return new CompositeContextRelay(parts);
    }

    /**
     * Right-biased dedup by variable identity; drops the no-op empty variable.
     * A duplicate keeps its original position but takes the rightmost part,
     * so the right-hand relay's value source and flavor win.
     */
    private static List<Object> dedupParts(List<Object> rawParts) {
        List<Object> result = new ArrayList<>(rawParts.size());
        IdentityHashMap<ContextVar<?>, Integer> slots = new IdentityHashMap<>();
        for (Object part : rawParts) {
            ContextVar<?> var = partVariable(part);
            if (var == ContextVar.empty()) {
                continue; // identity element contributes nothing
            }
            Integer slot = slots.get(var);
            if (slot == null) {
                slots.put(var, result.size());
                result.add(part);
            } else {
                result.set(slot.intValue(), part); // rightmost wins, position kept
            }
        }
        return result;
    }

    private static ContextVar<?> partVariable(Object part) {
        return part instanceof ContextVar ? (ContextVar<?>) part : ((VarBinding<?>) part).variable;
    }

    /**
     * Combines any number of relays into one, with structural flattening, right-biased
     * deduplication by variable identity, and flavor normalization.
     *
     * @param relays the relays to combine; {@code null} elements are skipped
     * @return a relay propagating the combined context; a no-op relay for no arguments
     * @throws NullPointerException if {@code relays} is {@code null}
     */
    static ContextRelay<?> mergeRelays(ContextRelay<?>... relays) {
        Objects.requireNonNull(relays, "relays");
        if (relays.length == 1 && relays[0] != null) {
            return relays[0];
        }
        List<Object> parts = new ArrayList<>();
        for (ContextRelay<?> relay : relays) {
            collectParts(relay, parts);
        }
        return fromParts(parts);
    }

    @SuppressWarnings("unchecked")
    private static ContextVar<Object> castVar(ContextVar<?> var) {
        return (ContextVar<Object>) var;
    }
}