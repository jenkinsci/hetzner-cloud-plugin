/*
 *     Copyright 2021 https://dnation.cloud
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package cloud.dnation.jenkins.plugins.hetzner;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CreationBackoffTest {
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final CreationBackoff backoff = new CreationBackoff(now::get);

    @Test
    void notActiveBeforeAnyFailure() {
        assertFalse(backoff.isActive());
        assertEquals(0, backoff.getFailures());
    }

    @Test
    void delayDoublesUpToFifteenMinutes() {
        final long[] minutes = {1, 2, 4, 8, 15, 15};
        for (long expected : minutes) {
            assertEquals(Duration.ofMinutes(expected), backoff.recordFailure());
        }
        assertEquals(minutes.length, backoff.getFailures());
    }

    @Test
    void activeUntilTheDelayHasPassed() {
        backoff.recordFailure();
        backoff.recordFailure();
        assertTrue(backoff.isActive());
        now.addAndGet(Duration.ofMinutes(2).toMillis() - 1);
        assertTrue(backoff.isActive());
        now.addAndGet(1);
        assertFalse(backoff.isActive());
    }

    @Test
    void successResetsTheDelay() {
        backoff.recordFailure();
        backoff.recordFailure();
        backoff.recordSuccess();
        assertFalse(backoff.isActive());
        assertEquals(0, backoff.getFailures());
        assertEquals(Duration.ofMinutes(1), backoff.recordFailure());
    }
}
