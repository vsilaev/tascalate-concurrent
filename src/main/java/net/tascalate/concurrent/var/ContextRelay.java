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

import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import net.tascalate.concurrent.DependentPromise;
import net.tascalate.concurrent.Promise;
import net.tascalate.concurrent.TaskExecutorService;
import net.tascalate.concurrent.decorators.CustomizableDependentPromiseDecorator;
import net.tascalate.concurrent.decorators.CustomizablePromiseDecorator;
import net.tascalate.concurrent.decorators.PromiseCustomizer;

/**
 * Propagates the value of a single {@link ContextVar} — or a merged group of context
 * variables — across execution boundaries: other threads, thread pools, and asynchronous
 * {@link Promise} chains.
 *
 * <p>While {@link ContextVar#bind(Object)} applies context to <b>synchronous</b> execution
 * blocks, {@code ContextRelay} transfers context to code that runs later and/or on a
 * different thread. Relays are created via {@link ContextVar#relay()} or the static
 * factories {@link ContextVar#relay(ContextVar...)} and {@link ContextVar#relay(java.util.Set)}
 * (dynamic flavor), via {@link ContextVar.Binding#relay()} to freeze explicitly bound
 * values (snapshot flavor), or combined via {@link #and(ContextRelay)} /
 * {@link #merge(ContextRelay...)}.
 *
 * <h2 id="relay-flavors">Relay flavors</h2>
 * A relay operates in one of three flavors:
 * <ul>
 *   <li><b>Dynamic</b> — holds the context variable itself and reads its value lazily,
 *       at each capture point. This is the flavor of relays created by
 *       {@code ContextVar.relay(...)}.</li>
 *   <li><b>Snapshot</b> — holds an immutable value captured once, when {@link #snapshot()}
 *       is called or when a binding chain is terminated with
 *       {@link ContextVar.Binding#relay()}; every contextual execution reuses that frozen
 *       value, regardless of when or where it runs.</li>
 *   <li><b>Composite</b> — produced by {@link #and(ContextRelay)} /
 *       {@link #merge(ContextRelay...)} when the combined members mix live and frozen
 *       values. Live members are read at each capture point, frozen members are reused
 *       as is; the group structure is built once, so a capture costs only value reads.</li>
 * </ul>
 * Merging is structural, never a nesting of decorators: members are flattened, duplicate
 * variables are removed (rightmost wins), and the result is normalized back to a plain
 * dynamic or snapshot relay whenever all members share one flavor. On a composite,
 * {@link #snapshot()} freezes the live members too, and {@link #dynamic()} discards all
 * frozen values.
 *
 * <p>{@link #dynamic()} and {@link #snapshot()} convert between the flavors:
 * {@code dynamic()} on an already dynamic relay returns {@code this}, while
 * {@code snapshot()} always captures the variable's <em>current</em> value — so calling it
 * on a snapshot relay <em>refreshes</em> the snapshot rather than returning {@code this}.
 * {@link #strict()} and {@link #optimized()} change only the propagation mode, preserving
 * both the flavor and any captured value.
 *
 * <h2 id="capture-semantics">Capture semantics</h2>
 * Every wrapping method <em>resolves</em> the relay's context at a family-specific moment.
 * What resolution yields depends on the flavor: a dynamic relay takes a fresh snapshot of
 * the variable at that moment, a snapshot relay returns its frozen binding, and a composite
 * reads its live members while reusing its frozen ones.
 * <ul>
 *   <li><b>Functional wrappers</b> ({@link #contextual(Runnable)}, {@link #contextual(Callable)},
 *       {@link #contextual(Supplier)}, etc.) — resolved when {@code contextual(...)} is invoked;
 *       every invocation of the returned action reuses the resolved context.</li>
 *   <li><b>Executor wrappers</b> ({@link #contextual(Executor)}, {@link #contextual(ExecutorService)},
 *       {@link #contextual(TaskExecutorService)}, {@link #contextual(ScheduledExecutorService)}) —
 *       resolved on each {@code execute} / {@code submit} / {@code invokeAll} /
 *       {@code invokeAny} / {@code schedule} call, so with a dynamic relay every task inherits
 *       the context active in the submitting thread at submission time.</li>
 *   <li><b>Promise wrappers</b> ({@link #contextualPromises()}, {@link #contextualPromise(Promise)}
 *       and the {@code DependentPromise} variants) — resolved each time a callback is wrapped,
 *       i.e., when each dependent stage is created on a decorated promise. With a dynamic relay
 *       each stage observes the context of the code that chained it, letting context flow
 *       through long asynchronous chains; with a snapshot relay all stages share one fixed
 *       snapshot.</li>
 * </ul>
 *
 * @param <X> the type of the relayed context value ({@code List<?>} for merged groups)
 * @see #and(ContextRelay)
 * @see #merge(ContextRelay...)
 * @see #dynamic()
 * @see #snapshot()
 * @see ContextVar#relay()
 * @see ContextVar#relay(ContextVar...)
 * @see ContextVar.Binding#relay()
 */
