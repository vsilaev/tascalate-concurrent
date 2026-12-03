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
package net.tascalate.concurrent.locks;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

import net.tascalate.concurrent.Promise;

/**
 * Fixed-window, invocation-based rate limiter built on {@link AsyncSemaphoreBase}.
 * <p>
 * At most {@code limit} acquisitions may occur within any fixed time window.
 * Capacity is restored by a scheduled window reset, not by token release —
 * releasing a token is a no-op.
 * </p>
 *
 * <h2>Monotonic time</h2>
 * <p>
 * Window boundaries and scheduling are computed using a monotonic time source
 * ({@link System#nanoTime()}). This makes the limiter immune to wall-clock
 * adjustments such as NTP corrections, manual clock changes, or VM suspend/resume.
 * </p>
 * <p>
 * The injected {@link Clock} is used only to provide a stable human-readable
 * {@link Instant} projection for {@link AsyncRateLimiter.Token#deadline()}.
 * It is <b>not</b> used for window arithmetic.
 * </p>
 *
 * <h2>Lazy start</h2>
 * <p>
 * The first window is started lazily on the first acquisition attempt, not at
 * construction time. This is important for shared {@code static final} rate
 * limiters, where the instance may be created long before it is actually used.
 * Initialization is lock-free: a three-state CAS on the {@code started} field
 * ensures exactly one thread performs the setup while others spin briefly.
 * </p>
 *
 * <h2>Relationship to {@link CompletionWindowRateLimiter}</h2>
 * <p>
 * This class handles the <em>invocation-based</em> mode: the window resets on
 * schedule regardless of whether tokens have been released. For the
 * <em>completion-based</em> mode (where the next window is delayed until all
 * outstanding tokens are released), see {@link CompletionWindowRateLimiter},
 * which is a standalone implementation that does not extend
 * {@link AsyncSemaphoreBase}.
 * </p>
 *
 * @see AsyncRateLimiter#onAcquire(int, Duration)
 */
