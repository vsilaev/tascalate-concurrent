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
/**
 * Provides a uniform API for <i>context variables</i> — values associated with the current
 * execution context (thread, scoped execution, request) — along with facilities to propagate
 * them across synchronous code blocks, {@link java.util.concurrent.Executor}s, and asynchronous
 * {@link net.tascalate.concurrent.Promise} chains.
 *
 * <h2>Context variables</h2>
 * Every context variable implements the core interface
 * {@link net.tascalate.concurrent.var.ContextVar} and holds a value that is visible only within
 * its execution context. Variables are created through the following entry points:
 * <table>
 *   <caption>Context variable creation entry points</caption>
 *   <tr><th>Entry point</th><th>Backing storage</th><th>Notes</th></tr>
 *   <tr>
 *     <td>{@link net.tascalate.concurrent.var.ContextVar#newInstance()} /
 *         {@link net.tascalate.concurrent.var.ContextVar#newInstance(String)}</td>
 *     <td>Platform-default (multi-release)</td>
 *     <td>Backed by {@link java.lang.ThreadLocal} on JDK 1.8&ndash;24 and by
 *         {@code java.lang.ScopedValue} on JDK 25+. Implemented internally by the
 *         package-private {@code ThreadVar} class, which has a separate variant in each
 *         source set. The recommended, portable default choice.</td>
 *   </tr>
 *   <tr>
 *     <td>{@link net.tascalate.concurrent.var.ThreadLocalVar}</td>
 *     <td>{@link java.lang.ThreadLocal}</td>
 *     <td>Explicit thread-local storage on every JDK; can also wrap an existing
 *         {@code ThreadLocal} via {@code ThreadLocalVar.of(...)}.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code net.tascalate.concurrent.var.ScopedValueVar}</td>
 *     <td>{@code java.lang.ScopedValue}</td>
 *     <td>Available only in the Java 25+ source set. Immutable scoped binding; inherently
 *         safe for virtual threads.</td>
 *   </tr>
 *   <tr>
 *     <td>{@link net.tascalate.concurrent.var.CustomContextVar}</td>
 *     <td>User-supplied accessors</td>
 *     <td>Integrates arbitrary external context stores (e.g., Spring
 *         {@code RequestContextHolder} / request attributes, SLF4J MDC, security contexts)
 *         via {@code Supplier} / {@code Consumer} / {@code Runnable} delegates.</td>
 *   </tr>
 * </table>
 * <p>{@code ThreadLocalVar}, {@code CustomContextVar} and the platform-default variables on
 * JDK 1.8&ndash;24 are <i>modifiable</i>
 * ({@link net.tascalate.concurrent.var.ModifiableContextVar}); values are written directly into
 * the underlying storage. {@code ScopedValueVar} and the platform-default variables on JDK 25+
 * are immutable: a value can only be <i>bound</i> for the duration of an execution scope.
 *
 * <h2>Synchronous execution: the {@code bind} operator</h2>
 * Values are assigned to context variables for the duration of a synchronous block via chains of
 * {@code bind} operators, terminated by {@code run(...)}, {@code supply(...)} or {@code call(...)}:
 * <pre>{@code
 * ContextVar<String> currentUser = ContextVar.newInstance("currentUser");
 * ContextVar<String> traceId     = ContextVar.newInstance("traceId");
 *
 * ContextVar.bind(currentUser, "alice")
 *           .bind(traceId, "tx-123")
 *           .run(() -> {
 *               System.out.println(currentUser.get()); // "alice"
 *           });
 * // outside the block the previous values are restored (strict) or cleared (optimized)
 * }</pre>
 * Variables bound together in one chain are applied as a single unit; see
 * <a href="#grouping">Grouping</a> below.
 *
 * <h2>Asynchronous execution: {@code ContextRelay}</h2>
 * To transfer context across thread boundaries, capture the variables into a
 * {@link net.tascalate.concurrent.var.ContextRelay} and attach it to an executor or a promise
 * chain:
 * <pre>{@code
 * ContextRelay<?> relay = ContextVar.relay(currentUser, traceId);
 * ExecutorService pooled = relay.contextual(Executors.newCachedThreadPool());
 * pooled.submit(task); // the task runs with the context active at submit() time
 * }</pre>
 * For {@link net.tascalate.concurrent.Promise} chains, use
 * {@link net.tascalate.concurrent.var.ContextRelay#contextualPromises()}:
 * <pre>{@code
 * // Dynamic relay (default): each stage captures the context of the code that chains it
 * Promise<String> bound = relay
 *     .contextualPromises()
 *     .apply(originalPromise)
 *     .thenApply(v -> transform(v));
 *
 * // Snapshot relay: one fixed snapshot shared by every stage of every decorated promise
 * Function<Promise<String>, Promise<String>> frozen =
 *     relay.snapshot().contextualPromises();
 * }</pre>
 * Alternatively, freeze <em>explicitly bound</em> values into a snapshot relay by terminating
 * a binding chain with {@link net.tascalate.concurrent.var.ContextVar.Binding#relay() relay()}:
 * <pre>{@code
 * ContextRelay<?> frozen = ContextVar.bind(currentUser, "alice")
 *                                    .bind(traceId, "tx-123")
 *                                    .relay();
 * ExecutorService pooled = frozen.contextual(Executors.newCachedThreadPool());
 * // every task runs with currentUser="alice", traceId="tx-123",
 * // regardless of the submitting thread's context
 * }</pre>
 *
 * <h2>Relay flavors: dynamic vs snapshot</h2>
 * A {@code ContextRelay} operates in one of two flavors, selected via
 * {@link net.tascalate.concurrent.var.ContextRelay#dynamic() dynamic()} and
 * {@link net.tascalate.concurrent.var.ContextRelay#snapshot() snapshot()}:
 * <ul>
 *   <li><b>Dynamic</b> (the default for relays created by {@code ContextVar.relay(...)}) —
 *       holds the context variables themselves and reads their values lazily, at each
 *       capture point listed below.</li>
 *   <li><b>Snapshot</b> — holds an immutable value captured once: either the variables'
 *       current values at the moment {@code snapshot()} is called, or the values explicitly
 *       bound in a {@code ContextVar.bind(...)} chain terminated with {@code relay()}.
 *       Every contextual execution reuses that frozen value.</li>
 * </ul>
 * {@code dynamic()} on an already dynamic relay returns the same instance; {@code snapshot()}
 * always captures the <em>current</em> value, so calling it on a snapshot relay refreshes the
 * snapshot — even on a relay built from bound values, where it re-reads the variables rather
 * than restoring the bound ones. {@code strict()} / {@code optimized()} change only the
 * propagation mode and preserve both the flavor and any captured value.
 *
 * <h2>Capture semantics</h2>
 * Every entry point <em>resolves</em> the relay's context at a specific moment; what that
 * yields depends on the flavor — a fresh reading of the variables for a dynamic relay, the
 * frozen value for a snapshot relay:
 * <table>
 *   <caption>Context resolution timing</caption>
 *   <tr><th>Entry point</th><th>Context resolved</th></tr>
 *   <tr>
 *     <td>{@code ContextVar.bind(...).run/supply/call}</td>
 *     <td>Values are fixed by the binding chain and applied for the duration of the block
 *         (synchronous execution).</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ContextVar.bind(...).relay()}</td>
 *     <td>Values are fixed by the binding chain; the returned <b>snapshot</b> relay applies
 *         them to every contextual execution, regardless of the ambient context.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ContextRelay.contextual(Runnable / Callable / Supplier / Function / ...)}</td>
 *     <td>When the {@code contextual(...)} method is invoked; every invocation of the returned
 *         action reuses the resolved context. A dynamic relay takes a fresh snapshot at that
 *         moment.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ContextRelay.contextual(Executor / ExecutorService / TaskExecutorService /
 *         ScheduledExecutorService)}</td>
 *     <td>On each {@code execute}, {@code submit}, {@code invokeAll}, {@code invokeAny} and
 *         {@code schedule} call. A dynamic relay captures the submitting thread's context at
 *         submission time; a snapshot relay applies its frozen value to every task.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ContextRelay.contextualPromises()} / {@code contextualPromise(...)}
 *         (and the {@code DependentPromise} variants)</td>
 *     <td>Each time a callback is wrapped on a decorated promise (i.e., when each dependent
 *         stage is created). A dynamic relay lets context flow through long asynchronous
 *         chains — every stage observes the context of the code that chained it; a snapshot
 *         relay applies one fixed snapshot to all stages.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ContextRelay.snapshot()}</td>
 *     <td>Immediately — captures the variables' current values and returns a frozen relay.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code ContextRelay.dynamic()}</td>
 *     <td>Never captures — returns a live relay that resolves values at each capture point.</td>
 *   </tr>
 * </table>
 * <p>For periodic tasks submitted to a contextual {@link java.util.concurrent.ScheduledExecutorService},
 * the context resolved at scheduling time is reused for every repetition of the task.
 *
 * <h2>Strict vs optimized propagation</h2>
 * Each context variable (and relay) can be switched between two propagation modes:
 * <ul>
 *   <li><b>{@link net.tascalate.concurrent.var.ContextVar#strict() strict}</b> (default) &mdash;
 *       saves the ambient values of the executing thread, applies the snapshot, executes the code,
 *       then restores the saved values. Use when threads may carry pre-existing context that must
 *       not be lost.</li>
 *   <li><b>{@link net.tascalate.concurrent.var.ContextVar#optimized() optimized}</b> &mdash;
 *       applies the snapshot, executes the code, then clears the variables without saving anything.
 *       Faster, but destructive to ambient values.</li>
 * </ul>
 * <p>Scoped-value backed variables ({@code ScopedValueVar}, and the platform-default variables
 * from {@code ContextVar.newInstance()} on JDK 25+) are inherently strict: binding a scoped value
 * shadows the outer binding and restores it automatically when the scope completes, so
 * {@code strict()} / {@code optimized()} are identity transformations for them.
 *
 * <h2><a id="grouping">Grouping</a></h2>
 * When several variables are relayed together ({@code ContextVar.relay(var1, var2, ...)}) or bound
 * in one chain, variables of the same kind are merged into a single group variable via each
 * variable's {@code groupFactory()}:
 * <ul>
 *   <li>{@code ThreadLocalVar}s &rarr; {@link net.tascalate.concurrent.var.ThreadLocalVarGroup}</li>
 *   <li>{@code ScopedValueVar}s &rarr; {@code net.tascalate.concurrent.var.ScopedValueVarGroup},
 *       which binds all values within a single {@code java.lang.ScopedValue.Carrier}</li>
 *   <li>other {@code ModifiableContextVar}s &rarr;
 *       {@link net.tascalate.concurrent.var.ModifiableContextVarGroup}</li>
 *   <li>arbitrary mixed variables &rarr; {@link net.tascalate.concurrent.var.ContextVarGroup}</li>
 * </ul>
 * Platform-default variables created via {@code ContextVar.newInstance()} are grouped according
 * to their backing storage on the running JDK. Grouping applies, saves, restores and clears all
 * member variables in one batch, minimizing the overhead of context switching.
 *
 * <h2>Portability across JDKs</h2>
 * This package is part of a multi-release JAR. The platform-default variables created via
 * {@link net.tascalate.concurrent.var.ContextVar#newInstance()} are backed by the package-private
 * {@code ThreadVar} class, which has a separate implementation in each source set:
 * <ul>
 *   <li><b>JDK 1.8&ndash;24:</b> {@code ThreadVar} is backed by {@code ThreadLocal}; values are
 *       confined to the owning thread and may be mutated directly.</li>
 *   <li><b>JDK 25+:</b> {@code ThreadVar} is backed by {@code ScopedValue} (mutation via
 *       {@code set}/{@code remove} is unsupported; values are bound per scope), and the
 *       {@code ScopedValueVar} / {@code ScopedValueVarGroup} classes become available.</li>
 * </ul>
 * Application code should create portable variables via {@code ContextVar.newInstance()} and
 * depend only on the {@code ContextVar} interface, never on a concrete storage class; use
 * {@code ThreadLocalVar} to pin thread-local semantics on every JDK, or {@code ScopedValueVar}
 * to opt explicitly into scoped values on JDK 25+.
 *
 * <h2>Integrating custom context stores</h2>
 * External context holders are adapted with {@code CustomContextVar.define(...)}:
 * <pre>{@code
 * ModifiableContextVar<RequestAttributes> requestVars = CustomContextVar.define(
 *     "requestAttributes",
 *     () -> RequestContextHolder.getRequestAttributes(),
 *     attrs -> RequestContextHolder.setRequestAttributes(attrs),
 *     () -> RequestContextHolder.resetRequestAttributes()
 * );
 * }</pre>
 * Such variables participate in bindings, relays, grouping, and strict/optimized modes exactly
 * like built-in ones.
 *
 * <p>The remaining classes of the package ({@code ThreadVar}, {@code VarBinding},
 * {@code VarAssignment}, {@code ContextVarHelper}, executor decorators, promise customizers)
 * are internal machinery and are not intended for direct use.
 *
 * @author Valery Silaev
 * @see net.tascalate.concurrent.var.ContextVar
 * @see net.tascalate.concurrent.var.ContextVar#newInstance()
 * @see net.tascalate.concurrent.var.ContextRelay
 * @see net.tascalate.concurrent.var.ThreadLocalVar
 * @see net.tascalate.concurrent.var.CustomContextVar
 */
package net.tascalate.concurrent.var;