public abstract class ContextRelay<X> {

    ContextRelay() {}

    /** Whether this relay propagates nothing — the identity element for {@link #and}. */
    abstract boolean isEmptyRelay();

    /**
     * Returns a relay whose context variable applies <b>strict</b> (pessimistic)
     * propagation: pre-existing ambient values are saved before and restored after
     * each contextual execution. The flavor and any captured value are preserved.
     *
     * @return a strict-mode relay (may be {@code this} if already strict)
     * @see ContextVar#strict()
     */
    abstract public ContextRelay<X> strict();

    /**
     * Returns a relay whose context variable applies <b>optimized</b> propagation:
     * values are applied before and reset after each contextual execution, without
     * saving/restoring pre-existing ambient values. The flavor and any captured value
     * are preserved.
     *
     * @return an optimized-mode relay (may be {@code this} if already optimized)
     * @see ContextVar#optimized()
     */
    abstract public ContextRelay<X> optimized();

    /**
     * Supplies the context binding used by the wrapping methods.
     * <p>
     * A dynamic relay reads the variable's current value <b>at the moment of this call</b>;
     * a snapshot relay returns its previously captured, immutable binding without reading
     * the variable again; a composite reads its live members and reuses its frozen ones.
     * </p>
     *
     * @return the {@code VarBinding} to apply around contextual execution
     */
    abstract protected VarBinding<X> captureContext();

    /**
     * Returns a <b>dynamic</b> view of this relay: the context is read from the underlying
     * variable at each capture point instead of being taken from a frozen value.
     * <p>
     * For an already dynamic relay this method returns {@code this}; for a snapshot relay
     * it returns a live relay over the same variable, discarding the captured value; for a
     * composite it discards all frozen values.
     * </p>
     *
     * @return a dynamic relay over the same context variable
     * @see #snapshot()
     */
    abstract public ContextRelay<X> dynamic();

    /**
     * Returns a <b>snapshot</b> view of this relay: the current value of the underlying
     * variable is captured <b>at the moment of this call</b> and frozen; every subsequent
     * contextual execution reuses it.
     * <p>
     * Calling this method on an already frozen relay takes a <em>fresh</em> snapshot of the
     * variable's current value (it does not return {@code this}). On a composite it freezes
     * the live members too.
     * </p>
     *
     * @return a snapshot relay holding the value captured now
     * @see #dynamic()
     */
    abstract public ContextRelay<X> snapshot();

    /**
     * Dynamic flavor of {@link ContextRelay}: holds the context variable itself and
     * captures its value on every {@link #captureContext()} call.
     *
     * @param <X> the type of the relayed context value
     */
    static class WithDynamicValue<X> extends ContextRelay<X> {
        /** The relayed context variable (possibly a merged group of variables). */
        final ContextVar<X> contextVar;

