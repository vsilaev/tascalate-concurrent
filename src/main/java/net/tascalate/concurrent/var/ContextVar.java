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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The core interface representing a contextual variable that holds a value specific
 * to the current execution scope (e.g., thread, virtual thread, or request).
 * <p>
 * Context variables can be read via {@link #get()} and bound to specific values for
 * synchronous execution using the {@link #bind(Object)} operator, which returns a
 * {@link Binding} that can be chained for multiple variables.
 * </p>
 * <p>
 * For asynchronous execution, values are propagated across thread boundaries with a
 * {@link ContextRelay}, obtained either from {@link #relay()} / {@link #relay(ContextVar...)}
 * (a <b>dynamic</b> relay that reads the variables at each capture point) or from
 * {@link Binding#relay()} (a <b>snapshot</b> relay frozen to the explicitly bound values).
 * </p>
 *
 * <h2>Strict vs Optimized Propagation</h2>
 * <ul>
 *     <li><b>Strict ({@link #strict()}):</b> Preserves any existing ambient value on the
 *         current thread before applying the new value, and restores it after execution.</li>
 *     <li><b>Optimized ({@link #optimized()}):</b> Overwrites the current value and clears it
 *         after execution. This is faster but destructive to pre-existing values.</li>
 * </ul>
 *
 * @param <T> the type of the value held by this context variable
 * @see ContextRelay
 */
public interface ContextVar<T> {

    /**
     * Represents a chain of context variable bindings.
     * <p>
     * Created via {@link ContextVar#bind(Object)} or {@link ContextVar#bind(ContextVar, Object)}.
     * Bindings can be chained to assign values to multiple variables simultaneously.
     * The chain is terminated either by {@link #run(Runnable)} / {@link #supply(Supplier)} /
     * {@link #call(Callable)} for synchronous execution, or by {@link #relay()} to capture
     * the bound values into a snapshot {@link ContextRelay} for asynchronous execution.
     * </p>
     *
     * @param <T> the type of the value bound in this specific link of the chain
     */
    public static class Binding<T> {
        private final Binding<?> previous;
        private final ContextVar<T> variable;
        private final T value;

        /**
         * Creates a link binding the given variable to the given value, chained after
         * the previous link (or first in the chain when {@code previous} is {@code null}).
         *
         * @param previous the preceding link, or {@code null} for the first link
         * @param variable the variable to bind
         * @param value    the value to assign
         */
        Binding(Binding<?> previous, ContextVar<T> variable, T value) {
            this.previous = previous;
            this.variable = variable;
            this.value = value;
        }

        /**
         * Chains a new variable and value to this binding.
         *
         * @param variable the next variable to bind
         * @param value    the value to assign to the variable
         * @param <V>      the type of the new value
         * @return a new {@link Binding} representing the extended chain
         */
        public <V> Binding<V> bind(ContextVar<V> variable, V value) {
            return new Binding<V>(this, variable, value);
        }

        /**
         * Executes the given {@link Runnable} with all bound context variables applied.
         *
         * @param code the code to execute
         */
        public void run(Runnable code) {
            toVarBinding(this).runWith(code);
        }

        /**
         * Executes the given {@link Supplier} with all bound context variables applied.
         *
         * @param code the code to execute
         * @param <V>  the return type of the supplier
         * @return the result of the supplier
         */
        public <V> V supply(Supplier<V> code) {
            return toVarBinding(this).supplyWith(code);
        }

        /**
         * Executes the given {@link Callable} with all bound context variables applied.
         *
         * @param code the code to execute
         * @param <V>  the return type of the callable
         * @return the result of the callable
         * @throws Exception if the callable throws an exception
         */
        public <V> V call(Callable<V> code) throws Exception {
            return toVarBinding(this).callWith(code);
        }

        /**
         * Captures the values bound in this chain into a <b>snapshot</b> {@link ContextRelay}
         * for asynchronous execution.
         * <p>
         * Unlike {@link ContextVar#relay()} — which reads the variables' values dynamically
         * at each capture point — the returned relay is frozen to the values explicitly
         * supplied to {@code bind(...)}: every task, callback or action contextualized by it
         * runs with those values, regardless of the ambient context at submission or
         * registration time. Variables of the same kind are merged into group variables
         * exactly as for {@link #run(Runnable)} (see {@link ContextVar#groupFactory()}).
         * </p>
         * <p>
         * The returned relay can be switched back to live resolution via
         * {@link ContextRelay#dynamic()}. Note that {@link ContextRelay#snapshot()} on it
         * re-reads the variables' <em>current</em> values — it does not restore the bound ones.
         * </p>
         *
         * @return a snapshot relay carrying the bound values; the value type is a wildcard
         *         because the chain may merge variables of different types
         * @see ContextVar#relay()
         * @see ContextRelay#dynamic()
         */
        public ContextRelay<?> relay() {
            return toVarBinding(this).toRelay();
        }

        /**
         * Returns this link as a single-element, mutable list of bindings — the
         * accumulator used while grouping the chain.
         */
        private List<VarBinding<?>> varBinding() {
            List<VarBinding<?>> result = new ArrayList<>(4);
            result.add(VarBinding.create(variable, value));
            return result;
        }

        /**
         * Converts this single link into a {@link VarBinding} without grouping.
         */
        VarBinding<?> toVarBinding() {
            return VarBinding.create(variable, value);
        }

        /**
         * Flattens the entire binding chain into a single {@link VarBinding}, merging
         * variables that share the same {@link ContextVar#groupFactory() group factory}
         * into one group variable (e.g., {@code ThreadLocalVarGroup},
         * {@code ScopedValueVarGroup}). Heterogeneous groups are combined under a strict
         * {@link ContextVarGroup}.
         *
         * @param top the last link of the chain
         * @return a single binding applying all bound values; a no-op binding when the
         *         chain contributes no variables
         */
        static VarBinding<?> toVarBinding(Binding<?> top) {
            if (null == top.previous) {
                return top.toVarBinding();
            }

            Map<Object, List<VarBinding<?>>> gfm = new HashMap<>();
            for (Binding<?> binding = top; binding != null; binding = binding.previous) {
                Object key = binding.variable.groupFactory();
                List<VarBinding<?>> list = gfm.get(key);
                if (list == null) {
                    gfm.put(key, binding.varBinding());
                } else {
                    list.addAll(binding.varBinding());
                }
            }
            // This groups separate ThreadLocalVar-s and (most importantly) ScopedValueVar-s
            // into the single ThreadLocalVarGroup and ScopedValueVarGroup
            List<VarBinding<?>> groupped =
            gfm.entrySet()
               .stream()
               .map(e -> {
                   List<VarBinding<?>> list = e.getValue();
                   if (list.size() == 1) {
                       return list.get(0);
                   }
                   List<ContextVar<?>> variables = new ArrayList<>(list.size());
                   List<? super Object> values = new ArrayList<>(list.size());
                   for (VarBinding<?> i : list) {
                       variables.add(i.variable);
                       values.add(i.value);
                   }
                   // All members share the same groupFactory() — take it from the first
                   ContextVar<?> anyContextVar = list.get(0).variable;
                   ContextVar<List<?>> group = anyContextVar.groupFactory().apply(variables);
                   return VarBinding.create(group, values);
               })
               .collect(Collectors.toList());

            if (groupped.isEmpty()) {
                return VarBinding.create(ContextVar.empty(), null);
            } else if (groupped.size() == 1) {
                VarBinding<?> binding = groupped.get(0);
                return binding;
            } else {
                List<ContextVar<?>> topGroups = new ArrayList<>();
                List<? super Object> topValues = new ArrayList<>();
                for (VarBinding<?> i : groupped) {
                    topGroups.add(i.variable);
                    topValues.add(i.value);
                }
                return VarBinding.create(new ContextVarGroup.Strict<>(topGroups, true), topValues);
            }
        }
    }

    /**
     * Returns the current value of this context variable for the calling thread/scope.
     *
     * @return the current value, or null/default if not set
     */
    T get();

    /**
     * Starts a binding chain for synchronous execution with the specified value.
     *
     * @param value the value to bind
     * @return a {@link Binding} object that can be chained or executed
     */
    default Binding<T> bind(T value) {
        return new Binding<>(null, this, value);
    }

    /**
     * Executes the given {@link Callable} with the specified captured value applied to this variable.
     *
     * @param capturedValue the value to apply during execution
     * @param code          the code to execute
     * @param <V>           the return type of the callable
     * @return the result of the callable
     * @throws Exception if the callable throws an exception
     */
    <V> V callWith(T capturedValue, Callable<V> code) throws Exception;

    /**
     * Executes the given {@link Runnable} with the specified captured value applied to this variable.
     *
     * @param capturedValue the value to apply during execution
     * @param code          the code to execute
     */
    default void runWith(T capturedValue, Runnable code) {
        try {
            callWith(capturedValue, () -> {
                code.run();
                return null;
            });
        } catch (Error | RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    /**
     * Executes the given {@link Supplier} with the specified captured value applied to this variable.
     *
     * @param capturedValue the value to apply during execution
     * @param code          the code to execute
     * @param <V>           the return type of the supplier
     * @return the result of the supplier
     */
    default <V> V supplyWith(T capturedValue, Supplier<V> code) {
        try {
            return callWith(capturedValue, code::get);
        } catch (Error | RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    /**
     * Creates a {@link ContextRelay} to propagate this variable's value across thread
     * boundaries for asynchronous executions.
     * <p>
     * The returned relay is <b>dynamic</b>: it reads this variable's value at each capture
     * point (task submission for executors, callback registration for promises). Call
     * {@link ContextRelay#snapshot()} to freeze the current value, or use
     * {@link Binding#relay()} to relay explicitly bound values instead.
     * </p>
     *
     * @return a new dynamic {@link ContextRelay} for this variable
     * @see ContextRelay#snapshot()
     * @see Binding#relay()
     */
    default ContextRelay<T> relay() {
        return new ContextRelay.WithDynamicValue<>(this);
    }

    /**
     * Convert this var to the variant with pessimistic propagation option (Strict).
     * Useful for rare cases when thread might have its own default values
     * of the context variables and they must be restored.
     * <p>The logic is the following:</p>
     * <ol>
     * <li>Save context variables from the current thread</li>
     * <li>Apply context variables from the snapshot</li>
     * <li>Execute code</li>
     * <li>Restore context variables saved in the step [1]</li>
     * </ol>
     *
     * @return a strict variant of this context variable
     */
    default ContextVar<T> strict() {
        return this;
    }

    /**
     * Convert this var to the variant that is optimized for performance.
     * <p>The logic is the following:</p>
     * <ol>
     * <li>Apply context variables from the snapshot</li>
     * <li>Execute code</li>
     * <li>Reset context variables</li>
     * </ol>
     *
     * @return an optimized variant of this context variable
     */
    default ContextVar<T> optimized() {
        return this;
    }

    /**
     * Returns the factory used to group multiple context variables of this type together.
     *
     * @return a function that creates a grouped context var from a list of variables
     */
    default Function<List<? extends ContextVar<?>>, ? extends ContextVar<List<?>>> groupFactory() {
        return ContextVarGroup.FACTORY;
    }

    /**
     * Creates a new context variable backed by the <b>platform-default</b> context storage:
     * a {@link ThreadLocal} on JDK 1.8&ndash;24 and a {@code ScopedValue} on JDK 25+.
     * <p>
     * This is the recommended, portable way to declare context variables &mdash; application
     * code depends only on the {@code ContextVar} interface and never on the underlying
     * storage. Use {@link ThreadLocalVar#of(ThreadLocal)} to pin thread-local storage on
     * every JDK, or {@code ScopedValueVar.of(...)} (JDK 25+) to opt explicitly into scoped
     * values.
     * </p>
     * <p>
     * Note that semantics follow the platform primitive: on JDK 25+ bindings are immutable
     * and visible to threads spawned while the binding is active; on earlier JDKs the value
     * is confined to the owning thread.
     * </p>
     *
     * @param <T> the type of the value held by the variable
     * @return a new platform-default context variable with an auto-generated name
     */
    public static <T> ContextVar<T> newInstance() {
        return ThreadVar.newInstance();
    }

    /**
     * Creates a new context variable backed by the <b>platform-default</b> context storage
     * (see {@link #newInstance()}), with the given diagnostic name.
     *
     * @param name the variable name, used in {@code toString()} output for debugging
     * @param <T>  the type of the value held by the variable
     * @return a new platform-default context variable
     */
    public static <T> ContextVar<T> newInstance(String name) {
        return ThreadVar.newInstance(name);
    }

    /**
     * Starts a binding chain for the specified variable and value.
     *
     * @param variable the variable to bind
     * @param value    the value to assign
     * @param <V>      the type of the value
     * @return a new {@link Binding}
     */
    public static <V> Binding<V> bind(ContextVar<V> variable, V value) {
        return new Binding<V>(null, variable, value);
    }

    /**
     * Returns an empty context variable that performs no operations and holds no state.
     * <p>
     * Reading it via {@link #get()} yields {@code null}, and applying it
     * ({@code runWith} / {@code supplyWith} / {@code callWith}) is a no-op: the wrapped
     * code executes unchanged. Relaying it produces a no-op {@link ContextRelay} that
     * propagates nothing, which makes it a safe identity element when composing relays.
     * </p>
     *
     * @param <T> the type of the value
     * @return an empty context variable
     */
    @SuppressWarnings("unchecked")
    public static <T> ContextVar<T> empty() {
        return (ContextVar<T>)ContextVarHelper.EMPTY;
    }

    /**
     * Creates a {@link ContextRelay} that propagates the specified context variables
     * across thread boundaries.
     * <p>
     * Variables of the same kind are merged into a single group variable (see
     * <a href="package-summary.html#grouping">Grouping</a>). The returned relay is
     * <b>dynamic</b> — values are read at each capture point; use
     * {@link ContextRelay#snapshot()} to freeze them, or {@link Binding#relay()} to
     * relay explicitly bound values. An empty argument list yields a no-op relay.
     * </p>
     *
     * @param contextVars the variables to relay
     * @return a dynamic {@link ContextRelay} encompassing all provided variables
     * @throws NullPointerException if {@code contextVars} is {@code null}
     * @see ContextRelay#snapshot()
     * @see Binding#relay()
     */
    @SafeVarargs
    public static ContextRelay<?> relay(ContextVar<?>... contextVars) {
        Objects.requireNonNull(contextVars, "contextVars");
        switch (contextVars.length) {
            case 0: return empty().relay();
            case 1: {
                @SuppressWarnings("unchecked")
                ContextVar<Object> solo = (ContextVar<Object>)contextVars[0];
                return solo.relay();
            }
            default: return ContextVarHelper.merge(contextVars).relay();
        }
    }

    /**
     * Creates a {@link ContextRelay} that propagates the specified set of context variables
     * across thread boundaries.
     * <p>
     * Variables of the same kind are merged into a single group variable (see
     * <a href="package-summary.html#grouping">Grouping</a>). The returned relay is
     * <b>dynamic</b> — values are read at each capture point; use
     * {@link ContextRelay#snapshot()} to freeze them, or {@link Binding#relay()} to
     * relay explicitly bound values. An empty set yields a no-op relay.
     * </p>
     *
     * @param contextVars the set of variables to relay
     * @return a dynamic {@link ContextRelay} encompassing all provided variables
     * @throws NullPointerException if {@code contextVars} is {@code null}
     * @see ContextRelay#snapshot()
     * @see Binding#relay()
     */
    public static ContextRelay<?> relay(Set<ContextVar<?>> contextVars) {
        Objects.requireNonNull(contextVars, "contextVars");
        switch (contextVars.size()) {
            case 0: return empty().relay();
            case 1: {
                @SuppressWarnings("unchecked")
                ContextVar<Object> solo = (ContextVar<Object>)contextVars.iterator().next();
                return solo.relay();
            }
            default: return ContextVarHelper.merge(contextVars).relay();
        }
    }
}