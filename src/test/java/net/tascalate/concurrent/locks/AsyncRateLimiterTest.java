package net.tascalate.concurrent.locks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import net.tascalate.concurrent.Promise;
import net.tascalate.concurrent.Promises;

/**
 * Comprehensive JUnit 4 tests for {@link AsyncRateLimiter} implementations.
 * <p>
 * Covers both {@link AsyncRateLimiter#onAcquire(int, Duration)} and 
 * {@link AsyncRateLimiter#onLease(int, Duration)} semantics, including 
 * lazy start, window transitions, token release behaviors, fairness, and 
 * integration with the {@link AsyncLock#guard(java.util.function.Supplier)} 
 * combinator.
 * </p>
 */
public class AsyncRateLimiterTest {

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // =========================================================================
    // Basic Limit and Window Reset
    // =========================================================================

    @Test
    public void testInvocationBasicLimitAndReset() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onAcquire(2, Duration.ofMillis(300));
        
        assertNotNull(limiter.tryAcquire());
        assertNotNull(limiter.tryAcquire());
        assertNull("Should be out of permits", limiter.tryAcquire());
        
        sleep(400);
        
        assertNotNull("Should have reset", limiter.tryAcquire());
        limiter.close();
    }

    @Test
    public void testCompletionBasicLimitAndReset() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onLease(2, Duration.ofMillis(300));
        
        AsyncRateLimiter.Token t1 = limiter.tryAcquire();
        AsyncRateLimiter.Token t2 = limiter.tryAcquire();
        assertNotNull(t1); 
        assertNotNull(t2);
        
        assertNull(limiter.tryAcquire());
        
        t1.release();
        t2.release();
        
        // Still should fail because window hasn't expired
        assertNull("Release does not restore capacity", limiter.tryAcquire());
        
        sleep(400);
        
        assertNotNull("Should have reset", limiter.tryAcquire());
        limiter.close();
    }

    // =========================================================================
    // Invocation Specifics
    // =========================================================================

    @Test
    public void testInvocationReleaseDoesNotRestoreCapacity() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onAcquire(2, Duration.ofMillis(500));
        
        AsyncRateLimiter.Token t1 = limiter.tryAcquire();
        t1.release(); 
        
        assertNotNull(limiter.tryAcquire());
        assertNull("Should be at limit", limiter.tryAcquire());
        
        limiter.close();
    }

    // =========================================================================
    // Completion Specifics
    // =========================================================================

    @Test
    public void testCompletionDelaysWindowTransition() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onLease(2, Duration.ofMillis(300));
        
        AsyncRateLimiter.Token t1 = limiter.tryAcquire();
        AsyncRateLimiter.Token t2 = limiter.tryAcquire();
        
        sleep(400); // Window expires
        
        Promise<AsyncRateLimiter.Token> p3 = limiter.acquire();
        assertFalse("Should block because tokens are outstanding", p3.isDone());
        
        t1.release();
        sleep(50);
        assertFalse("Should still block, 1 token outstanding", p3.isDone());
        
        t2.release(); // 0 outstanding, triggers transition
        
        AsyncRateLimiter.Token t3 = p3.get(1, TimeUnit.SECONDS);
        assertNotNull(t3);
        
        // New window started, should have permits
        assertNotNull(limiter.tryAcquire());
        
        limiter.close();
    }

    @Test
    public void testCompletionImmediateTransitionIfReleasedBeforeWindow() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onLease(1, Duration.ofMillis(300));
        
        AsyncRateLimiter.Token t1 = limiter.tryAcquire();
        t1.release(); 
        
        sleep(400);
        
        assertNotNull(limiter.tryAcquire());
        limiter.close();
    }

    @Test
    public void testGuardWithCompletion() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onLease(1, Duration.ofMillis(300));
        
        AtomicInteger counter = new AtomicInteger(0);
        
        Promise<Void> p1 = limiter.guard(() -> {
            counter.incrementAndGet();
            return Promises.success(null);
        });
        
        p1.get(1, TimeUnit.SECONDS);
        assertEquals(1, counter.get());
        
        assertNull("Window hasn't expired", limiter.tryAcquire());
        
        sleep(400);
        
        assertNotNull(limiter.tryAcquire());
        limiter.close();
    }

    @Test
    public void testGuardExceptionReleasesToken() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onLease(1, Duration.ofMillis(300));
        
        Promise<Void> p1 = limiter.guard(() -> Promises.failure(new RuntimeException("Boom")));
        
        try {
            p1.get(1, TimeUnit.SECONDS);
            fail("Should throw");
        } catch (ExecutionException e) {
            assertEquals("Boom", e.getCause().getMessage());
        }
        
        sleep(400);
        assertNotNull(limiter.tryAcquire());
        limiter.close();
    }

    // =========================================================================
    // Common Behaviors
    // =========================================================================

    @Test
    public void testLazyStart() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onAcquire(1, Duration.ofMillis(200));
        
        sleep(300); // Sleep longer than window before first use
        
        assertNotNull("First acquisition should start window", limiter.tryAcquire());
        assertNull(limiter.tryAcquire());
        
        limiter.close();
    }

    @Test
    public void testIdempotentRelease() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onLease(1, Duration.ofMillis(300));
        
        AsyncRateLimiter.Token t1 = limiter.tryAcquire();
        t1.release();
        t1.release(); 
        t1.release();
        
        sleep(400);
        assertNotNull(limiter.tryAcquire());
        limiter.close();
    }

    @Test(expected = IllegalStateException.class)
    public void testClosePreventsAcquisition() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onAcquire(1, Duration.ofSeconds(1));
        limiter.close();
        limiter.acquire(); 
    }

    @Test
    public void testCancelPendingAcquire() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onAcquire(1, Duration.ofMillis(500));
        
        assertNotNull(limiter.tryAcquire());
        
        Promise<AsyncRateLimiter.Token> p2 = limiter.acquire();
        assertFalse(p2.isDone());
        
        p2.cancel(true);
        assertTrue(p2.isCancelled());
        
        sleep(600);
        
        assertNotNull(limiter.tryAcquire());
        limiter.close();
    }

    @Test
    public void testFairness() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onAcquire(1, Duration.ofMillis(300));
        
        assertNotNull(limiter.tryAcquire());
        
        Promise<AsyncRateLimiter.Token> p2 = limiter.acquire();
        Promise<AsyncRateLimiter.Token> p3 = limiter.acquire();
        
        sleep(400);
        
        assertTrue("p2 should get the token", p2.isDone());
        assertFalse("p3 should still wait", p3.isDone());
        
        sleep(400);
        
        assertTrue("p3 should get the token in next window", p3.isDone());
        
        limiter.close();
    }

    /*
    @Test
    public void testDiagnostics() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.byInvocation(5, Duration.ofMillis(500));
        FixedWindowRateLimiter impl = (FixedWindowRateLimiter) limiter;
        
        assertEquals(Duration.ofMillis(500), impl.window());
        long w1 = impl.currentWindowId();
        
        limiter.tryAcquire();
        assertEquals(4, limiter.availablePermits());
        
        sleep(600);
        limiter.tryAcquire();
        
        long w2 = impl.currentWindowId();
        assertTrue("Window ID should increment", w2 > w1);
        
        limiter.close();
    }

    @Test
    public void testQueueLength() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.byInvocation(1, Duration.ofMillis(500));
        limiter.tryAcquire();
        
        assertEquals(0, limiter.getQueueLength());
        
        limiter.acquire();
        limiter.acquire();
        
        assertEquals(2, limiter.getQueueLength());
        
        limiter.close();
    }
    */

    @Test
    public void testTokenDeadlineNanos() throws Exception {
        AsyncRateLimiter limiter = AsyncRateLimiter.onAcquire(1, Duration.ofMillis(500));
        
        long before = System.nanoTime();
        AsyncRateLimiter.Token t = limiter.tryAcquire();
        long after = System.nanoTime();
        
        long expectedMin = before + TimeUnit.MILLISECONDS.toNanos(400);
        long expectedMax = after + TimeUnit.MILLISECONDS.toNanos(600);
        
        assertTrue(t.deadlineNanos() >= expectedMin);
        assertTrue(t.deadlineNanos() <= expectedMax);
        
        limiter.close();
    }
}