        /**
         * Creates a relay for the given context variable; a {@code null} variable
         * is replaced with the no-op {@link ContextVar#empty()}.
         *
         * @param contextVar the context variable to relay
         */
        WithDynamicValue(ContextVar<X> contextVar) {
            this.contextVar = contextVar == null ? ContextVar.empty() : contextVar;
        }

        /** Returns {@code true} when the relayed variable is the no-op empty variable. */
        @Override
        boolean isEmptyRelay() {
            return contextVar == ContextVar.empty();
        }

        /** Returns a strict-mode dynamic relay; {@code this} if the variable is already strict. */
        @Override
        public ContextRelay<X> strict() {
            ContextVar<X> strictVar = contextVar.strict();
            if (strictVar == contextVar) {
                return this;
            } else {
                return new ContextRelay.WithDynamicValue<>(strictVar);
            }
        }

        /** Returns an optimized-mode dynamic relay; {@code this} if the variable is already optimized. */
        @Override
        public ContextRelay<X> optimized() {
            ContextVar<X> optimizedVar = contextVar.optimized();
            if (optimizedVar == contextVar) {
                return this;
            } else {
                return new ContextRelay.WithDynamicValue<>(optimizedVar);
            }
        }

        /** Captures the variable's current value at the moment of this call. */
        @Override
        protected VarBinding<X> captureContext() {
            return VarBinding.create(contextVar, contextVar.get());
        }

        /** Already dynamic — returns {@code this}. */
        @Override
        public ContextRelay<X> dynamic() {
            return this;
        }

        /** Freezes the variable's current value into a new snapshot relay. */
        @Override
        public ContextRelay<X> snapshot() {
            return new ContextRelay.WithCapturedValue<>(
                VarBinding.create(contextVar, contextVar.get())
            );
        }
    }

    /**
     * Snapshot flavor of {@link ContextRelay}: holds an immutable {@link VarBinding}
     * captured earlier and returns that same binding from every {@link #captureContext()}
     * call, without reading the variable again.
     *
     * @param <X> the type of the relayed context value
     */
    static class WithCapturedValue<X> extends ContextRelay<X> {
        /** The frozen variable/value pair applied to every contextual execution. */
        final VarBinding<X> varBinding;

        /**
         * Creates a relay that reuses the given binding for every contextual execution.
         *
         * @param varBinding the captured binding to propagate
         */
        WithCapturedValue(VarBinding<X> varBinding) {
            this.varBinding = varBinding;
        }

        /** Returns {@code true} when the bound variable is the no-op empty variable. */
        @Override
        boolean isEmptyRelay() {
            return varBinding.variable == ContextVar.empty();
        }

        /** Returns a strict-mode snapshot relay keeping the captured value; {@code this} if already strict. */
        @Override
        public ContextRelay<X> strict() {
            VarBinding<X> strict = varBinding.withStrictVar();
            if (strict == varBinding) {
                return this;
            } else {
                return strict.toRelay();
            }
        }

        /** Returns an optimized-mode snapshot relay keeping the captured value; {@code this} if already optimized. */
        @Override
        public ContextRelay<X> optimized() {
            VarBinding<X> optimized = varBinding.withOptimizedVar();
            if (optimized == varBinding) {
                return this;
            } else {
                return optimized.toRelay();
            }
        }

        /** Returns the frozen binding; the variable is not read. */
        @Override
        protected VarBinding<X> captureContext() {
            return varBinding;
        }

        /** Returns a live relay over the bound variable, discarding the captured value. */
        @Override
        public ContextRelay<X> dynamic() {
            return new WithDynamicValue<>(varBinding.variable);
        }

        /** Re-captures the variable's <em>current</em> value into a fresh snapshot relay. */
        @Override
        public ContextRelay<X> snapshot() {
            return varBinding.withCurrentValue().toRelay();
        }
    }

