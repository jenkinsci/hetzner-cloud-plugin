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

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Backoff for a server template after a failed server creation.
 * <p>
 * Each failure in a row doubles the pause (1, 2, 4, 8 minutes, then 15 minutes at most), and a
 * successful creation resets it. While the pause lasts, the cloud does not offer the template, so it
 * does not call the API for it on every provisioning cycle, and another template for the same label
 * can be used instead. The state is kept in memory only.
 * <p>
 * {@link HetznerCloud} uses the same delays for the whole cloud after a failed server listing.
 */
final class CreationBackoff {
    static final Duration INITIAL_DELAY = Duration.ofMinutes(1);
    static final Duration MAX_DELAY = Duration.ofMinutes(15);

    private final LongSupplier clock;
    private int failures;
    private long until;

    CreationBackoff() {
        this(System::currentTimeMillis);
    }

    CreationBackoff(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * Record a failed creation and start the next pause.
     *
     * @return length of the pause that starts now
     */
    synchronized Duration recordFailure() {
        failures++;
        final long delay = Math.min(MAX_DELAY.toMillis(), INITIAL_DELAY.toMillis() << Math.min(failures - 1, 10));
        until = clock.getAsLong() + delay;
        return Duration.ofMillis(delay);
    }

    /**
     * Record a successful creation, which ends any pause and resets the delay.
     */
    synchronized void recordSuccess() {
        failures = 0;
        until = 0;
    }

    /**
     * @return {@code true} while the template should not be used for new servers
     */
    synchronized boolean isActive() {
        return clock.getAsLong() < until;
    }

    /**
     * @return number of failed creations in a row
     */
    synchronized int getFailures() {
        return failures;
    }
}
