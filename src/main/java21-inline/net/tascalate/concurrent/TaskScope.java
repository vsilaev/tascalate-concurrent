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
package net.tascalate.concurrent;

import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import net.tascalate.concurrent.var.ContextRelay;

/**
 * A structured-concurrency scope that manages a set of forked asynchronous tasks,
 * adapted to work seamlessly with the Tascalate Concurrent {@link Promise} API.
 * Requires JDK 21 or later.
 *
 * <h2>Comparison with the JDK {@code StructuredTaskScope}</h2>
 * <p>
 * The JDK's {@code StructuredTaskScope} (incubated in JEP 428, previewed from
 * JEP 453 onwards) expresses completion policies as {@code Joiner} objects:
 * {@code allSuccessfulOrThrow()}, {@code anySuccessfulOrThrow()},
 * {@code allUntil(...)}, or a hand-written {@code Joiner} implementation.
 * While useful for simple scenarios, these joiners become cumbersome when complex
 * aggregation logic is required (e.g., "wait for the first 3 successes, ignore
 * failures, and cancel the rest"). It is also a preview API requiring
 * {@code --enable-preview}, and its {@code Subtask} handles may only be read after
 * {@code join()} has returned.
 * </p>
 * <p>
 * {@code TaskScope} takes a fundamentally different approach: instead of predefined
 * joiners, it exposes completed tasks as a <b>lazy Java {@link Stream}</b> via
 * {@link #completions()}. Every forked task is a {@link Promise} -- a cancellable,
 * interruptible {@link java.util.concurrent.CompletionStage} that may be composed,
 * timed out or retried independently of the scope. Because {@link Promise.State}
 * constants implement {@link java.util.function.Predicate}, you can use them directly
 * in {@code Stream.filter()} for highly expressive, declarative combinator logic:
 * </p>
 * <pre>{@code
 * try (TaskScope scope = TaskScope.builder().build()) {
 *     for (String url : urls) {
 *         scope.fork(() -> fetchFromUrl(url));
 *     }
 *
 *     List<String> results = scope.completions()
 *         .filter(Promise.State.SUCCESS)   // Promise.State is a Predicate<Promise<?>>
 *         .map(Promise::join)              // Stream<Object>: the scope is heterogeneous
 *         .limit(3)                        // Short-circuits after 3 successes
 *         .map(String.class::cast)
 *         .toList();                       // JDK 16+ Stream API
 *
 * } // try-with-resources cancels the remaining tasks and waits for them to finish
 * }</pre>
 *
 * <h2>Key Characteristics</h2>
 * <ul>
 *   <li><b>Lazy Stream-based consumption:</b> {@link #completions()} yields tasks
 *       exactly as they finish. Short-circuiting stream operations ({@code limit},
 *       {@code findFirst}, {@code takeWhile}) stop consumption early, and the
 *       enclosing {@code try-with-resources} block cancels the remaining tasks and
 *       waits for them to finish.</li>
 *   <li><b>Owner-thread confinement:</b> forking, consuming completions,
 *       {@link #reset()} and {@link #close()} must all be performed by the thread
 *       that created the scope; any other thread receives an
 *       {@link IllegalStateException}. The scope owns no background timer thread.</li>
 *   <li><b>Termination guarantee:</b> cleanup does not merely request cancellation,
 *       it waits for the running tasks to leave the user code -- see
 *       <i>Termination Support</i> below.</li>
 *   <li><b>Reusable via {@link #reset()}:</b> Unlike the JDK's single-use
 *       {@code StructuredTaskScope}, a {@code TaskScope} can be reset and reused
 *       for multiple independent batches of work within the same thread.</li>
 *   <li><b>Any executor:</b> virtual threads by default, or an existing pool supplied
 *       via {@link Builder#executor(ExecutorService)}; the ownership flag decides
 *       whether {@link #close()} shuts that executor down.</li>
 *   <li><b>Nested scopes via {@link #toBuilder()}:</b> A child scope inherits the
 *       parent's executor and context relay while maintaining its own lifecycle, and
 *       never owns -- hence never shuts down -- the inherited executor.</li>
 *   <li><b>Context propagation:</b> {@link Builder#contextualizer(ContextRelay)}
 *       applies a context snapshot to every forked task and clears it afterwards.</li>
 * </ul>
 *
 * <h2>Timeout Support</h2>
 * <p>
 * A pragmatic scope-level timeout can be configured via
 * {@link Builder#timeout(Duration)} and inspected with {@link #isTimedOut()}.
 * </p>
 * <p>
 * When the timeout expires, the scope is marked as timed out and all currently
 * tracked forked promises are cancelled. The timeout does <b>not</b> call
 * {@link #close()} or {@link #reset()}; {@link #completions()} remains usable
 * and will simply observe the cancelled tasks.
 * </p>
 * <p>
 * Any subsequent {@link #fork(Callable)} or {@link #fork(Runnable)} call after
 * the timeout has fired throws a {@link CompletionException} wrapping a
 * {@link TimeoutException}.
 * </p>
 * <p>
 * The timeout is scheduled through {@code AsyncInternals.delay(Duration)} and
 * therefore does not require the scope itself to own or manage a background
 * timer thread. The timeout does not break the owner-thread confinement of
 * {@link #close()} and {@link #reset()}; those methods still perform the
 * structural cleanup exclusively on the owner thread.
 * </p>
 * <p>
 * {@link #reset()} does not restart or clear an already configured timeout.
 * </p>
 * <ul>
 *   <li><b>Per-task timeout:</b> Chain {@link Promise#orTimeout(java.time.Duration, boolean)}
 *       on the promise returned by {@link #fork(Callable)}. If the timeout expires, the
 *       task is cancelled with a {@link java.util.concurrent.CancellationException}.</li>
 *   <li><b>Global batch timeout:</b> Fork a "sleep" task first, then use
 *       {@code completions().takeWhile(p -> p != timeoutPromise)} to stop processing
 *       when the timeout task completes. This works naturally with virtual threads
 *       (the default), where a sleeping thread costs almost no resources.</li>
 * </ul>
 *
 * <h2>Termination Support</h2>
 * <p>
 * {@link #reset()} and {@link #close()} cancel the remaining forked tasks and then
 * wait for the already running ones to leave the user code, so that no forked
 * execution outlives the scope. Tasks cancelled <b>before</b> they started are
 * released immediately by their completion hook: they are never waited for and
 * never execute user code.
 * </p>
 * <p>
 * The wait is unbounded by default, matching the semantics of the JDK's
 * {@code StructuredTaskScope}. When forked code may block in non-interruptible
 * operations, use the bounded overloads {@link #reset(Duration)} and
 * {@link #close(Duration)}, which report the outcome instead of blocking forever:
 * </p>
 * <pre>{@code
 * if (!scope.reset(Duration.ofSeconds(5))) {
 *     // Some tasks are still unwinding -- their results may arrive later
 * }
 * }</pre>
 * <p>
 * The wait ignores interrupts of the owner thread and restores its interrupted
 * status on return. Neither overload throws when the wait expires: both return
 * {@code false} if executions were still running when the wait ended, while
 * {@link #isIdle()} reports the current state. Results arriving after an expired
 * wait are stale and are silently discarded by {@link #completions()},
 * {@link #take()} and {@link #takeValue()}, so they never leak into a later batch.
 * </p>
 * <p>
 * Note that {@code try}-with-resources always invokes the no-argument
 * {@link #close()}; call {@link #close(Duration)} explicitly to bound the wait.
 * </p>
 *
 * @author vsilaev
 * @see Promise
 * @see Promise.State
 * @see TaskCompletionService
 * @see ContextRelay
 */
