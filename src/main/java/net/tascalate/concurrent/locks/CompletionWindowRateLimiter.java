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
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.function.Consumer;

import net.tascalate.concurrent.CompletableFutureWrapper;
import net.tascalate.concurrent.Promise;
import net.tascalate.concurrent.Promises;

/**
 * The implementation of the completion-based fixed-window rate limiter.
 * <p>
 * This limiter allows at most {@code limit} acquisitions per fixed window and
 * delays transition to the next window until all tokens granted in the current
 * window have been released.
 * </p>
 *
 * <h2>Design</h2>
 * <p>
 * All state is represented by a single
 * immutable {@link WindowState} value updated via CAS:
 * </p>
 * <pre>
 * WindowState = (windowId, deadlineNanos, remaining, inFlight, overdue)
 * </pre>
 *
 * <h2>Waiter fulfillment</h2>
 * <p>
 * Waiter fulfillment is serialized by a lightweight {@code FULFILLING} flag.
 * Each waiter can be claimed exactly once before completion, preventing races
 * between cancellation and fulfillment without using the per-node locking
 * machinery of {@link AsyncSemaphoreBase#nextWaiters()}.
 * </p>
 *
 * @see AsyncRateLimiter#onLease(int, Duration)
 */
final class CompletionWindowRateLimiter implements AsyncRateLimiter {

    // =========================================================================
    // Updaters
    // =========================================================================

    private static final AtomicReferenceFieldUpdater<CompletionWindowRateLimiter, WindowState> STATE =
        AtomicReferenceFieldUpdater.newUpdater(
            CompletionWindowRateLimiter.class,
            WindowState.class,
            "state"
        );

    private static final AtomicIntegerFieldUpdater<CompletionWindowRateLimiter> STARTED_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(CompletionWindowRateLimiter.class, "started");

    private static final AtomicIntegerFieldUpdater<CompletionWindowRateLimiter> FULFILLING_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(CompletionWindowRateLimiter.class, "fulfilling");

    private static final AtomicIntegerFieldUpdater<WaiterPromise> WAITER_CLAIMED_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(WaiterPromise.class, "claimed");

    private static final AtomicIntegerFieldUpdater<TokenImpl> TOKEN_RELEASED =
        AtomicIntegerFieldUpdater.newUpdater(TokenImpl.class, "released");

    // =========================================================================
    // Constants
    // =========================================================================

    private static final int NOT_STARTED = 0;
    private static final int STARTING = 1;
    private static final int STARTED = 2;

    private static final int FULFILLING_IDLE = 0;
    private static final int FULFILLING_ACTIVE = 1;

    private static final int WAITER_PENDING = 0;
    private static final int WAITER_CLAIMED = 1;
    private static final int WAITER_CANCELLED = 2;

    // =========================================================================
    // Configuration
    // =========================================================================

    private final int limit;
    private final long windowNanos;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;

    // =========================================================================
    // Mutable state
    // =========================================================================

    private volatile WindowState state;

    @SuppressWarnings("unused")
    private volatile int started;

    @SuppressWarnings("unused")
    private volatile int fulfilling;

    private volatile Instant baseInstant;
    private volatile long baseNanos;

    private final Queue<WaiterPromise> waiters = new ConcurrentLinkedQueue<>();

    private volatile ScheduledFuture<?> resetTask;
    private volatile boolean closed;

    // =========================================================================
    // Constructor
    // =========================================================================

    CompletionWindowRateLimiter(int limit,
                                Duration window,
                                Clock clock,
                                ScheduledExecutorService scheduler) {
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

        this.limit = limit;
        this.windowNanos = nanos;
        this.clock = clock;
        this.scheduler = scheduler;
    }

    // =========================================================================
    // AsyncRateLimiter / AsyncLock API
    // =========================================================================

    @Override
    public Promise<Token> acquire() {
        ensureOpen();
        ensureWindowStarted();

        Token immediate = tryAcquire();
        if (immediate != null) {
            return Promises.success(immediate);
        }

        WaiterPromise waiter = new WaiterPromise();
        waiters.add(waiter);

        // Capacity may have become available between tryAcquire() and enqueue,
        // or a delayed transition may have completed concurrently.
        fulfillWaiters();

        return waiter;
    }