class InvocationWindowRateLimiter
        extends AsyncSemaphoreBase<AsyncRateLimiter.Token>
        implements AsyncRateLimiter {

    // =========================================================================
    // Static Fields (Updaters)
    // =========================================================================

    /**
     * CAS-based updater for the lazy-start state field {@link #started}.
     * States: 0 = not started, 1 = initializing, 2 = started.
     */
    private static final AtomicIntegerFieldUpdater<InvocationWindowRateLimiter> STARTED =
        AtomicIntegerFieldUpdater.newUpdater(InvocationWindowRateLimiter.class, "started");

    /** CAS-based updater for the {@link #windowId} field. */
    private static final AtomicLongFieldUpdater<InvocationWindowRateLimiter> WINDOW_ID =
        AtomicLongFieldUpdater.newUpdater(InvocationWindowRateLimiter.class, "windowId");

    // =========================================================================
    // Instance Fields
    // =========================================================================

    /**
     * Retained for diagnostic purposes and for projecting monotonic deadlines
     * to {@link Instant} values. Not used for window scheduling.
     */
    private final Clock clock;

    private final Duration window;
    private final long windowNanos;
    private final ScheduledExecutorService scheduler;

    /**
     * Lazy-start state: 0 = not started, 1 = initializing, 2 = started.
     * Accessed exclusively via {@link #STARTED}.
     */
    @SuppressWarnings("unused")
    private volatile int started;

    /**
     * Monotonically increasing window identifier.
     * Accessed via {@link #WINDOW_ID} for mutations; direct volatile reads
     * are safe for observation.
     */
    @SuppressWarnings("unused")
    private volatile long windowId;

    /**
     * Wall-clock anchor captured when the limiter was first used.
     * Used only to project monotonic deadlines to Instant values.
     */
    private volatile Instant baseInstant;

    /**
     * Monotonic anchor captured when the limiter was first used.
     */
    private volatile long baseNanos;

    /**
     * Monotonic nanoTime boundary of the next window.
     */
    private volatile long nextWindowAtNanos;

    private volatile ScheduledFuture<?> resetTask;
    private volatile boolean closed;

    // =========================================================================
    // Constructor
    // =========================================================================

    /**
     * Creates a fixed-window, invocation-based rate limiter.
     *
     * @param limit     maximum number of invocations per window; must be positive
     * @param window    window duration; must be positive
     * @param clock     clock used for projecting deadlines to {@link Instant}
     * @param scheduler scheduler used to trigger window resets
     */
    InvocationWindowRateLimiter(int limit,
                                Duration window,
                                Clock clock,
                                ScheduledExecutorService scheduler) {
        super(limit, true); // fair: queued waiters should be served first

        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        if (window == null || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("window must be positive");
        }
        Objects.requireNonNull(clock, "clock may not be null");
        Objects.requireNonNull(scheduler, "scheduler may not be null");

        long nanos;
        try {
            nanos = window.toNanos();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException(
                "window is too large to be represented in nanoseconds", ex
            );
        }
        if (nanos <= 0) {
            throw new IllegalArgumentException("window must be positive");
        }

        this.window = window;
        this.windowNanos = nanos;
        this.clock = clock;
        this.scheduler = scheduler;
    }

    // =========================================================================
    // AsyncLock / AutoCloseable API
    // =========================================================================

    @Override
    public final Promise<AsyncRateLimiter.Token> acquire() {
        ensureOpen();
        ensureWindowStarted();
        return super.acquire(1L);
    }

    @Override
    public final AsyncRateLimiter.Token tryAcquire() {
        ensureOpen();
        ensureWindowStarted();
        return tryAcquireInternal(1L) ? createRateLimitToken() : null;
    }

    @Override
    public void close() {
        closed = true;
        ScheduledFuture<?> task = resetTask;
        if (task != null) {
            task.cancel(false);
        }
    }

    // =========================================================================
    // AsyncSemaphoreBase hooks
    // =========================================================================

    @Override
    protected final AsyncRateLimiter.Token createPromisePayload(long permits) {
        return createRateLimitToken();
    }

    @Override
    protected final AbstractSemaphorePromise createPromise(long permits) {
        return new WindowPromise();
    }

    // =========================================================================
    // Token creation
    // =========================================================================

    private RateLimitToken createRateLimitToken() {
        long deadlineNanos = nextWindowAtNanos;
        return new RateLimitToken(
            windowId,
            deadlineNanos,
            toInstant(deadlineNanos)
        );
    }

    // =========================================================================
    // Lazy start, lock-free
    // =========================================================================

    /**
     * Starts the first window lazily, on the first acquisition attempt.
     * <p>
     * Uses a lock-free three-state CAS on the {@link #started} field:
     * </p>
     * <ul>
     *   <li>{@code 0} — not started</li>
     *   <li>{@code 1} — initializing (exactly one thread is setting up)</li>
     *   <li>{@code 2} — started (all fields are published)</li>
     * </ul>
     * <p>
     * The winning thread initializes all fields and then performs a volatile
     * write ({@code STARTED.set(this, 2)}) that publishes them to all
     * subsequent readers. Losing threads spin briefly until they observe
     * state {@code 2}. This one-time spin is negligible.
     * </p>
     */
    private void ensureWindowStarted() {
        if (started == 2) {
            return; // fast path: already started
        }
        if (STARTED.compareAndSet(this, 0, 1)) {
            // This thread won the initialization race.
            long nowNanos = System.nanoTime();
            baseInstant = clock.instant();
            baseNanos = nowNanos;
            nextWindowAtNanos = nowNanos + windowNanos;
            
            // Volatile write: publishes all preceding writes (baseInstant,
            // baseNanos, nextWindowAtNanos) to any thread that subsequently
            // reads started == 2.
            STARTED.set(this, 2);
            scheduleNextWindowReset();
        } else {
            // Another thread is initializing. Spin until it finishes.
            // This happens at most once per limiter lifetime and lasts
            // only a few nanoseconds.
            while (started < 2) {
                Thread.yield();
            }
        }
    }

    // =========================================================================
    // Window scheduling, monotonic
    // =========================================================================

    private void scheduleNextWindowReset() {
        if (closed || started < 2) {
            return;
        }
        long now = System.nanoTime();
        long delayNanos = nextWindowAtNanos - now;
        if (delayNanos <= 0) {
            onWindowEnd();
            return;
        }
        resetTask = scheduler.schedule(
            this::onWindowEnd,
            delayNanos,
            TimeUnit.NANOSECONDS
        );
    }

    /**
     * Handles a window boundary.
     * <p>
     * Advances the window identifier, restores full capacity, wakes queued
     * waiters, and schedules the next window reset. If the scheduler fired
     * too early (e.g., due to scheduler jitter), simply reschedules.
     * </p>
     */
    private void onWindowEnd() {
        if (closed || started < 2) {
            return;
        }
        long now = System.nanoTime();

        // If the scheduler fired too early, simply reschedule.
        if (now - nextWindowAtNanos < 0) {
            scheduleNextWindowReset();
            return;
        }

        // Catch up if the scheduler was delayed.
        while (now - nextWindowAtNanos >= 0) {
            nextWindowAtNanos += windowNanos;
            WINDOW_ID.incrementAndGet(this);
        }

        // Restore full capacity and wake queued waiters.
        resetPermitsToFullAndWake();
        scheduleNextWindowReset();
    }

    /**
     * Projects a monotonic nanoTime deadline to an approximate wall-clock
     * {@link Instant}, using the clock anchor captured when the limiter was
     * first used.
     * <p>
     * This value is useful for logging and diagnostics. It should not be used
     * for remaining-time arithmetic; use {@link RateLimitToken#deadlineNanos()}
     * together with {@link System#nanoTime()} instead.
     * </p>
     *
     * @param deadlineNanos monotonic deadline
     * @return approximate wall-clock instant for the deadline
     */
    private Instant toInstant(long deadlineNanos) {
        Instant anchor = baseInstant;
        long anchorNanos = baseNanos;
        if (anchor == null) {
            // Should not normally happen because tokens are created after start.
            return Instant.EPOCH;
        }
        return anchor.plusNanos(deadlineNanos - anchorNanos);
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Rate limiter is closed");
        }
    }

    // =========================================================================
    // Diagnostics
    // =========================================================================

    /**
     * Returns the configured window duration.
     *
     * @return the fixed window duration
     */
    public final Duration window() {
        return window;
    }

    /**
     * Returns the current window identifier.
     *
     * @return the current window id
     */
    public final long currentWindowId() {
        return windowId;
    }

    // =========================================================================
    // Nested Classes
    // =========================================================================

    /**
     * Waiter promise for a rate-limited acquisition.
     * <p>
     * The token is created when the waiter is actually granted, not when it is
     * enqueued, so the token carries the correct window id and deadline.
     * </p>
     */
    private final class WindowPromise extends AbstractSemaphorePromise {
        @Override
        long permits() {
            return 1L;
        }

        @Override
        boolean acquire() {
            return success(createRateLimitToken());
        }
    }

    /**
     * Default rate-limiter token.
     * <p>
     * The monotonic deadline ({@link #deadlineNanos()}) is the authoritative
     * value for timeout calculations. The {@link #deadline()} instant is a
     * diagnostic projection only.
     * </p>
     * <p>
     * Release is a no-op: capacity is restored at window boundaries, not by
     * token release.
     * </p>
     */
    private static final class RateLimitToken implements AsyncRateLimiter.Token {

        private final long windowId;
        private final long deadlineNanos;
        private final Instant deadline;

        RateLimitToken(long windowId,
                       long deadlineNanos,
                       Instant deadline) {
            this.windowId = windowId;
            this.deadlineNanos = deadlineNanos;
            this.deadline = deadline;
        }

        @Override
        public long windowId() {
            return windowId;
        }

        /**
         * {@inheritDoc}
         * <p>
         * This instant is a projection anchored to the clock value captured at
         * limiter start. It is intended for diagnostics and logging. For
         * remaining-time calculations use {@link #deadlineNanos()} together
         * with {@link System#nanoTime()}.
         * </p>
         */
        @Override
        public Instant deadline() {
            return deadline;
        }

        /**
         * Returns the monotonic deadline of this token, suitable for comparison
         * with {@link System#nanoTime()}.
         *
         * @return monotonic deadline in nanoseconds
         */
        @Override
        public long deadlineNanos() {
            return deadlineNanos;
        }

        /**
         * No-op. For invocation-based rate limiting, capacity is restored at
         * window boundaries, not by token release.
         */
        @Override
        public void release() {
            // Intentionally empty.
        }
    }
}