public class TaskScope implements AutoCloseable {

    /** Monotonically increasing counter for auto-generated scope names. */
    private static final AtomicLong SCOPE_ID = new AtomicLong(0);

    /** Human-readable name for debugging and logging. */
    private final String name;

    /**
     * The executor used to run forked tasks. Always non-null.
     * <p>
     * The {@link #ownExecutor} flag determines whether {@link #close()} will
     * shut this executor down.
     * </p>
     */
    private final ExecutorService executorService;

    /** Whether this scope is responsible for shutting down the executor. */
    private final boolean ownExecutor;

    /** Completion service that tracks submitted tasks and their results. */
    private final TaskCompletionService<Object> completionService;

    /** Optional context relay applied to every forked task. */
    private final ContextRelay<?> contextualizer;

    /** Set of all currently tracked (not yet consumed) forked promises. */
    private final Set<Promise<?>> allFutures = ConcurrentHashMap.newKeySet();

    /** Optional scope-level timeout duration. */
    private final Duration timeout;

    /** Promise that fires when the scope-level timeout expires, or null. */
    private final Promise<Duration> timeoutPromise;

    /** Set to true once the scope-level timeout has fired. */
    private volatile boolean timedOut;

    /** The thread that created this scope. All mutating operations are confined to it. */
    private final Thread owner = Thread.currentThread();

    /** Guards {@link #live} and owns {@link #idle}. */
    private final ReentrantLock lock = new ReentrantLock();
    
    /** Signalled when the last live execution finishes. */
    private final Condition idle = lock.newCondition();
    
    /** Number of submitted but unfinished executions. Guarded by {@link #lock}. */
    private int live; // guarded by lock
    
    // =========================================================================
    // Construction
    // =========================================================================

    /**
     * Primary constructor. Use {@link #builder()} or {@link #toBuilder()} instead
     * of calling this directly.
     *
     * @param name            the scope name (must not be null)
     * @param executorService the executor to run forked tasks on (must not be null)
     * @param ownExecutor     if {@code true}, {@link #close()} will shut down the executor
     * @param contextualizer  optional context relay applied to every forked task (may be null)
     * @param timeout         optional scope-level timeout, or null for no timeout
     */
    protected TaskScope(String name,
                        ExecutorService executorService,
                        boolean ownExecutor,
                        ContextRelay<?> contextualizer,
                        Duration timeout) {
        Objects.requireNonNull(executorService, "executorService may not be null");
        this.name = name;
        this.executorService = executorService;
        this.ownExecutor = ownExecutor;
        this.completionService = new TaskExecutorCompletionService<>(executorService);
        this.contextualizer = contextualizer;
        this.timeout = timeout;

        if (timeout != null) {
            Promise<Duration> delay = AsyncInternals.delay(timeout);
            this.timeoutPromise = delay;

            delay.whenComplete((d, e) -> {
                // If the delay promise is cancelled, usually by close(), do not
                // treat this as a timeout.
                if (e == null) {
                    handleTimeout();
                }
            });
        } else {
            this.timeoutPromise = null;
        }
    }
    
    /**
     * Backward-compatible constructor without a timeout.
     */
    protected TaskScope(String name,
                        ExecutorService executorService,
                        boolean ownExecutor,
                        ContextRelay<?> contextualizer) {
        this(name, executorService, ownExecutor, contextualizer, null);
    }