    /**
     * Combines this relay with another one so that both contexts are propagated together.
     * <p>
     * The merge is <b>structural</b>, not a nesting of decorators: the members of both
     * relays are flattened into a single relay and grouped via the usual
     * {@link ContextVar#groupFactory()} machinery, so each contextual execution applies
     * the combined context in one batch.
     * </p>
     * <p>
     * Duplicate variables (detected by identity) are merged away: the <b>rightmost
     * occurrence wins</b> — its value source (live or frozen) and propagation mode are
     * kept, and the variable is applied only once. The no-op {@link ContextVar#empty()}
     * acts as the identity element.
     * </p>
     * <p>
     * The flavor of the result is normalized: all members dynamic yields a single
     * <b>dynamic</b> relay over one merged variable; all members frozen yields a single
     * <b>snapshot</b> relay over one merged binding; a mixed set yields a flat composite
     * that reads live members and reuses frozen ones on every capture.
     * </p>
     *
     * @param other the relay to combine with; {@code null} is treated as the identity
     * @return a relay propagating the combined context
     * @see #merge(ContextRelay...)
     */
    public ContextRelay<?> and(ContextRelay<?> other) {
        if (other == null || other == this || other.isEmptyRelay()) {
            return this;
        }
        if (isEmptyRelay()) {
            return other;
        }
        return merge(this, other);
    }

