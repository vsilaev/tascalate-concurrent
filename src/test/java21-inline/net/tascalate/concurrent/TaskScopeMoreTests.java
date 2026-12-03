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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Spliterator;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Test;

import net.tascalate.concurrent.var.ContextVar;

/**
 * Tests for {@link TaskScope}: builder configuration, forking, stream/take
 * consumption, termination guarantees, timeouts, context propagation and
 * scope nesting.
 *
 * <p>Scopes are always created inside the test method: JUnit runs a method with
 * a {@code timeout} on a dedicated thread, so a scope created in {@code @Before}
 * would have a different owner thread.</p>
 */
public class TaskScopeMoreTests {

    private static final long AWAIT_MILLIS = 5_000;

    /** Executors created by a test, shut down after it. */
    private final List<ExecutorService> executors = new ArrayList<>();

    @After
    public void tearDown() {
        executors.forEach(ExecutorService::shutdownNow);
        executors.clear();
        // Some tests deliberately interrupt the owner thread
        Thread.interrupted();
    }

    // =========================================================================
    // Builder & Construction
    // =========================================================================

    @Test(timeout = AWAIT_MILLIS)
    public void defaultBuilderUsesVirtualThreads() {
        try (TaskScope scope = TaskScope.builder().build()) {
            assertTrue(scope.fork(() -> Thread.currentThread().isVirtual()).join());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void explicitNameIsUsedForToString() {
        try (TaskScope scope = TaskScope.builder().name("Aggregation").build()) {
            assertEquals("Aggregation", scope.toString());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void generatedNamesAreUniqueAndPrefixed() {
        try (TaskScope first = TaskScope.builder().build();
             TaskScope second = TaskScope.builder().build()) {
            assertTrue(first.toString().startsWith("scope_"));
            assertTrue(second.toString().startsWith("scope_"));
            assertFalse(first.toString().equals(second.toString()));
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void customThreadFactoryIsHonoured() {
        try (TaskScope scope = TaskScope.builder()
                                        .threadFactory(Thread.ofPlatform().name("worker-", 0).factory())
                                        .build()) {
            String name = scope.fork(() -> Thread.currentThread().getName()).join();
            assertTrue(name, name.startsWith("worker-"));
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void unownedExecutorSurvivesClose() {
        ExecutorService pool = pool(2);
        TaskScope scope = TaskScope.builder().executor(pool).build();
        scope.fork(() -> "ok").join();
        scope.close();
        assertFalse(pool.isShutdown());
    }

    @Test(timeout = AWAIT_MILLIS)
    public void ownedExecutorIsShutDownOnClose() {
        ExecutorService pool = pool(2);
        TaskScope scope = TaskScope.builder().executor(pool, true).build();
        scope.fork(() -> "ok").join();
        scope.close();
        assertTrue(pool.isShutdown());
    }

    @Test(timeout = AWAIT_MILLIS)
    public void toBuilderInheritsExecutorButNotName() {
        ExecutorService pool = pool(2);
        try (TaskScope parent = TaskScope.builder().name("Parent").executor(pool).build();
             TaskScope child = parent.toBuilder().build()) {
            assertFalse("Child".equals(child.toString()));
            assertTrue(child.toString().startsWith("scope_"));
            child.fork(() -> "inner").join();
            child.close();
            assertFalse("Child must not shut down the parent executor", pool.isShutdown());
        }
        assertFalse(pool.isShutdown());
    }

    @Test(timeout = AWAIT_MILLIS)
    public void childScopeNeverOwnsInheritedExecutor() {
        ExecutorService pool = pool(2);
        // Parent owns the pool, child must still not shut it down
        TaskScope parent = TaskScope.builder().executor(pool, true).build();
        TaskScope child = parent.toBuilder().build();
        child.fork(() -> "inner").join();
        child.close();
        assertFalse(pool.isShutdown());
        parent.close();
        assertTrue(pool.isShutdown());
    }

    @Test
    public void builderRejectsNullArguments() {
        assertThrows(NullPointerException.class, () -> TaskScope.builder().name(null));
        assertThrows(NullPointerException.class, () -> TaskScope.builder().executor(null));
        assertThrows(NullPointerException.class, () -> TaskScope.builder().executor(null, true));
        assertThrows(NullPointerException.class, () -> TaskScope.builder().threadFactory(null));
        assertThrows(NullPointerException.class, () -> TaskScope.builder().timeout(1L, null));
    }

    @Test(timeout = AWAIT_MILLIS)
    public void timeoutOverloadsAreEquivalent() {
        try (TaskScope a = TaskScope.builder().timeout(1_500).build();
             TaskScope b = TaskScope.builder().timeout(1_500, TimeUnit.MILLISECONDS).build();
             TaskScope c = TaskScope.builder().timeout(Duration.ofMillis(1_500)).build()) {
            assertEquals(Duration.ofMillis(1_500), a.timeout());
            assertEquals(a.timeout(), b.timeout());
            assertEquals(a.timeout(), c.timeout());
        }
    }

    @Test
    public void negativeTimeoutIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> TaskScope.builder().timeout(-1));
        assertThrows(IllegalArgumentException.class, () -> TaskScope.builder().timeout(-1, TimeUnit.SECONDS));
        assertThrows(IllegalArgumentException.class, () -> TaskScope.builder().timeout(Duration.ofMillis(-1)));
    }

    @Test(timeout = AWAIT_MILLIS)
    public void nullTimeoutClearsConfiguration() {
        try (TaskScope scope = TaskScope.builder().timeout(1_000).timeout((Duration) null).build()) {
            assertNull(scope.timeout());
            assertFalse(scope.isTimedOut());
        }
    }

    // =========================================================================
    // Forking Tasks
    // =========================================================================

    @Test(timeout = AWAIT_MILLIS)
    public void forkCallableReturnsValue() {
        try (TaskScope scope = TaskScope.builder().build()) {
            assertEquals("value", scope.fork(() -> "value").join());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void forkRunnableCompletesWithNull() {
        AtomicBoolean ran = new AtomicBoolean();
        try (TaskScope scope = TaskScope.builder().build()) {
            Promise<Void> promise = scope.fork(() -> ran.set(true));
            assertNull(promise.join());
            assertTrue(ran.get());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void forkPropagatesCheckedException() {
        try (TaskScope scope = TaskScope.builder().build()) {
            Promise<String> failing = scope.fork(() -> { throw new IOException("boom"); });
            awaitTrue("task must fail", () -> failing.isIn(Promise.State.FAILED));
            Throwable cause = failing.exceptionNow();
            assertTrue(String.valueOf(cause), cause instanceof IOException);
            assertEquals("boom", cause.getMessage());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void forkFromForeignThreadIsRejected() {
        try (TaskScope scope = TaskScope.builder().build()) {
            Throwable error = onOtherThread(() -> scope.fork(() -> "x"));
            assertTrue(String.valueOf(error), error instanceof IllegalStateException);
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void rejectedSubmissionDoesNotLeakLiveCounter() {
        ExecutorService pool = pool(1);
        pool.shutdownNow();
        try (TaskScope scope = TaskScope.builder().executor(pool).build()) {
            assertThrows(RejectedExecutionException.class, () -> scope.fork(() -> "x"));
            assertTrue("failed submission must release its slot", scope.isIdle());
            scope.reset();
            assertTrue(scope.isIdle());
        }
    }

    // =========================================================================
    // Consuming Completions
    // =========================================================================

    @Test(timeout = AWAIT_MILLIS)
    public void completionsArriveInCompletionOrderNotForkOrder() {
        CountDownLatch gate = new CountDownLatch(1);
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> { gate.await(); return "slow"; });
            scope.fork(() -> "fast");

            Iterator<Promise<Object>> it = scope.completions().iterator();
            assertEquals("fast", it.next().join());
            gate.countDown();
            assertEquals("slow", it.next().join());
            assertFalse(it.hasNext());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void successFilterSkipsFailures() {
        try (TaskScope scope = TaskScope.builder().build()) {
            for (int i = 0; i < 6; i++) {
                final int id = i;
                scope.fork(() -> {
                    if (id % 2 == 0) {
                        throw new IllegalStateException("even " + id);
                    }
                    return id;
                });
            }
            List<Object> successes = scope.completions()
                                          .filter(Promise.State.SUCCESS)
                                          .map(Promise::join)
                                          .collect(Collectors.toList());
            assertEquals(3, successes.size());
            assertTrue(successes.containsAll(List.of(1, 3, 5)));
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void limitShortCircuitsAndCloseCancelsTheRest() {
        CountDownLatch started = new CountDownLatch(4);
        AtomicInteger interrupted = new AtomicInteger();
        TaskScope scope = TaskScope.builder().build();
        try {
            scope.fork(() -> "winner");
            for (int i = 0; i < 4; i++) {
                scope.fork(() -> {
                    started.countDown();
                    try {
                        Thread.sleep(30_000);
                    } catch (InterruptedException expected) {
                        interrupted.incrementAndGet();
                    }
                    return "loser";
                });
            }
            await(started);
            List<Object> first = scope.completions()
                                      .map(Promise::join)
                                      .limit(1)
                                      .collect(Collectors.toList());
            assertEquals(List.of("winner"), first);
        } finally {
            scope.close();
        }
        assertEquals("close must cancel and await the losers", 4, interrupted.get());
        assertTrue(scope.isIdle());
    }

    @Test(timeout = AWAIT_MILLIS)
    public void findFirstEmulatesAny() {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> { throw new IOException("down"); });
            scope.fork(() -> "up");
            Optional<Object> any = scope.completions()
                                        .filter(Promise.State.SUCCESS)
                                        .map(Promise::join)
                                        .findFirst();
            assertEquals(Optional.of("up"), any);
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void limitEmulatesQuorum() {
        try (TaskScope scope = TaskScope.builder().build()) {
            for (int i = 0; i < 8; i++) {
                final int id = i;
                scope.fork(() -> {
                    if (id > 4) {
                        throw new IOException("node " + id);
                    }
                    return id;
                });
            }
            List<Object> quorum = scope.completions()
                                       .filter(Promise.State.SUCCESS)
                                       .map(Promise::join)
                                       .limit(3)
                                       .collect(Collectors.toList());
            assertEquals(3, quorum.size());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void unfilteredJoinFailsFast() {
        TaskScope scope = TaskScope.builder().build();
        try {
            scope.fork(() -> { throw new IOException("shard down"); });
            scope.completions().map(Promise::join).collect(Collectors.toList());
            fail("CompletionException expected");
        } catch (CompletionException expected) {
            Throwable cause = expected.getCause();
            assertTrue(String.valueOf(cause), cause instanceof IOException);
            assertEquals("shard down", cause.getMessage());
        } finally {
            scope.close();
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void takeWhileImplementsGlobalBatchTimeout() {
        CountDownLatch quickDone = new CountDownLatch(2);
        CountDownLatch never = new CountDownLatch(1);
        try (TaskScope scope = TaskScope.builder().build()) {
            Promise<Object> timeoutTask = scope.fork(() -> {
                quickDone.await();
                Thread.sleep(50);
                return "TIMEOUT";
            });
            for (int i = 0; i < 2; i++) {
                final int id = i;
                scope.fork(() -> { quickDone.countDown(); return id; });
            }
            scope.fork(() -> { never.await(); return "late"; });

            List<Object> results = scope.completions()
                                        .takeWhile(p -> p != timeoutTask)
                                        .filter(Promise.State.SUCCESS)
                                        .map(Promise::join)
                                        .collect(Collectors.toList());
            assertEquals(2, results.size());
            assertFalse(results.contains("late"));
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void partitioningSuccessesAndFailures() {
        try (TaskScope scope = TaskScope.builder().build()) {
            for (int i = 0; i < 4; i++) {
                final int id = i;
                scope.fork(() -> {
                    if (id == 0) {
                        throw new IOException("bad");
                    }
                    return "ok-" + id;
                });
            }
            List<Promise<Object>> all = scope.completions().limit(4).collect(Collectors.toList());
            assertEquals(4, all.size());
            long failures = all.stream().filter(Promise.State.FAILED).count();
            long successes = all.stream().filter(Promise.State.SUCCESS).count();
            assertEquals(1, failures);
            assertEquals(3, successes);
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void streamIteratorThrowsNoSuchElementWhenExhausted() {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> "only");
            Iterator<Promise<Object>> it = scope.completions().iterator();
            assertTrue(it.hasNext());
            assertEquals("only", it.next().join());
            assertFalse(it.hasNext());
            assertThrows(NoSuchElementException.class, it::next);
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void spliteratorDoesNotAdvanceWhenExhausted() {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> "only");
            Spliterator<Promise<Object>> spliterator = scope.completions().spliterator();
            assertTrue(spliterator.tryAdvance(p -> assertEquals("only", p.join())));
            assertFalse(spliterator.tryAdvance(p -> fail("must not advance")));
        }
    }
//    @Test(timeout = AWAIT_MILLIS)
//    public void nextFromForeignThreadIsRejectedButHasNextIsNot() {
//        try (TaskScope scope = TaskScope.builder().build()) {
//            scope.fork(() -> "value").join();
//            assertTrue(onOtherThread(() -> scope.completions().hasNext()));
//            Throwable error = onOtherThread(() -> scope.completions().iterator().next());
//            assertTrue(String.valueOf(error), error instanceof IllegalStateException);
//        }
//    }
    
    @Test(timeout = AWAIT_MILLIS)
    public void streamConsumptionFromForeignThreadIsRejected() {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> "value").join();
            Throwable onHasNext = onOtherThread(() -> scope.completions().iterator().hasNext());
            assertTrue(String.valueOf(onHasNext), onHasNext instanceof IllegalStateException);
            Throwable onNext = onOtherThread(() -> scope.completions().iterator().next());
            assertTrue(String.valueOf(onNext), onNext instanceof IllegalStateException);
        }
    }

    // =========================================================================
    // Blocking Take Methods
    // =========================================================================

    @Test(timeout = AWAIT_MILLIS)
    public void takeReturnsNullWhenExhausted() throws Exception {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> "one");
            assertNotNull(scope.take());
            assertNull(scope.take());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void takeWithFilterSkipsNonMatching() throws Exception {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> { throw new IOException("nope"); });
            scope.fork(() -> "yes");
            Promise<Object> matched = scope.take(Promise.State.SUCCESS);
            assertEquals("yes", matched.join());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void takeValueWrapsResultInOptional() throws Exception {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> "value");
            assertEquals(Optional.of("value"), scope.takeValue());
            assertNull(scope.takeValue());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void takeValueOfNullResultIsEmptyOptional() throws Exception {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> null);
            assertEquals(Optional.empty(), scope.takeValue());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void takeValueWithSuccessFilterSkipsFailures() throws Exception {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> { throw new IOException("bad"); });
            scope.fork(() -> "good");
            assertEquals(Optional.of("good"), scope.takeValue(Promise.State.SUCCESS));
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void takeValueOfFailedPromiseThrows() {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> { throw new IOException("bad"); });
            try {
                scope.takeValue();
                fail("CompletionException expected");
            } catch (CompletionException expected) {
                assertTrue(expected.getCause() instanceof IOException);
            } catch (InterruptedException unexpected) {
                fail("unexpected interrupt");
            }
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void takeValueOfCancelledPromiseThrows() throws Exception {
        ExecutorService pool = pool(1);
        CountDownLatch occupy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pool.execute(() -> { occupy.countDown(); await(release); });
        await(occupy);
        try (TaskScope scope = TaskScope.builder().executor(pool).build()) {
            Promise<String> queued = scope.fork(() -> "never");
            assertTrue(queued.cancel(true));
            release.countDown();
            try {
                scope.takeValue();
                fail("CancellationException expected");
            } catch (CancellationException expected) {
                // join() on a cancelled promise
            }
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void takeFromForeignThreadIsRejected() {
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> "value").join();
            Throwable error = onOtherThread(scope::take);
            assertTrue(String.valueOf(error), error instanceof IllegalStateException);
        }
    }

    // =========================================================================
    // Reset, Termination & Close
    // =========================================================================

    @Test(timeout = AWAIT_MILLIS)
    public void resetAllowsReuseAcrossBatches() {
        try (TaskScope scope = TaskScope.builder().build()) {
            for (int batch = 0; batch < 3; batch++) {
                final int id = batch;
                scope.fork(() -> "batch-" + id);
                List<Object> results = scope.completions()
                                            .map(Promise::join)
                                            .collect(Collectors.toList());
                assertEquals(List.of("batch-" + id), results);
                scope.reset();
                assertTrue(scope.isIdle());
            }
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void resetCancelsQueuedTaskSoUserCodeNeverRuns() throws Exception {
        ExecutorService pool = pool(1);
        CountDownLatch occupy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pool.execute(() -> { occupy.countDown(); await(release); });
        await(occupy);

        AtomicBoolean ran = new AtomicBoolean();
        try (TaskScope scope = TaskScope.builder().executor(pool).build()) {
            scope.fork(() -> { ran.set(true); return "late"; });
            scope.reset();
            release.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
            assertFalse("cancelled-before-start task must not execute user code", ran.get());
            assertTrue(scope.isIdle());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void resetWaitsForRunningTaskToLeaveUserCode() {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean leftUserCode = new AtomicBoolean();
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> {
                started.countDown();
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException expected) {
                    // Simulate a finally block that still runs after cancellation
                    sleepUninterruptibly(200);
                } finally {
                    leftUserCode.set(true);
                }
                return null;
            });
            await(started);
            scope.reset();
            assertTrue("reset must not return while user code is running", leftUserCode.get());
            assertTrue(scope.isIdle());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void resetWithZeroDurationDoesNotWait() {
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch left = new CountDownLatch(1);
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(stubborn(stop, started, left));
            await(started);
            scope.reset(Duration.ZERO);
            assertFalse("ZERO must not wait", left.getCount() == 0);
            assertFalse(scope.isIdle());
            stop.set(true);
            await(left);
            awaitTrue("straggler must release its slot", scope::isIdle);
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void boundedResetExpiresAndReportsNotIdle() {
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch left = new CountDownLatch(1);
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(stubborn(stop, started, left));
            await(started);
            long begin = System.nanoTime();
            scope.reset(Duration.ofMillis(150));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            assertTrue("waited too little: " + elapsed, elapsed >= 100);
            assertTrue("waited too long: " + elapsed, elapsed < 3_000);
            assertFalse(scope.isIdle());
            stop.set(true);
            await(left);
            awaitTrue("straggler must release its slot", scope::isIdle);
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void resetIgnoresInterruptAndRestoresStatus() {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean left = new AtomicBoolean();
        try (TaskScope scope = TaskScope.builder().build()) {
            scope.fork(() -> {
                started.countDown();
                sleepUninterruptibly(200);
                left.set(true);
                return null;
            });
            await(started);
            Thread.currentThread().interrupt();
            scope.reset();
            assertTrue("cleanup must survive an interrupt", left.get());
            assertTrue("interrupted status must be restored", Thread.interrupted());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void negativeAwaitTerminationIsRejected() {
        try (TaskScope scope = TaskScope.builder().build()) {
            assertThrows(IllegalArgumentException.class, () -> scope.reset(Duration.ofMillis(-1)));
            assertThrows(IllegalArgumentException.class, () -> scope.close(Duration.ofMillis(-1)));
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void resetFromForeignThreadIsRejected() {
        try (TaskScope scope = TaskScope.builder().build()) {
            Throwable error = onOtherThread(() -> { scope.reset(); return null; });
            assertTrue(String.valueOf(error), error instanceof IllegalStateException);
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void closeFromForeignThreadIsRejected() {
        TaskScope scope = TaskScope.builder().build();
        try {
            Throwable error = onOtherThread(() -> { scope.close(); return null; });
            assertTrue(String.valueOf(error), error instanceof IllegalStateException);
        } finally {
            scope.close();
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void closeIsIdempotent() {
        TaskScope scope = TaskScope.builder().build();
        scope.fork(() -> "value").join();
        scope.close();
        scope.close();
        assertTrue(scope.isIdle());
    }

    @Test(timeout = AWAIT_MILLIS)
    public void boundedCloseExpiresWithoutThrowing() {
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch left = new CountDownLatch(1);
        TaskScope scope = TaskScope.builder().build();
        scope.fork(stubborn(stop, started, left));
        await(started);
        scope.close(Duration.ofMillis(100));
        assertFalse(scope.isIdle());
        stop.set(true);
        await(left);
        awaitTrue("straggler must release its slot", scope::isIdle);
    }

    @Test(timeout = AWAIT_MILLIS)
    public void isIdleReflectsExecutionLifecycle() {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (TaskScope scope = TaskScope.builder().build()) {
            assertTrue(scope.isIdle());
            Promise<String> task = scope.fork(() -> { started.countDown(); release.await(); return "done"; });
            await(started);
            assertFalse(scope.isIdle());
            release.countDown();
            assertEquals("done", task.join());
            awaitTrue("finished task must release its slot", scope::isIdle);
        }
    }

    /**
     * Regression: a task cancelled before it started, then consumed from the
     * completion queue, used to leave the live counter permanently positive.
     */
    @Test(timeout = AWAIT_MILLIS)
    public void cancelledBeforeStartAndConsumedDoesNotHangReset() throws Exception {
        ExecutorService pool = pool(1);
        CountDownLatch occupy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pool.execute(() -> { occupy.countDown(); await(release); });
        await(occupy);

        AtomicBoolean ran = new AtomicBoolean();
        try (TaskScope scope = TaskScope.builder().executor(pool).build()) {
            Promise<String> queued = scope.fork(() -> { ran.set(true); return "late"; });
            assertTrue(queued.cancel(true));
            release.countDown();

            Promise<Object> consumed = scope.take();
            assertSame(queued, consumed);

            scope.reset();
            assertTrue("reset must not hang on a consumed, never-started task", scope.isIdle());
            assertFalse(ran.get());
        }
    }

    /**
     * Regression: after an expired grace period a straggler enqueues its result
     * late; it must never be handed out to the next batch.
     */
    @Test(timeout = AWAIT_MILLIS)
    public void staleCompletionNeverLeaksIntoNextBatch() {
        ExecutorService pool = pool(2);
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch left = new CountDownLatch(1);
        try (TaskScope scope = TaskScope.builder().executor(pool).build()) {
            scope.fork(stubborn(stop, started, left));
            await(started);
            scope.reset(Duration.ofMillis(50));
            assertFalse(scope.isIdle());

            // Batch B, held back until the straggler has completed
            CountDownLatch gate = new CountDownLatch(1);
            scope.fork(() -> { gate.await(); return "B"; });

            stop.set(true);
            await(left);
            sleepUninterruptibly(100); // let the stale result reach the queue first
            gate.countDown();

            List<Object> results = scope.completions()
                                        .map(Promise::join)
                                        .collect(Collectors.toList());
            assertEquals(List.of("B"), results);
            assertTrue(scope.isIdle());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void staleCompletionIsSkippedByTakeAsWell() throws Exception {
        ExecutorService pool = pool(2);
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch left = new CountDownLatch(1);
        try (TaskScope scope = TaskScope.builder().executor(pool).build()) {
            scope.fork(stubborn(stop, started, left));
            await(started);
            scope.reset(Duration.ofMillis(50));

            CountDownLatch gate = new CountDownLatch(1);
            scope.fork(() -> { gate.await(); return "B"; });
            stop.set(true);
            await(left);
            sleepUninterruptibly(100);
            gate.countDown();

            assertEquals("B", scope.take().join());
            assertNull(scope.take());
        }
    }

    // =========================================================================
    // Timeout Support
    // =========================================================================

    @Test(timeout = AWAIT_MILLIS)
    public void scopeTimeoutCancelsRunningTasksAndKeepsCompletionsUsable() {
        CountDownLatch started = new CountDownLatch(1);
        try (TaskScope scope = TaskScope.builder().timeout(150).build()) {
            Promise<String> task = scope.fork(() -> {
                started.countDown();
                Thread.sleep(30_000);
                return "never";
            });
            await(started);
            awaitTrue("scope must time out", scope::isTimedOut);
            awaitTrue("task must be cancelled", () -> task.isIn(Promise.State.CANCELLED));

            List<Promise<Object>> observed = scope.completions().collect(Collectors.toList());
            assertEquals(1, observed.size());
            assertTrue(observed.get(0).isIn(Promise.State.CANCELLED));
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void forkAfterTimeoutThrowsCompletionExceptionWithTimeoutCause() {
        try (TaskScope scope = TaskScope.builder().timeout(50).build()) {
            awaitTrue("scope must time out", scope::isTimedOut);
            try {
                scope.fork(() -> "too late");
                fail("CompletionException expected");
            } catch (CompletionException expected) {
                assertTrue(String.valueOf(expected.getCause()), expected.getCause() instanceof TimeoutException);
            }
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void resetDoesNotClearFiredTimeout() {
        try (TaskScope scope = TaskScope.builder().timeout(50).build()) {
            awaitTrue("scope must time out", scope::isTimedOut);
            scope.reset();
            assertTrue(scope.isTimedOut());
            assertThrows(CompletionException.class, () -> scope.fork(() -> "still too late"));
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void closeCancelsPendingScopeTimeout() {
        TaskScope scope = TaskScope.builder().timeout(100).build();
        scope.close();
        sleepUninterruptibly(250);
        assertFalse("closed scope must not time out", scope.isTimedOut());
    }

    @Test(timeout = AWAIT_MILLIS)
    public void perForkTimeoutCancelsOnlyThatTask() {
        try (TaskScope scope = TaskScope.builder().build()) {
            Promise<String> slow = scope.fork(() -> { Thread.sleep(30_000); return "slow"; });
            slow.orTimeout(Duration.ofMillis(100), true);
            
            scope.fork(() -> "fast");
            awaitTrue("slow task must be cancelled", () -> slow.isIn(Promise.State.CANCELLED));

            List<Object> successes = scope.completions()
                                          .filter(Promise.State.SUCCESS)
                                          .map(Promise::join)
                                          .collect(Collectors.toList());
            assertEquals(List.of("fast"), successes);
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void timeoutIsNotInheritedByChildScope() {
        try (TaskScope parent = TaskScope.builder().timeout(5_000).build();
             TaskScope child = parent.toBuilder().build()) {
            assertNotNull(parent.timeout());
            assertNull(child.timeout());
        }
    }

    // =========================================================================
    // Context Propagation
    // =========================================================================

    @Test(timeout = AWAIT_MILLIS)
    public void contextRelayPropagatesToCallable() {
        ContextVar<String> var = ContextVar.newInstance("test-callable");
        var.bind("ctx").run(() -> {
            try (TaskScope scope = TaskScope.builder().contextualizer(var.relay()).build()) {
                assertEquals("ctx", scope.fork(var::get).join());
                assertNotNull(scope.contextualizer());
            }
        });
    }

    @Test(timeout = AWAIT_MILLIS)
    public void contextRelayPropagatesToRunnable() {
        ContextVar<String> var = ContextVar.newInstance("test-runnable");
        AtomicReference<String> seen = new AtomicReference<>();
        var.bind("ctx").run(() -> {
            try (TaskScope scope = TaskScope.builder().contextualizer(var.relay()).build()) {
                scope.fork(() -> seen.set(var.get())).join();
                assertEquals("ctx", seen.get());
            }
        });
    }

    @Test(timeout = AWAIT_MILLIS)
    public void childScopeInheritsContextRelay() {
        ContextVar<String> var = ContextVar.newInstance("test-nested");
        var.bind("ctx").run(() -> {
            try (TaskScope parent = TaskScope.builder().contextualizer(var.relay()).build();
                 TaskScope child = parent.toBuilder().build()) {
                assertNotNull(child.contextualizer());
                assertEquals("ctx", child.fork(var::get).join());
            }
        });
    }

    // =========================================================================
    // Nested Scopes
    // =========================================================================

    @Test(timeout = AWAIT_MILLIS)
    public void nestedScopeIsOwnedByTheForkedWorkerThread() {
        try (TaskScope parent = TaskScope.builder().build()) {
            Promise<String> job = parent.fork(() -> {
                try (TaskScope child = parent.toBuilder().name("Child").build()) {
                    for (int i = 0; i < 3; i++) {
                        final int id = i;
                        child.fork(() -> "d" + id);
                    }
                    return child.completions()
                                .filter(Promise.State.SUCCESS)
                                .map(Promise::join)
                                .map(String::valueOf)
                                .sorted()
                                .collect(Collectors.joining("|"));
                }
            });
            assertEquals("d0|d1|d2", job.join());
        }
    }

    @Test(timeout = AWAIT_MILLIS)
    public void closingChildLeavesParentTasksRunning() {
        ExecutorService pool = pool(4);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (TaskScope parent = TaskScope.builder().executor(pool).build()) {
            Promise<String> parentTask = parent.fork(() -> { started.countDown(); release.await(); return "parent"; });
            await(started);
            TaskScope child = parent.toBuilder().build();
            child.fork(() -> "child").join();
            child.close();
            assertFalse(parentTask.isDone());
            release.countDown();
            assertEquals("parent", parentTask.join());
        }
        assertFalse(pool.isShutdown());
    }

    // =========================================================================
    // Stress
    // =========================================================================

    @Test(timeout = 30_000)
    public void repeatedForkCancelResetKeepsCounterConsistent() {
        ExecutorService pool = pool(4);
        try (TaskScope scope = TaskScope.builder().executor(pool).build()) {
            for (int round = 0; round < 20; round++) {
                List<Promise<Integer>> forked = new ArrayList<>();
                for (int i = 0; i < 50; i++) {
                    final int id = i;
                    forked.add(scope.fork(() -> { sleepQuietly(id % 7); return id; }));
                }
                for (Promise<Integer> promise : forked) {
                    if (promise.hashCode() % 3 == 0) {
                        promise.cancel(true);
                    }
                }
                scope.reset(Duration.ofSeconds(10));
                assertTrue("live counter must return to zero after round " + round, scope.isIdle());
            }
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private ExecutorService pool(int threads) {
        ExecutorService result = Executors.newFixedThreadPool(threads);
        executors.add(result);
        return result;
    }

    /** A task that deliberately ignores interrupts until {@code stop} is set. */
    private static Callable<Void> stubborn(AtomicBoolean stop, CountDownLatch started, CountDownLatch left) {
        return () -> {
            started.countDown();
            try {
                while (!stop.get()) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException ignored) {
                        // Simulates non-interruptible user code
                    }
                }
            } finally {
                left.countDown();
            }
            return null;
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue("latch was not counted down in time", latch.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }

    private static void awaitTrue(String message, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MILLIS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                fail(message);
            }
            sleepQuietly(5);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepUninterruptibly(long millis) {
        long remaining = TimeUnit.MILLISECONDS.toNanos(millis);
        long end = System.nanoTime() + remaining;
        boolean interrupted = false;
        try {
            while (remaining > 0) {
                try {
                    TimeUnit.NANOSECONDS.sleep(remaining);
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
                remaining = end - System.nanoTime();
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Runs the code on another thread and returns the thrown error, or null. */
    private static Throwable onOtherThread(Callable<?> code) {
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            other.submit(code).get(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
            return null;
        } catch (ExecutionException ex) {
            return ex.getCause();
        } catch (Exception ex) {
            return ex;
        } finally {
            other.shutdownNow();
        }
    }

    private static <E extends Throwable> void assertThrows(Class<E> expected, ThrowingRunnable code) {
        try {
            code.run();
        } catch (Throwable actual) {
            if (expected.isInstance(actual)) {
                return;
            }
            throw new AssertionError("Expected " + expected.getName() + " but got " + actual, actual);
        }
        throw new AssertionError("Expected " + expected.getName() + " but nothing was thrown");
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Throwable;
    }
}