    /**
     * Starts building a new {@link TaskScope}.
     * <p>
     * If no executor or thread factory is configured, the builder defaults to
     * {@link Executors#newVirtualThreadPerTaskExecutor()} (JDK 21+), which the
     * scope will own and shut down on {@link #close()}.
     * </p>
     *
     * @return a new builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Creates a new {@link Builder} pre-populated with the configuration of this scope,
     * suitable for creating <b>nested child scopes</b>.
     * <p>
     * The returned builder:
     * </p>
     * <ul>
     *   <li>Generates a <b>fresh unique name</b> for the child scope (the parent's
     *       name is not copied).</li>
     *   <li>Inherits the parent's {@link ContextRelay} so that forked tasks in the
     *       child scope automatically receive the same context propagation.</li>
     *   <li>Inherits the parent's executor but marks it as <b>unowned</b>
     *       ({@code ownExecutor = false}), regardless of whether the parent owns it.
     *       This prevents the child from accidentally shutting down the parent's
     *       executor when the child closes. The parent remains solely responsible
     *       for executor lifecycle.</li>
     * </ul>
     *
     * <h3>Example: Nested Scopes</h3>
     * <pre>{@code
     * try (TaskScope parent = TaskScope.builder()
     *         .name("ParentScope")
     *         .threadFactory(Thread.ofVirtual().name("agg-", 0).factory())
     *         .contextualizer(traceRelay)
     *         .build()) {
     *
     *     parent.fork(() -> fetchMetadata());
     *
     *     // Child inherits executor + contextualizer, gets a new auto-generated name
     *     try (TaskScope child = parent.toBuilder()
     *             .name("ChildDetailFetch")  // optional: override the auto name
     *             .build()) {
     *
     *         for (int i = 0; i < 50; i++) {
     *             child.fork(() -> fetchDetail(i));
     *         }
     *
     *         List<Object> details = child.completions()
     *             .filter(Promise.State.SUCCESS)
     *             .map(Promise::join)
     *             .toList();
     *
     *     } // child closes: cancels remaining child tasks, does NOT shut down executor
     *
     * } // parent closes: cancels remaining parent tasks AND shuts down executor
     * }</pre>
     *
     * @return a new builder pre-populated with this scope's configuration
     */
    public Builder toBuilder() {
        Builder b = new Builder();
        // name is left null → build() will auto-generate a fresh child name
        b.contextualizer = this.contextualizer;
        if (this.executorService != null) {
            // Child never owns the parent's executor
            b.executor(this.executorService, false);
        }
        return b;
    }

    // =========================================================================
    // Builder
    // =========================================================================

    /**
     * Fluent builder for {@link TaskScope}, eliminating the need for combinatorial
     * constructor overloads.
     * <p>
     * The builder supports the following configuration options:
     * </p>
     * <ul>
     *   <li>{@link #name(String)} — human-readable scope name for debugging.</li>
     *   <li>{@link #executor(ExecutorService)} — external executor, <b>not owned</b>
     *       by default (the scope will not shut it down).</li>
     *   <li>{@link #executor(ExecutorService, boolean)} — external executor with
     *       explicit ownership control.</li>
     *   <li>{@link #threadFactory(ThreadFactory)} — creates a thread-per-task executor
     *       from the given factory; the scope <b>owns</b> the resulting executor.</li>
     *   <li>{@link #contextualizer(ContextRelay)} — context relay applied to every
     *       forked task for automatic context propagation.</li>
     * </ul>
     * <p>
     * If neither an executor nor a thread factory is specified, {@link #build()}
     * defaults to {@link Executors#newVirtualThreadPerTaskExecutor()} (JDK 21+),
     * which the scope owns.
     * </p>
     */
    public static class Builder {

        /** Scope name; {@code null} means auto-generate in {@link #build()}. */
        private String name;

        /** Explicitly provided executor service. */
        private ExecutorService executorService;

        /** Thread factory used to create a thread-per-task executor. */
        private ThreadFactory threadFactory;

        /** Whether the scope should shut down the executor on close. */
        private boolean ownExecutor = false;

        /** Context relay applied to every forked task. */
        private ContextRelay<?> contextualizer;
        
        /** Optional scope-level timeout; null means no timeout. */
        private Duration timeout;

        /**
         * Creates a new builder with default settings.
         * <p>
         * The scope name is <b>not</b> generated here; it is generated lazily in
         * {@link #build()} only if no explicit name was set via {@link #name(String)}.
         * </p>
         */
        Builder() {
            // Intentionally empty: name is resolved lazily in build()
        }

        /**
         * Sets the name of the task scope, useful for debugging and logging.
         *
         * @param name the scope name (must not be null)
         * @return this builder
         */
        public Builder name(String name) {
            this.name = Objects.requireNonNull(name, "name may not be null");
            return this;
        }

        /**
         * Sets the {@link ExecutorService} to be used for executing forked tasks.
         * <p>
         * By default, the scope will <b>not</b> own this executor and will not
         * shut it down when {@link TaskScope#close()} is called.
         * </p>
         *
         * @param executorService the executor service (must not be null)
         * @return this builder
         */
        public Builder executor(ExecutorService executorService) {
            this.executorService = Objects.requireNonNull(executorService, "executorService may not be null");
            this.threadFactory = null;
            this.ownExecutor = false;
            return this;
        }

        /**
         * Sets the {@link ExecutorService} and explicitly specifies ownership.
         *
         * @param executorService the executor service (must not be null)
         * @param ownExecutor     if {@code true}, the scope will shut down this
         *                        executor when {@link TaskScope#close()} is called
         * @return this builder
         */
        public Builder executor(ExecutorService executorService, boolean ownExecutor) {
            this.executorService = Objects.requireNonNull(executorService, "executorService may not be null");
            this.threadFactory = null;
            this.ownExecutor = ownExecutor;
            return this;
        }

        /**
         * Sets the {@link ThreadFactory} to create a new thread-per-task executor.
         * <p>
         * When a thread factory is provided, the scope <b>will</b> own the resulting
         * executor and will shut it down when {@link TaskScope#close()} is called.
         * </p>
         *
         * @param threadFactory the thread factory (must not be null)
         * @return this builder
         */
        public Builder threadFactory(ThreadFactory threadFactory) {
            this.threadFactory = Objects.requireNonNull(threadFactory, "threadFactory may not be null");
            this.executorService = null;
            this.ownExecutor = true;
            return this;
        }

        /**
         * Sets the {@link ContextRelay} to propagate context variables to forked tasks.
         * <p>
         * Every task forked within the resulting scope will automatically have the
         * context snapshot applied before execution and cleared afterward.
         * </p>
         *
         * @param contextualizer the context relay (may be null to disable propagation)
         * @return this builder
         */
        public Builder contextualizer(ContextRelay<?> contextualizer) {
            this.contextualizer = contextualizer;
            return this;
        }
        