    /**
     * Combines any number of relays into one, with the same rules as {@link #and(ContextRelay)}:
     * structural flattening, right-biased deduplication by variable identity, and flavor
     * normalization. Composites are flattened rather than nested, so merging already-merged
     * relays never builds decorator trees.
     *
     * @param relays the relays to combine; {@code null} elements are skipped
     * @return a relay propagating the combined context; a no-op relay for no arguments
     * @throws NullPointerException if {@code relays} is {@code null}
     * @see #and(ContextRelay)
     */
    public static ContextRelay<?> merge(ContextRelay<?>... relays) {
        return CompositeContextRelay.mergeRelays(relays);
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @return a context-bound copy of the action
     */
    public Runnable contextual(Runnable action) {
        VarBinding<?> ctxz = captureContext();
        return () -> ctxz.runWith(action);
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @param <V>    the result type of the callable
     * @return a context-bound copy of the action
     */
    public <V> Callable<V> contextual(Callable<V> action) {
        VarBinding<?> ctxz = captureContext();
        return () -> ctxz.callWith(action);
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @param <T>    the result type of the supplier
     * @return a context-bound copy of the action
     */
    public <T> Supplier<T> contextual(Supplier<T> action) {
        VarBinding<?> ctxz = captureContext();
        return () -> ctxz.supplyWith(action);
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @param <T>    the input type of the consumer
     * @return a context-bound copy of the action
     */
    public <T> Consumer<T> contextual(Consumer<T> action) {
        VarBinding<?> ctxz = captureContext();
        return v -> ctxz.runWith(() -> action.accept(v));
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @param <T>    the first input type
     * @param <U>    the second input type
     * @return a context-bound copy of the action
     */
    public <T, U> BiConsumer<T, U> contextual(BiConsumer<T, U> action) {
        VarBinding<?> ctxz = captureContext();
        return (t, u) -> ctxz.runWith(() -> action.accept(t, u));
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @param <T>    the input type
     * @param <R>    the result type
     * @return a context-bound copy of the action
     */
    public <T, R> Function<T, R> contextual(Function<T, R> action) {
        VarBinding<?> ctxz = captureContext();
        return v -> ctxz.supplyWith(() -> action.apply(v));
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @param <T>    the first input type
     * @param <U>    the second input type
     * @param <R>    the result type
     * @return a context-bound copy of the action
     */
    public <T, U, R> BiFunction<T, U, R> contextual(BiFunction<T, U, R> action) {
        VarBinding<?> ctxz = captureContext();
        return (t, u) -> ctxz.supplyWith(() -> action.apply(t, u));
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @param <T>    the input type
     * @return a context-bound copy of the action
     */
    public <T> Predicate<T> contextual(Predicate<T> action) {
        VarBinding<?> ctxz = captureContext();
        return v -> ctxz.supplyWith(() -> action.test(v));
    }

    /**
     * Wraps the given action so that it runs within this relay's context, resolved
     * <b>at the moment this method is invoked</b> (see
     * <a href="#capture-semantics">Capture semantics</a>). Every invocation of the
     * returned action reuses the resolved context.
     *
     * @param action the action to contextualize
     * @param <T>    the first input type
     * @param <U>    the second input type
     * @return a context-bound copy of the action
     */
    public <T, U> BiPredicate<T, U> contextual(BiPredicate<T, U> action) {
        VarBinding<?> ctxz = captureContext();
        return (t, u) -> ctxz.supplyWith(() -> action.test(t, u));
    }

    /**
     * Returns a promise decorator that propagates this relay's context to all callbacks
     * of the decorated promise.
     * <p>
     * The context is resolved <b>each time a callback is wrapped</b> — i.e., when each
     * dependent stage is created on a decorated promise (see
     * <a href="#capture-semantics">Capture semantics</a>). With a dynamic relay every stage
     * observes the context active in the code that chained it; with a
     * {@linkplain #snapshot() snapshot} relay every callback of every transformed promise
     * runs within the one frozen snapshot — suitable for reusable decorators created
     * ahead of time.
     * </p>
     * <p>
     * The returned function detects {@link DependentPromise} instances at runtime; use
     * {@link #contextualDependentPromises()} when the static {@code DependentPromise}
     * type must be preserved by the chain.
     * </p>
     *
     * @param <T> the promise result type
     * @return a function wrapping promises with this relay's context
     * @see #snapshot()
     * @see #dynamic()
     */
    public <T> Function<Promise<T>, Promise<T>> contextualPromises() {
        PromiseCustomizer customizer = new ContextualPromiseCustomizer(this);
        return p -> p instanceof DependentPromise
                    ?
                    new CustomizableDependentPromiseDecorator<>((DependentPromise<T>)p, customizer)
                    :
                    new CustomizablePromiseDecorator<>(p, customizer);
    }

    /**
     * Wraps the given promise so that all its composition callbacks run within this
     * relay's context, resolved each time a callback is wrapped (see
     * <a href="#capture-semantics">Capture semantics</a>).
     * <p>
     * This is a single-use variant of {@link #contextualPromises()}: instead of returning
     * a decorator function, it directly decorates the provided promise. Use a
     * {@linkplain #snapshot() snapshot} relay to pin one fixed snapshot for all stages.
     * </p>
     *
     * @param <T> the promise result type
     * @param promise the promise to contextualize
     * @return a context-bound copy of the promise
     * @see #contextualPromises()
     */
    public <T> Promise<T> contextualPromise(Promise<T> promise) {
        PromiseCustomizer customizer = new ContextualPromiseCustomizer(this);
        return promise instanceof DependentPromise
               ?
               new CustomizableDependentPromiseDecorator<>((DependentPromise<T>)promise, customizer)
               :
               new CustomizablePromiseDecorator<>(promise, customizer);
    }

    /**
     * Type-preserving variant of {@link #contextualPromises()} for chains that operate on
     * {@link DependentPromise} and must keep its extended API surface. Capture semantics
     * are identical: the relay's flavor decides between per-registration resolution
     * (dynamic) and one fixed snapshot (snapshot).
     *
     * @param <T> the promise result type
     * @return a function wrapping dependent promises with this relay's context
     * @see #contextualPromises()
     */
    public <T> Function<DependentPromise<T>, DependentPromise<T>> contextualDependentPromises() {
        PromiseCustomizer customizer = new ContextualPromiseCustomizer(this);
        return p -> new CustomizableDependentPromiseDecorator<>(p, customizer);
    }

    /**
     * Type-preserving variant of {@link #contextualPromise(Promise)} for chains that
     * operate on {@link DependentPromise} and must keep its extended API surface.
     * Capture semantics are identical: the relay's flavor decides between
     * per-registration resolution (dynamic) and one fixed snapshot (snapshot).
     *
     * @param <T> the promise result type
     * @param promise the dependent promise to contextualize
     * @return a context-bound copy of the dependent promise
     * @see #contextualDependentPromises()
     */
    public <T> DependentPromise<T> contextualDependentPromise(DependentPromise<T> promise) {
        PromiseCustomizer customizer = new ContextualPromiseCustomizer(this);
        return new CustomizableDependentPromiseDecorator<>(promise, customizer);
    }

    /**
     * Returns a context-aware view of the given executor.
     * <p>
     * The context is resolved on every {@link Executor#execute(Runnable) execute(...)} call.
     * With a dynamic relay the <em>submitting</em> thread's context is captured at that
     * moment, so tasks submitted from different contexts inherit different snapshots;
     * with a {@linkplain #snapshot() snapshot} relay the frozen value is applied to
     * every task.
     * </p>
     *
     * @param executor the executor to decorate
     * @return a context-aware executor delegating to the given one
     */
    public Executor contextual(Executor executor) {
        return contextualExecutor(executor, ContextualExecutor::new);
    }

    /**
     * Returns a context-aware view of the given executor service.
     * <p>
     * The context is resolved on each {@code submit} / {@code invokeAll} / {@code invokeAny}
     * call: a dynamic relay captures the context active in the submitting thread at its
     * submission time, a {@linkplain #snapshot() snapshot} relay applies its frozen value
     * to every task.
     * </p>
     *
     * @param executorService the executor service to decorate
     * @return a context-aware executor service delegating to the given one
     */
    public ExecutorService contextual(ExecutorService executorService) {
        return contextualExecutor(executorService, ContextualExecutorService::new);
    }

    /**
     * Returns a context-aware view of the given task executor service
     * (promise-returning variant of {@link ExecutorService}).
     * <p>
     * The context is resolved on each {@code submit} / {@code invokeAll} / {@code invokeAny}
     * call: a dynamic relay captures the context active in the submitting thread at its
     * submission time, a {@linkplain #snapshot() snapshot} relay applies its frozen value
     * to every task.
     * </p>
     *
     * @param executorService the task executor service to decorate
     * @return a context-aware task executor service delegating to the given one
     */
    public TaskExecutorService contextual(TaskExecutorService executorService) {
        return contextualExecutor(executorService, ContextualTaskExecutorService::new);
    }

    /**
     * Returns a context-aware view of the given scheduled executor service.
     * <p>
     * The context is resolved on each {@code schedule} / {@code scheduleAtFixedRate} /
     * {@code scheduleWithFixedDelay} call (a fresh snapshot for a dynamic relay, the frozen
     * value for a {@linkplain #snapshot() snapshot} relay). Note that for periodic tasks
     * the context resolved at scheduling time is reused for every repetition of the task.
     * </p>
     *
     * @param executorService the scheduled executor service to decorate
     * @return a context-aware scheduled executor service delegating to the given one
     */
    public ScheduledExecutorService contextual(ScheduledExecutorService executorService) {
        return contextualExecutor(executorService, ContextualScheduledExecutorService::new);
    }

    /**
     * Instantiates a contextual executor decorator via the supplied constructor reference.
     *
     * @param delegate the executor to decorate
     * @param ctr      constructor reference of the decorator class
     * @param <D>      the executor type
     * @return the decorated executor
     */
    private <D extends Executor> D contextualExecutor(D delegate,
                                                      BiFunction<D, ContextRelay<?>, D> ctr) {
        return ctr.apply(delegate, this);
    }
}