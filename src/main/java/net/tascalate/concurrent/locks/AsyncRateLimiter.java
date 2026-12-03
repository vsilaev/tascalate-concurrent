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

import java.time.Duration;
import java.time.Instant;

import net.tascalate.concurrent.core.SchedulerUtils;

/**
 * An asynchronous rate limiter that restricts the number of acquisitions
 * within a given time window.
 * <p>
 * Unlike a traditional semaphore where capacity is restored by releasing tokens,
 * a rate limiter typically restores capacity based on the passage of time.
 * </p>
 * <p>
 * Two fixed-window strategies are provided via static factory methods:
 * </p>
 * <ul>
 *   <li>{@link #onAcquire(int, Duration)} — limits the number of invocation
 *       <em>starts</em> per window. Token release does not restore capacity.</li>
 *   <li>{@link #onLease(int, Duration)} — limits the number of invocations
 *       per window and delays the next window until all tokens granted in the
 *       current window have been released (i.e., the guarded actions have completed).</li>
 * </ul>
 *
 * @see AsyncLock
 * @see AsyncSemaphoreLock
 */
public interface AsyncRateLimiter extends AsyncLock<AsyncRateLimiter.Token>, AutoCloseable {

    /**
     * A rate-limiter token granted for the current time window.
     * <p>
     * Depending on the rate limiter strategy, releasing this token may either be
     * a no-op (invocation-based) or signal the completion of a guarded action
     * (completion-based).
     * </p>
     */
    interface Token extends AsyncLock.Token {

        /**
         * Returns the identifier of the window in which this token was granted.
         *
         * @return the window id
         */
        long windowId();

        /**
         * Returns the approximate wall-clock end of the window in which this
         * token was granted.
         * <p>
         * This value is a diagnostic projection and should not be used for
         * remaining-time arithmetic. Use {@link #deadlineNanos()} instead.
         * </p>
         *
         * @return the window deadline as an {@link Instant}
         */
        Instant deadline();

        /**
         * Returns the monotonic deadline of this token, suitable for comparison
         * with {@link System#nanoTime()}.
         *
         * @return monotonic deadline in nanoseconds
         */
        long deadlineNanos();
    }

    /**
     * Creates an invocation-based fixed-window rate limiter.
     * <p>
     * At most {@code limit} invocations may start within any given {@code window}.
     * Releasing a token does not restore capacity; capacity is restored only when
     * the next time window begins.
     * </p>
     *
     * @param limit  maximum number of invocations per window; must be positive
     * @param window window duration; must be positive
     * @return a new invocation-based rate limiter
     */
    static AsyncRateLimiter onAcquire(int limit, Duration window) {
        return new InvocationWindowRateLimiter(
            limit, window, SchedulerUtils.SYSTEM_CLOCK, SchedulerUtils.TIMEOUT_SCHEDULER
        );
    }

    /**
     * Creates a completion-based fixed-window rate limiter.
     * <p>
     * At most {@code limit} invocations may start within any given {@code window}.
     * Additionally, the transition to the next window is delayed until all tokens
     * granted in the current window have been released (i.e., all guarded actions
     * have completed, successfully or exceptionally).
     * </p>
     *
     * @param limit  maximum number of invocations per window; must be positive
     * @param window window duration; must be positive
     * @return a new completion-based rate limiter
     */
    static AsyncRateLimiter onLease(int limit, Duration window) {
        return new CompletionWindowRateLimiter(
            limit, window, SchedulerUtils.SYSTEM_CLOCK, SchedulerUtils.TIMEOUT_SCHEDULER
        );
    }
}