        /**
         * Sets a scope-level timeout in milliseconds.
         * <p>
         * This is a convenience method equivalent to:
         * </p>
         * <pre>{@code
         * timeout(Duration.ofMillis(millis))
         * }</pre>
         * <p>
         * When the timeout expires, the scope is marked as timed out and all
         * currently tracked forked promises are cancelled. The timeout does
         * <b>not</b> call {@link TaskScope#close()} or {@link TaskScope#reset()}.
         * The {@link TaskScope#completions()} stream remains usable and will simply
         * observe the cancelled tasks.
         * </p>
         * <p>
         * Any subsequent {@link TaskScope#fork(Callable)} or
         * {@link TaskScope#fork(Runnable)} call after the timeout has fired will
         * throw a {@link CompletionException} wrapping a {@link TimeoutException}.
         * </p>
         *
         * @param millis the timeout duration in milliseconds; must not be negative
         * @return this builder
         * @throws IllegalArgumentException if {@code millis} is negative
         * @see #timeout(Duration)
         */
        public Builder timeout(long millis) {
            if (millis < 0) {
                throw new IllegalArgumentException("timeout millis may not be negative: " + millis);
            }
            return timeout(Duration.ofMillis(millis));
        }

        /**
         * Sets a scope-level timeout with the given amount and time unit.
         * <p>
         * This is a convenience method equivalent to:
         * </p>
         * <pre>{@code
         * timeout(Duration.of(amount, timeUnit.toChronoUnit()))
         * }</pre>
         * <p>
         * When the timeout expires, the scope is marked as timed out and all
         * currently tracked forked promises are cancelled. The timeout does
         * <b>not</b> call {@link TaskScope#close()} or {@link TaskScope#reset()}.
         * The {@link TaskScope#completions()} stream remains usable and will simply
         * observe the cancelled tasks.
         * </p>
         * <p>
         * Any subsequent {@link TaskScope#fork(Callable)} or
         * {@link TaskScope#fork(Runnable)} call after the timeout has fired will
         * throw a {@link CompletionException} wrapping a {@link TimeoutException}.
         * </p>
         *
         * @param amount   the timeout amount in the given time unit; must not be negative
         * @param timeUnit the time unit of the timeout amount (must not be null)
         * @return this builder
         * @throws NullPointerException     if {@code timeUnit} is null
         * @throws IllegalArgumentException if {@code amount} is negative
         * @see #timeout(Duration)
         */
        public Builder timeout(long amount, TimeUnit timeUnit) {
            if (amount < 0) {
                throw new IllegalArgumentException("timeout amount may not be negative: " + amount);
            }
            Objects.requireNonNull(timeUnit, "timeUnit may not be null");
            return timeout(Duration.of(amount, timeUnit.toChronoUnit()));
        }
        
        /**
         * Sets a scope-level timeout.
         * <p>
         * When the timeout expires, the scope is marked as timed out and all
         * currently tracked forked promises are cancelled. The timeout does
         * <b>not</b> call {@link TaskScope#close()} or {@link TaskScope#reset()}.
         * The {@link TaskScope#completions()} stream remains usable and will simply
         * observe the cancelled tasks.
         * </p>
         * <p>
         * Any subsequent {@link TaskScope#fork(Callable)} or
         * {@link TaskScope#fork(Runnable)} call after the timeout has fired will
         * throw a {@link CompletionException} wrapping a {@link TimeoutException}.
         * </p>
         * <p>
         * Passing {@code null} clears a previously configured timeout.
         * </p>
         *
         * @param timeout the timeout duration, or null to disable the timeout
         * @return this builder
         * @throws IllegalArgumentException if the timeout is negative
         */
        public Builder timeout(Duration timeout) {
            if (timeout != null && timeout.isNegative()) {
                throw new IllegalArgumentException("timeout may not be negative");
            }
            this.timeout = timeout;
            return this;
        }

        /**
         * Builds and returns a new {@link TaskScope} instance.
         * <p>
         * Resolution order for the executor:
         * </p>
         * <ol>
         *   <li>If an {@link ExecutorService} was set via {@link #executor}, it is used
         *       with the configured ownership flag.</li>
         *   <li>Else if a {@link ThreadFactory} was set via {@link #threadFactory}, a
         *       thread-per-task executor is created from it and owned by the scope.</li>
         *   <li>Otherwise, a virtual-thread-per-task executor is created
         *       ({@link Executors#newVirtualThreadPerTaskExecutor()}, JDK 21+) and
         *       owned by the scope.</li>
         * </ol>
         * <p>
         * If no name was set via {@link #name(String)}, a unique name is auto-generated
         * in the form {@code "scope_N"}.
         * </p>
         *
         * @return the configured task scope
         */
        public TaskScope build() {
            String actualName = (name != null) ? name : nextGeneratedName();

            ExecutorService actualExecutor;
            boolean actualOwnExecutor;

            if (executorService != null) {
                actualExecutor = executorService;
                actualOwnExecutor = ownExecutor;
            } else if (threadFactory != null) {
                actualExecutor = Executors.newThreadPerTaskExecutor(threadFactory);
                actualOwnExecutor = true;
            } else {
                // Default to virtual threads (JDK 21+)
                actualExecutor = Executors.newVirtualThreadPerTaskExecutor();
                actualOwnExecutor = true;
            }

            return new TaskScope(
                actualName,
                actualExecutor,
                actualOwnExecutor,
                contextualizer,
                timeout
            );
        }
    }

    // =========================================================================
    // Forking Tasks
    // =========================================================================

    /**
     * Forks a new {@link Runnable} task within this scope.
     * <p>
     * The task is submitted to the scope's executor and tracked for lifecycle
     * management. If a {@link ContextRelay} was configured, the runnable is
     * automatically wrapped to propagate context variables.
     * </p>
     * <p>
     * If the scope-level timeout has already fired, this method throws a
     * {@link CompletionException} wrapping a {@link TimeoutException}.
     * </p>
     *
     * @param code the runnable to execute
     * @return a {@link Promise}{@code <Void>} representing the forked task
     * @throws IllegalStateException if called from a thread other than the scope owner
     * @throws CompletionException   if the scope-level timeout has already fired
     */
    @SuppressWarnings("unchecked")
    public Promise<Void> fork(Runnable code) {
        checkOwner();
        checkTimeout(); // Fast-path: throw immediately if already timed out

        TrackedRunnable contextualized = new TrackedRunnable(
            (null == contextualizer) ? code : contextualizer.contextual(code)
        );
        
        // Execute and enlist
        Promise<?> result = null;
        try {
            result = completionService.submit(contextualized, null);
        } finally {
            if (result == null) {
                contextualized.release();
            } else {
                result.whenComplete((r,e) -> contextualized.releaseIfNeverStarted());
                allFutures.add(result);
            }
        }

        // Double-check: if timeout fired exactly between our early check and enlistment,
        // the timer thread's iteration might have missed this task. We cancel it here.
        if (timedOut) {
            result.cancel(true);
        }
        
        return (Promise<Void>) result;
    }

