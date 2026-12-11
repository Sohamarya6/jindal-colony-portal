package com.jindal.portal.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class LoginThrottleTest {
    private static final long WINDOW = 15 * 60 * 1000L;
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final LoginThrottle throttle = new LoginThrottle(5, 20, WINDOW, now::get);

    private void fail(String address, String code, int times) {
        for (int i = 0; i < times; i++) throttle.failed(address, code);
    }

    @Test
    public void fifthFailureLocksThatCodeFromThatAddressForTheWindow() {
        fail("10.0.0.1", "1001", 4);
        assertEquals(0, throttle.retryAfterSeconds("10.0.0.1", "1001"));
        fail("10.0.0.1", "1001", 1);
        assertEquals(WINDOW / 1000, throttle.retryAfterSeconds("10.0.0.1", "1001"));

        now.addAndGet(WINDOW - 1000);
        assertEquals(1, throttle.retryAfterSeconds("10.0.0.1", "1001"));
        now.addAndGet(1000);
        assertEquals(0, throttle.retryAfterSeconds("10.0.0.1", "1001"));
    }

    @Test
    public void codeCaseDoesNotBypassTheLimit() {
        fail("10.0.0.1", "ABC", 3);
        fail("10.0.0.1", "abc", 2);
        assertTrue(throttle.retryAfterSeconds("10.0.0.1", "Abc") > 0);
    }

    @Test
    public void otherAddressOrOtherCodeIsNotLocked() {
        fail("10.0.0.1", "1001", 5);
        assertEquals("the real employee on another machine", 0, throttle.retryAfterSeconds("10.0.0.2", "1001"));
        assertEquals("another code from the same address", 0, throttle.retryAfterSeconds("10.0.0.1", "1002"));
    }

    @Test
    public void twentyFailuresFromOneAddressLockEveryCodeFromIt() {
        for (int i = 0; i < 20; i++) throttle.failed("10.0.0.9", "code" + i);
        assertTrue(throttle.retryAfterSeconds("10.0.0.9", "never-tried") > 0);
        assertEquals(0, throttle.retryAfterSeconds("10.0.0.8", "never-tried"));
    }

    @Test
    public void successClearsTheCodeCounter() {
        fail("10.0.0.1", "1001", 4);
        throttle.succeeded("10.0.0.1", "1001");
        fail("10.0.0.1", "1001", 4);
        assertEquals(0, throttle.retryAfterSeconds("10.0.0.1", "1001"));
    }
}