    @Override
    public Token tryAcquire() {
        ensureOpen();
        ensureWindowStarted();
        purgeCancelled();

        while (true) {
            WindowState s = state;
            
            long now = System.nanoTime();
            if (s.needsDeadlineHandling(now)) {
                handleDeadline(now);
                continue;
            }

            if (!s.canFulfill() || !waiters.isEmpty()) {
                return null;
            }

            if (STATE.compareAndSet(this, s, s.grant())) {
                return createToken(s);
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        
        ScheduledFuture<?> task = resetTask;
        if (task != null) {
            task.cancel(false);
        }
        
        // Cancel queued waiters lazily. Do not remove them here; the fulfillment
        // loop purges completed waiters when they reach the head.
        for (WaiterPromise waiter : waiters) {
            waiter.cancel(true);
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
    public Duration window() {
        return Duration.ofNanos(windowNanos);
    }

    /**
     * Returns the current window identifier.
     *
     * @return the current window id, or 0 if the limiter has not been started
     */
    public long currentWindowId() {
        WindowState s = state;
        return s == null ? 0L : s.windowId;
    }

    /**
     * Returns the number of acquisition slots still available in the current
     * window.
     *
     * @return remaining slots
     */
    public int availablePermits() {
        WindowState s = state;
        return s == null ? limit : Math.max(0, s.remaining);
    }

    /**
     * Returns the approximate number of queued waiters.
     *
     * @return queued waiter count
     */
    public int getQueueLength() {
        purgeCancelled();
        return waiters.size();
    }

    // =========================================================================
    // Lazy start
    // =========================================================================

    private void ensureWindowStarted() {
        if (started == STARTED) {
            return;
        }
        
        if (STARTED_UPDATER.compareAndSet(this, NOT_STARTED, STARTING)) {
            long nowNanos = System.nanoTime();
            baseInstant = clock.instant();
            baseNanos = nowNanos;
            
            state = new WindowState(0L, nowNanos + windowNanos, limit, 0, false);
            STARTED_UPDATER.set(this, STARTED);
            scheduleNextReset();
        } else {
            while (started < STARTED) {
                Thread.yield();
            }
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Rate limiter is closed");
        }
    }

    // =========================================================================
    // Deadline handling
    // =========================================================================

    /**
     * Handles an observed deadline.
     * <p>
     * If no tokens are outstanding, the window is advanced immediately. If some
     * tokens are still outstanding, the state becomes overdue and the window
     * transition is delayed until the last token is released.
     * </p>
     *
     * @param nowNanos current monotonic time
     * @return {@code true} if the window was advanced
     */
    private boolean handleDeadline(long nowNanos) {
        while (true) {
            WindowState s = state;
            if (!s.needsDeadlineHandling(nowNanos)) {
                return false;
            }
            
            WindowState next = s.inFlight == 0 ? advance(s, nowNanos) : s.asOverdue();
            
            if (STATE.compareAndSet(this, s, next)) {
                if (!next.overdue) {
                    scheduleNextReset();
                    fulfillWaiters();
                    return true;
                } else {
                    return false;
                }
            }
        }
    }

    private void onScheduledDeadline() {
        if (closed) {
            return;
        }
        
        if (!handleDeadline(System.nanoTime())) {
            WindowState s = state;
            if (!closed && s != null && !s.overdue) {
                scheduleNextReset();
            }
        }
    }

    private void scheduleNextReset() {
        if (closed) {
            return;
        }
        
        WindowState s = state;
        if (s == null || s.overdue) {
            return;
        }
        
        long delayNanos = s.deadlineNanos - System.nanoTime();
        resetTask = scheduler.schedule(
            this::onScheduledDeadline,
            Math.max(0L, delayNanos),
            TimeUnit.NANOSECONDS
        );
    }

    private WindowState advance(WindowState s, long nowNanos) {
        long deadline = s.deadlineNanos;
        long id = s.windowId;
        while (nowNanos - deadline >= 0) {
            deadline += windowNanos;
            id++;
        }
        return new WindowState(id, deadline, limit, 0, false);
    }

    // =========================================================================
    // Token release
    // =========================================================================

    private void onTokenReleased(TokenImpl token) {
        while (true) {
            WindowState s = state;
            if (s == null ||
                s.windowId != token.windowId() || //Ignore stale releases from a previous window.
                s.inFlight <= 0
                ) {
                return;
            }
            
            int newInFlight = s.inFlight - 1;
            if (newInFlight == 0 && s.overdue) {
                long now = System.nanoTime();
                
                WindowState advanced = advance(s, now);
                
                if (STATE.compareAndSet(this, s, advanced)) {
                    scheduleNextReset();
                    fulfillWaiters();
                    return;
                }
            } else {
                if (STATE.compareAndSet(this, s, s.withNewInFlight(newInFlight))) {
                    return;
                }
            }
        }
    }

    // =========================================================================
    // Waiter fulfillment
    // =========================================================================

    private void fulfillWaiters() {
        while (true) {
            if (!FULFILLING_UPDATER.compareAndSet(this, FULFILLING_IDLE, FULFILLING_ACTIVE)) {
                return;
            }
            try {
                while (!closed) {
                    purgeCancelled();
                    
                    WaiterPromise head = waiters.peek();
                    if (head == null) {
                        break;
                    }
                    
                    if (!head.tryClaim()) {
                        // Cancelled or otherwise unusable.
                        waiters.poll();
                        continue;
                    }
                    
                    WindowState s = state;
                    if (!s.canFulfill()) {
                        head.unclaim();
                        break;
                    }
                    
                    long now = System.nanoTime();
                    if (s.needsDeadlineHandling(now)) {
                        head.unclaim();
                        handleDeadline(now);
                        continue;
                    }
                    
                    if (!STATE.compareAndSet(this, s, s.grant())) {
                        head.unclaim();
                        continue;
                    }
                    waiters.poll();
                    // The waiter is claimed, so cancellation cannot interfere anymore.
                    head.success(createToken(s));
                }
            } finally {
                FULFILLING_UPDATER.set(this, FULFILLING_IDLE);
            }
            if (!closed && !waiters.isEmpty() && canFulfillNow()) {
                continue;
            } else {
                break;
            }
        }
    }

    private boolean canFulfillNow() {
        WindowState s = state;
        return s != null && s.canFulfill();
    }

    private void purgeCancelled() {
        WaiterPromise head;
        while ((head = waiters.peek()) != null && head.isDone()) {
            waiters.poll();
        }
    }

    // =========================================================================
    // Token creation
    // =========================================================================

    private TokenImpl createToken(WindowState s) {
        return new TokenImpl(
            s.windowId,
            s.deadlineNanos,
            toInstant(s.deadlineNanos),
            this::onTokenReleased
        );
    }

    private Instant toInstant(long deadlineNanos) {
        Instant anchor = baseInstant;
        long anchorNanos = baseNanos;
        if (anchor == null) {
            return Instant.EPOCH;
        }
        return anchor.plusNanos(deadlineNanos - anchorNanos);
    }

    // =========================================================================
    // Nested state classes
    // =========================================================================

    /**
     * Immutable snapshot of the limiter state.
     * <p>
     * All transitions are performed by replacing the whole state object with a
     * CAS. This makes acquisition, release, deadline expiration, and delayed
     * window transition mutually consistent without separate locks or multiple
     * cooperating volatile counters.
     * </p>
     */
    private static final class WindowState {

        final long windowId;
        final long deadlineNanos;
        final int remaining;
        final int inFlight;
        final boolean overdue;

        WindowState(long windowId,
                    long deadlineNanos,
                    int remaining,
                    int inFlight,
                    boolean overdue) {
            this.windowId = windowId;
            this.deadlineNanos = deadlineNanos;
            this.remaining = remaining;
            this.inFlight = inFlight;
            this.overdue = overdue;
        }

        /**
         * Returns {@code true} if the current state allows fulfilling queued waiters
         * or granting new acquisitions. This requires the window to be active
         * (not overdue) and have available permits.
         *
         * @return {@code true} if acquisitions can proceed
         */
        boolean canFulfill() {
            return !overdue && remaining > 0;
        }

        /**
         * Returns {@code true} if the window deadline has passed but the state
         * hasn't been marked as overdue yet, indicating that deadline handling
         * is needed.
         *
         * @param nowNanos current monotonic time
         * @return {@code true} if deadline transition should be attempted
         */
        boolean needsDeadlineHandling(long nowNanos) {
            return nowNanos - deadlineNanos >= 0 && !overdue;
        }

        /**
         * Returns a copy of this state with one acquisition slot consumed and one
         * more token in flight. The window id and deadline are unchanged.
         *
         * @return state reflecting a granted acquisition
         */
        WindowState grant() {
            return new WindowState(windowId, deadlineNanos, remaining - 1, inFlight + 1, false);
        }

        /**
         * Returns a copy of this state marked as overdue: the window deadline has
         * passed while tokens are still in flight, so no further acquisitions are
         * allowed and the transition to the next window is delayed until the last
         * token is released.
         *
         * @return state reflecting an overdue window
         */
        WindowState asOverdue() {
            return new WindowState(windowId, deadlineNanos, 0, inFlight, true);
        }

        /**
         * Returns a copy of this state with new token in flight. Capacity is
         * intentionally <b>not</b> restored: in a fixed-window rate limiter slots
         * come back only at the next window boundary.
         *
         * @return state reflecting a released token
         */
        WindowState withNewInFlight(int newInFlight) {
            return new WindowState(windowId, deadlineNanos, remaining, newInFlight, overdue);
        }
    }

    /**
     * Waiter promise for a queued acquisition.
     * <p>
     * The {@code claimed} flag prevents a race between cancellation and
     * fulfillment:
     * </p>
     * <ul>
     *   <li>{@code WAITER_PENDING} — normal state;</li>
     *   <li>{@code WAITER_IS_CLAIMED} — fulfillment has reserved this waiter;</li>
     *   <li>{@code WAITER_CANCELLED} — cancellation won the race.</li>
     * </ul>
     */
    private final class WaiterPromise extends CompletableFutureWrapper<Token> {

        @SuppressWarnings("unused")
        volatile int claimed;

        boolean tryClaim() {
            return WAITER_CLAIMED_UPDATER.compareAndSet(this, WAITER_PENDING, WAITER_CLAIMED);
        }

        void unclaim() {
            WAITER_CLAIMED_UPDATER.set(this, WAITER_PENDING);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            if (WAITER_CLAIMED_UPDATER.compareAndSet(this, WAITER_PENDING, WAITER_CANCELLED)) {
                return super.cancel(mayInterruptIfRunning);
            } else {
                return false;
            }
        }

        @Override
        public boolean success(Token token) {
            return super.success(token);
        }
    }

    /**
     * Rate-limiter token implementation.
     */
    private static final class TokenImpl implements AsyncRateLimiter.Token {

        private final long windowId;
        private final long deadlineNanos;
        private final Instant deadline;
        private final Consumer<TokenImpl> onRelease;

        @SuppressWarnings("unused")
        volatile int released;

        TokenImpl(long windowId,
                  long deadlineNanos,
                  Instant deadline,
                  Consumer<TokenImpl> onRelease) {
            this.windowId = windowId;
            this.deadlineNanos = deadlineNanos;
            this.deadline = deadline;
            this.onRelease = onRelease;
        }

        @Override
        public long windowId() {
            return windowId;
        }

        @Override
        public Instant deadline() {
            return deadline;
        }

        @Override
        public long deadlineNanos() {
            return deadlineNanos;
        }

        @Override
        public void release() {
            if (TOKEN_RELEASED.compareAndSet(this, 0, 1)) {
                if (onRelease != null) {
                    onRelease.accept(this);
                }
            }
        }
    }
}