    /**
     * Forks a new {@link Callable} task within this scope.
     * <p>
     * The task is submitted to the scope's executor and tracked for lifecycle
     * management. If a {@link ContextRelay} was configured, the callable is
     * automatically wrapped to propagate context variables.
     * </p>
     * <p>
     * If the scope-level timeout has already fired, this method throws a
     * {@link CompletionException} wrapping a {@link TimeoutException}.
     * </p>
     *
     * @param <T>  the result type of the callable
     * @param code the callable to execute
     * @return a {@link Promise}{@code <T>} representing the forked task
     * @throws IllegalStateException if called from a thread other than the scope owner
     * @throws CompletionException   if the scope-level timeout has already fired
     */
    @SuppressWarnings("unchecked")
    public <T> Promise<T> fork(Callable<T> code) {
        checkOwner();
        checkTimeout(); // Fast-path: throw immediately if already timed out

        TrackedCallable<T> contextualized = new TrackedCallable<>(
            (null == contextualizer) ? code : contextualizer.contextual(code)
        );
        
        // Execute and enlist
        Promise<?> result = null;
        try {
            result = completionService.submit((Callable<Object>) contextualized);
        } finally {
            if (null == result) {
                contextualized.release();
            } else {
                result.whenComplete((r,e) -> contextualized.releaseIfNeverStarted());
                allFutures.add(result);
            }
        }

        // Double-check: catch the race window where timer fired but missed this task
        if (timedOut) {
            result.cancel(true);
        }
        
        return (Promise<T>) result;
    }

    // =========================================================================
    // Consuming Completions
    // =========================================================================

    /**
     * Returns a <b>lazy</b> {@link Stream} of {@link Promise} objects, yielding tasks
     * exactly as they complete (in completion order, not fork order).
     * <p>
     * The stream yields every forked task that has not yet been consumed, regardless
     * of its outcome: successful, failed, or cancelled tasks all appear. Use
     * {@code Stream.filter(Promise.State.SUCCESS)} to skip failures and cancellations,
     * or {@code Promise.State.FAILED} to inspect errors.
     * </p>
     * <p>
     * Because {@link Promise.State} constants implement {@link java.util.function.Predicate},
     * they can be used directly in {@code Stream.filter()} for highly expressive
     * combinator logic:
     * </p>
     * <pre>{@code
     * // Emulates Promises.any: first successful result wins
     * Optional<Object> result = scope.completions()
     *     .filter(Promise.State.SUCCESS)
     *     .map(Promise::join)
     *     .findFirst();
     *
     * // Emulates Promises.atLeast(N): collect N successes, tolerate failures
     * List<Object> quorum = scope.completions()
     *     .filter(Promise.State.SUCCESS)
     *     .map(Promise::join)
     *     .limit(5)
     *     .toList();
     *
     * // Emulates Promises.all: fail-fast on first error
     * List<Object> all = scope.completions()
     *     .map(Promise::join)  // throws CompletionException on first failure
     *     .toList();
     * }</pre>
     * <p>
     * Short-circuiting operations ({@code limit}, {@code findFirst}, {@code takeWhile})
     * stop consuming the stream early. When the enclosing {@code try-with-resources}
     * block exits, {@link #close()} cancels all remaining uncompleted tasks and waits
     * for them to finish.
     * </p>
     * <p>
     * <b>Global batch timeout pattern:</b> Fork a "sleep" task first, then use
     * {@code takeWhile} to stop when it completes:
     * </p>
     * <pre>{@code
     * Promise<Object> timeout = scope.fork(() -> {
     *     Thread.sleep(Duration.ofSeconds(5));
     *     return "TIMEOUT";
     * });
     *
     * for (int i = 0; i < 100; i++) {
     *     scope.fork(() -> doWork(i));
     * }
     *
     * List<Object> results = scope.completions()
     *     .takeWhile(p -> p != timeout)  // stops when timeout task completes
     *     .filter(Promise.State.SUCCESS)
     *     .map(Promise::join)
     *     .toList();
     * }</pre>
     * <p>
     * <b>Stale completions:</b> When {@link #reset(Duration)} or
     * {@link #close(Duration)} expires before all tasks finish, those stragglers may
     * enqueue their results after the scope has already been reset for a new batch.
     * Such stale completions are silently discarded by this method and never appear
     * in the returned stream, so they cannot leak into later batches.
     * </p>
     *
     * @return a lazy stream of completed promises
     * @throws IllegalStateException if the stream is consumed from a thread other
     *                               than the scope owner (thrown by the iterator's
     *                               {@code next()} method)
     * @see #take()
     * @see #takeValue()
     */
    public Stream<Promise<Object>> completions() {
        Iterator<Promise<Object>> iterator = new Iterator<Promise<Object>>() {
            @Override
            public Promise<Object> next() {
                try {
                    checkOwner();
                    Promise<Object> result;
                    do {
                        if (allFutures.isEmpty()) {
                            throw new ConcurrentModificationException();
                        }
                        result = completionService.take(); 
                    } while (!allFutures.remove(result));
                    
                    return result;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(ex);
                }
            }

            @Override
            public boolean hasNext() {
                // Don't check owner here — non-destructive operation
                return !allFutures.isEmpty();
            }
        };
        return StreamSupport.stream(
            Spliterators.spliteratorUnknownSize(iterator, Spliterator.DISTINCT & Spliterator.NONNULL),
            false
        );
    }

    // =========================================================================
    // Lifecycle Management
    // =========================================================================

    /**
     * Cancels all forked tasks, waits <b>indefinitely</b> for the running ones to
     * finish, clears the internal tracking set, and drains the completion queue,
     * resetting the scope to its initial state.
     * <p>
     * This allows the scope to be reused for multiple independent batches of work
     * within the same thread:
     * </p>
     * <pre>{@code
     * try (TaskScope scope = TaskScope.builder().build()) {
     *     // Batch 1
     *     scope.fork(() -> processBatch1());
     *     scope.completions().map(Promise::join).toList();
     *
     *     scope.reset();  // Reset for the next batch
     *
     *     // Batch 2
     *     scope.fork(() -> processBatch2());
     *     scope.completions().map(Promise::join).toList();
     * }
     * }</pre>
     * <p>
     * This is equivalent to {@link #reset(Duration) reset(null)}. Use
     * {@link #reset(Duration)} to bound the wait when forked code may block in
     * non-interruptible operations.
     * </p>
     *
     * @throws IllegalStateException if called from a thread other than the scope owner
     * @see #reset(Duration)
     */
    public void reset() {
        reset(null);
    }

    /**
     * Cancels all forked tasks, waits for the running ones to finish for at most
     * {@code awaitTermination}, clears the internal tracking set, and drains the
     * completion queue, resetting the scope to its initial state.
     * <p>
     * Tasks cancelled <b>before</b> they started are released immediately by their
     * completion hook and are never waited for. Tasks that are already running are
     * interrupted via {@link Promise#cancel(boolean)} and are given
     * {@code awaitTermination} to leave the user code. The wait ignores interrupts
     * of the owner thread and restores its interrupted status on return.
     * </p>
     * <p>
     * Semantics of the argument:
     * </p>
     * <ul>
     *   <li>{@code null} — wait indefinitely, identical to {@link #reset()}.</li>
     *   <li>{@link Duration#ZERO} — do not wait at all.</li>
     *   <li>a positive duration — wait up to that duration.</li>
     * </ul>
     * <p>
     * <p>
     * This method <b>never throws</b> when the wait expires: stragglers remain
     * cancelled but may still be running, and such a task may enqueue its result
     * after the completion queue has been drained. The returned value reports
     * whether every execution had finished when the wait ended:
     * </p>
     * <pre>{@code
     * if (!scope.reset(Duration.ofSeconds(5))) {
     *     // Some tasks are still unwinding -- do not reuse the scope blindly
     * }
     * }</pre>
     * <p>
     * Like {@link #reset()}, this method does not restart or clear an already
     * configured scope-level timeout.
     * </p>
     *
     * @param awaitTermination the maximum time to wait for running tasks, or null to wait indefinitely
     * @return {@code true} if all executions finished, {@code false} if the wait expired 
     * @throws IllegalStateException    if called from a thread other than the scope owner
     * @throws IllegalArgumentException if {@code awaitTermination} is negative
     * @see #reset()
     * @see #isIdle()
     */
    public boolean reset(Duration awaitTermination) {
        if (null != awaitTermination && awaitTermination.isNegative()) {
            throw new IllegalArgumentException("awaitTermination may not be negative");
        }
        checkOwner();
        // Cancel all forks first
        allFutures.forEach(f -> f.cancel(true));
        // Remove enlisted futures
        allFutures.clear();
        // Await all threads finished
        boolean finished = awaitIdle(awaitTermination); 
        // Drain the completion queue
        while (completionService.poll() != null) {
            // discard
        }
        return finished;
    }

    /**
     * Closes this scope: cancels all remaining forked tasks via {@link #reset()},
     * waits <b>indefinitely</b> for the running ones to finish, cancels the
     * scope-level timeout if it has not fired yet, and shuts down the executor
     * <b>only if this scope owns it</b>.
     * <p>
     * Ownership is determined at construction time:
     * </p>
     * <ul>
     *   <li>Executors created from a {@link ThreadFactory} or the default
     *       virtual-thread executor are <b>owned</b> and will be shut down.</li>
     *   <li>Externally provided executors are <b>not owned</b> by default and
     *       will <b>not</b> be shut down, unless explicitly marked as owned
     *       via {@link Builder#executor(ExecutorService, boolean)}.</li>
     *   <li>Child scopes created via {@link #toBuilder()} never own the inherited
     *       executor, so closing a child never affects the parent's executor.</li>
     * </ul>
     * <p>
     * This is equivalent to {@link #close(Duration) close(null)} and is the method
     * invoked by {@code try}-with-resources. Call {@link #close(Duration)}
     * explicitly to bound the wait.
     * </p>
     *
     * @see #close(Duration)
     */
    @Override
    public void close() {
        close(null);
    }

    /**
     * Closes this scope: cancels the scope-level timeout if it has not fired yet,
     * cancels all remaining forked tasks via {@link #reset(Duration)} and waits at
     * most {@code awaitTermination} for the running ones to finish, then shuts down
     * the executor <b>only if this scope owns it</b>.
     * <p>
     * Ownership rules are identical to {@link #close()}.
     * </p>
     * <p>
     * Semantics of the argument:
     * </p>
     * <ul>
     *   <li>{@code null} — wait indefinitely, identical to {@link #close()}.</li>
     *   <li>{@link Duration#ZERO} — do not wait at all.</li>
     *   <li>a positive duration — wait up to that duration.</li>
     * </ul>
     * <p>
     * This method <b>never throws</b> when the wait expires, so it is safe to call
     * from a {@code finally} block without masking the outcome of the guarded code.
     * The returned value reports the state <b>at the moment the wait ended</b>: an
     * owned executor is still shut down via {@link ExecutorService#shutdownNow()},
     * which interrupts the stragglers once more, so {@link #isIdle()} may already
     * return {@code true} afterwards even when this method reported {@code false}.
     * </p>
     * <p>
     * Note that {@code try}-with-resources always invokes the no-argument
     * {@link #close()}; this overload must be called explicitly.
     * </p>
     *
     * @param awaitTermination the maximum time to wait for running tasks, or null to wait indefinitely
     * @return {@code true} if all executions finished, {@code false} if the wait expired;
     *         always {@code true} when {@code awaitTermination} is null
     * @throws IllegalStateException    if called from a thread other than the scope owner
     * @throws IllegalArgumentException if {@code awaitTermination} is negative
     * @see #close()
     * @see #reset(Duration)
     * @see #isIdle()
     */
    public boolean close(Duration awaitTermination) {
        if (null != awaitTermination && awaitTermination.isNegative()) {
            throw new IllegalArgumentException("awaitTermination may not be negative");
        }
        checkOwner();
        if (timeoutPromise != null) {
            timeoutPromise.cancel(true);
        }

        boolean finished = reset(awaitTermination);

        if (ownExecutor && null != executorService) {
            executorService.shutdownNow();
        }
        return finished;
    }
    
    /**
     * Returns the configured scope-level timeout, or {@code null} if no timeout
     * was configured.
     *
     * @return the configured timeout duration, or null
     */
    public Duration timeout() {
        return timeout;
    }

    /**
     * Returns {@code true} if the scope-level timeout has fired.
     *
     * @return {@code true} if the scope has timed out
     */
    public boolean isTimedOut() {
        return timedOut;
    }

    /**
     * Returns {@code true} if no forked execution is pending or running, i.e. every
     * task submitted to this scope has either finished executing or was released
     * because it never started.
     * <p>
     * A {@code false} result means some execution is still pending or running - typically because a 
     * bounded {@link #reset(Duration)} / {@link #close(Duration)} expired, or because new tasks were forked since.
     * </p>
     *
     * @return {@code true} if the scope has no live executions
     * @see #reset(Duration)
     * @see #close(Duration)
     */
    public boolean isIdle() {
        lock.lock();
        try {
            return 0 == live;
        } finally {
            lock.unlock();
        }
    }
    
    /**
     * Returns the {@link ContextRelay} configured for this scope, or {@code null}
     * if no context propagation is configured.
     *
     * @return the context relay, or null
     */
    public ContextRelay<?> contextualizer() {
        return contextualizer;
    }

    /**
     * Returns the human-readable name of this scope.
     *
     * @return the scope name
     */
    @Override
    public String toString() {
        return name;
    }

    // =========================================================================
    // Blocking Take Methods
    // =========================================================================

    /**
     * Blocks until the next forked task completes and returns its {@link Promise}.
     * <p>
     * Returns {@code null} if all forked tasks have already been consumed
     * (i.e., the completion queue is exhausted). This is consistent with the
     * library-wide idiom where {@code null} signifies "no more elements".
     * </p>
     *
     * @return the next completed promise, or {@code null} if the queue is exhausted
     * @throws InterruptedException if the current thread is interrupted while waiting
     * @throws IllegalStateException if called from a thread other than the scope owner
     */
    public Promise<Object> take() throws InterruptedException {
        return take(ANY);
    }

    /**
     * Blocks until the next forked task matching the given filter completes.
     *
     * @param filter a predicate to test each completed promise
     * @return the next matching completed promise, or {@code null} if the queue is exhausted
     * @throws InterruptedException if the current thread is interrupted while waiting
     * @throws IllegalStateException if called from a thread other than the scope owner
     */
    public Promise<Object> take(Predicate<Promise<?>> filter) throws InterruptedException {
        checkOwner();
        while (!allFutures.isEmpty()) {
            Promise<Object> result = completionService.take();
            if (!allFutures.remove(result)) {
                continue; // Stale completion from a previous batch
            }
            if (filter.test(result)) {
                return result;
            }
        }
        return null;
    }

    /**
     * Blocks until the next forked task completes and returns its result value
     * wrapped in an {@link Optional}.
     * <p>
     * Returns {@code null} when there are no more unconsumed forked tasks -- either
     * nothing was forked, or every completion has already been consumed. This is
     * consistent with the library-wide idiom where {@code null} signifies
     * "no more elements". Otherwise returns {@link Optional#empty()} when the task's
     * result is {@code null}, or an {@link Optional} holding that result.
     * </p>
     * <p>
     * Equivalent to {@code takeValue(p -> true)}: the first completed task wins
     * regardless of its outcome. The value is obtained via {@link Promise#join()},
     * so a failed task throws {@link CompletionException} and a cancelled one throws
     * {@link java.util.concurrent.CancellationException}. Use
     * {@link #takeValue(Predicate)} with {@link Promise.State#SUCCESS} to skip
     * failed and cancelled tasks instead.
     * </p>
     *
     * @return an {@link Optional} with the result, or {@code null} if there are no more unconsumed tasks
     * @throws CompletionException   if the completed task failed
     * @throws java.util.concurrent.CancellationException if the completed task was cancelled
     * @throws InterruptedException  if the current thread is interrupted while waiting
     * @throws IllegalStateException if called from a thread other than the scope owner
     * @see #takeValue(Predicate)
     */
    public Optional<Object> takeValue() throws InterruptedException {
        return takeValue(ANY);
    }

    /**
     * Blocks until the next forked task matching the given filter completes and
     * returns its result value wrapped in an {@link Optional}.
     * <p>
     * Returns {@link Optional#empty()} when the matching task's result is
     * {@code null}, or an {@link Optional} holding that result. Returns {@code null}
     * when all forked tasks have been consumed without a match, including the case
     * where nothing was forked.
     * </p>
     * <p>
     * Completions that do not match the filter are <b>consumed and discarded</b>:
     * they are removed from the scope and will not be observed by subsequent calls
     * to this method, {@link #take(Predicate)} or {@link #completions()}. Stale
     * completions left over from a batch abandoned by {@link #reset(Duration)} are
     * discarded as well and never matched.
     * </p>
     * <p>
     * The value is obtained via {@link Promise#join()}, so a failed task throws
     * {@link CompletionException} and a cancelled one throws
     * {@link java.util.concurrent.CancellationException}. Pass
     * {@link Promise.State#SUCCESS} as the filter to skip both.
     * </p>
     *
     * @param filter a predicate to test each completed promise; must not be null
     * @return an {@link Optional} with the result of the next matching task, or {@code null} if there are no more unconsumed tasks
     * @throws CompletionException   if the matching task failed
     * @throws java.util.concurrent.CancellationException if the matching task was cancelled
     * @throws InterruptedException  if the current thread is interrupted while waiting
     * @throws IllegalStateException if called from a thread other than the scope owner
     * @see #take(Predicate)
     * @see Promise.State
     */
    public Optional<Object> takeValue(Predicate<Promise<?>> filter) throws InterruptedException {
        checkOwner();
        while (!allFutures.isEmpty()) {
            Promise<Object> result = completionService.take();
            if (!allFutures.remove(result)) {
                continue;
            }
            if (filter.test(result)) {
                return Optional.ofNullable(result.join());
            }
        }
        return null;
    }

    // =========================================================================
    // Internals
    // =========================================================================
    /**
     * Checks whether the scope-level timeout has fired and throws the standard
     * timeout exception if so.
     *
     * @throws CompletionException if the scope-level timeout has already fired
     */
    private void checkTimeout() {
        if (timedOut) {
            throw new CompletionException(
                new TimeoutException(
                    "Task scope '" + name + "' timed out" +
                    (timeout != null ? " after " + timeout : "")
                )
            );
        }
    }

    /**
     * Handles timeout expiration.
     * <p>
     * This method intentionally does <b>not</b> call {@link #close()} or
     * {@link #reset()}. It only marks the scope as timed out and cancels the
     * promises currently tracked by the scope.
     * </p>
     * <p>
     * The {@link #completions()} stream remains usable: cancelled tasks will be
     * observed as cancelled promises.
     * </p>
     */
    private void handleTimeout() {
        if (timedOut) {
            return;
        }
        timedOut = true;
        
        // Iterate over the concurrent set. Any task added concurrently by the owner 
        // thread will either be seen by this iterator, or the owner thread will see 
        // timedOut == true in its double-check and cancel the task itself.
        for (Promise<?> promise : allFutures) {
            try {
                promise.cancel(true);
            } catch (RuntimeException | Error ignored) {
                // Continue cancelling the remaining tasks even if one cancellation
                // unexpectedly fails.
            }
        }
    }

    /**
     * Generates the next unique scope name in the form {@code "scope_N"}.
     *
     * @return a unique scope name
     */
    static String nextGeneratedName() {
        return "scope_" + SCOPE_ID.getAndIncrement();
    }

    /**
     * Verifies that the calling thread is the thread that created this scope.
     *
     * @throws IllegalStateException if called from a different thread
     */
    private void checkOwner() {
        if (owner != Thread.currentThread()) {
            throw new IllegalStateException("Scope must be accessed from the single thread");
        }
    }
    
    /**
     * Waits until every forked execution has finished, for at most
     * {@code awaitTermination}.
     * <p>
     * A {@code null} duration waits indefinitely; {@link Duration#ZERO} performs no
     * waiting at all. Interrupts of the calling (owner) thread are ignored while
     * waiting and its interrupted status is restored on return, so that structural
     * cleanup cannot be aborted half-way. The deadline is computed once, hence
     * neither interrupts nor spurious wakeups extend the wait.
     * </p>
     *
     * @param awaitTermination the maximum time to wait, or null to wait indefinitely
     * @return {@code true} if all executions finished, {@code false} if the wait expired
     */
    private boolean awaitIdle(Duration awaitTermination) {
        if (null != awaitTermination && awaitTermination.isZero()) {
            return isIdle();
        }
        boolean interrupted = false;
        boolean terminated = true;
        long deadline = null == awaitTermination ? 0L : System.nanoTime() + awaitTermination.toNanos();
        lock.lock();
        try {
            while (live > 0) {
                try { 
                    if (null == awaitTermination) {
                        idle.await();
                    } else {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0L) {
                            terminated = false;
                            break;
                        }
                        idle.awaitNanos(remaining);
                    }
                } catch (InterruptedException e) { 
                    interrupted = true; 
                }
            }
        } finally { 
            lock.unlock(); 
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return terminated;
    }

    /** A predicate that matches any promise. Used as the default filter for take methods. */
    private static final Predicate<Promise<?>> ANY = p -> true;
    
    abstract class AbstractTracked {
        private static final int PENDING = 0;
        private static final int RUNNING = 1;
        private static final int RELEASED = 2;
        
        private final AtomicInteger state = new AtomicInteger(PENDING);
        
        void acquire() {
            lock.lock();
            try { 
                live++; 
            } finally { 
                lock.unlock(); 
            }
        }
        
        /** Claims the right to execute; false if the scope released this task first. */
        boolean start() {
            return state.compareAndSet(PENDING, RUNNING);
        }
        
        /** Releases unconditionally: after execution, or when submission failed. */
        void release() {
            if (RELEASED != state.getAndSet(RELEASED)) {
                decrement();
            }
        }
        
        /** Releases only a task that never started; a running one is left to finish. */
        void releaseIfNeverStarted() {
            if (state.compareAndSet(PENDING, RELEASED)) {
                decrement();
            }
        }
        
        private void decrement() {
            lock.lock();
            try { 
                if (--live == 0) idle.signalAll(); 
            } finally { 
                lock.unlock(); 
            }
        }
    }
    
    final class TrackedRunnable extends AbstractTracked implements Runnable {
        private final Runnable delegate;
        
        TrackedRunnable(Runnable delegate) { 
            this.delegate = delegate;
            acquire(); // Must be last: delegate has to be visible before enlistment
        }
        
        @Override public void run() {
            if (!start()) {
                return; // Released by reset() -- user code must not start
            }
            try {
                delegate.run();
            } finally {
                release();
            }
        }
    }
    
    final class TrackedCallable<V> extends AbstractTracked implements Callable<V> {
        private final Callable<V> delegate;
        
        TrackedCallable(Callable<V> delegate) { 
            this.delegate = delegate;
            acquire(); // Must be last: delegate has to be visible before enlistment
        }
        
        @Override public V call() throws Exception {
            if (!start()) {
                return null; // Released by reset(); the promise is already cancelled
            }
            try {
                return delegate.call();
            } finally {
                release();
            }
        }
    }

}