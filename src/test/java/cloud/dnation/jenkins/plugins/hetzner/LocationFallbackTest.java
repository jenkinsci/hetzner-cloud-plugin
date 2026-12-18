/*
 *     Copyright 2026 https://dnation.cloud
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocationFallbackTest {
    private static final List<String> ALL = List.of("fsn1", "nbg1", "hel1");
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final LocationFallback fallback = new LocationFallback(now::get);
    private final List<String> calls = new ArrayList<>();

    private LocationFallback.Attempt<String> attempt(Map<String, RuntimeException> failures) {
        return location -> {
            calls.add(location);
            final RuntimeException failure = failures.get(location);
            if (failure != null) {
                throw failure;
            }
            return "created in " + location;
        };
    }

    private static ServerCreationException error(String code) {
        return new ServerCreationException(code, "Hetzner API error creating server: code=" + code);
    }

    private void failEverywhere(List<String> locations) {
        final Map<String, RuntimeException> failures = new HashMap<>();
        locations.forEach(l -> failures.put(l, error("resource_unavailable")));
        assertThrows(ServerCreationException.class, () -> fallback.run(locations, attempt(failures)));
    }

    @Test
    void ordersConfiguredLocationsWhenNoneBackedOff() {
        assertEquals(ALL, fallback.order(ALL));
    }

    @Test
    void movesBackedOffLocationToTheEnd() {
        fallback.run(ALL, attempt(Map.of("fsn1", error("resource_unavailable"))));
        assertEquals(List.of("nbg1", "hel1", "fsn1"), fallback.order(ALL));
    }

    @Test
    void backedOffLocationReturnsAfterDelay() {
        fallback.run(ALL, attempt(Map.of("fsn1", error("resource_unavailable"))));
        now.addAndGet(61_000);
        assertEquals(ALL, fallback.order(ALL));
    }

    @Test
    void allBackedOffStillReturnsAll() {
        failEverywhere(ALL);
        assertEquals(ALL, fallback.order(ALL));
    }

    @Test
    void fallsBackOnNoCapacityCodes() {
        final String result = fallback.run(ALL, attempt(Map.of(
                "fsn1", error("resource_unavailable"),
                "nbg1", error("placement_error"))));
        assertEquals("created in hel1", result);
        assertEquals(ALL, calls);
    }

    @Test
    void doesNotFallBackOnOtherCodes() {
        final ServerCreationException rateLimited = error("rate_limit_exceeded");
        final ServerCreationException thrown = assertThrows(ServerCreationException.class,
                () -> fallback.run(ALL, attempt(Map.of("fsn1", rateLimited))));
        assertSame(rateLimited, thrown);
        assertEquals(List.of("fsn1"), calls);
    }

    @Test
    void nullErrorCodeDoesNotFallBack() {
        final ServerCreationException noCode = error(null);
        final ServerCreationException thrown = assertThrows(ServerCreationException.class,
                () -> fallback.run(ALL, attempt(Map.of("fsn1", noCode))));
        assertSame(noCode, thrown);
        assertEquals(List.of("fsn1"), calls);
    }

    @Test
    void doesNotFallBackOnOtherRuntimeExceptions() {
        final IllegalStateException other = new IllegalStateException("ssh key lookup failed");
        final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> fallback.run(ALL, attempt(Map.of("fsn1", other))));
        assertSame(other, thrown);
        assertEquals(List.of("fsn1"), calls);
    }

    @Test
    void singleLocationRethrowsOriginalException() {
        final ServerCreationException noCapacity = error("resource_unavailable");
        final ServerCreationException thrown = assertThrows(ServerCreationException.class,
                () -> fallback.run(List.of("fsn1"), attempt(Map.of("fsn1", noCapacity))));
        assertSame(noCapacity, thrown);
    }

    @Test
    void allLocationsFailedListsThem() {
        final ServerCreationException lastFailure = error("resource_unavailable");
        final ServerCreationException thrown = assertThrows(ServerCreationException.class,
                () -> fallback.run(List.of("fsn1", "nbg1"), attempt(Map.of(
                        "fsn1", error("resource_unavailable"),
                        "nbg1", lastFailure))));
        assertTrue(thrown.getMessage().contains("[fsn1, nbg1]"), thrown.getMessage());
        assertEquals("resource_unavailable", thrown.getErrorCode());
        assertSame(lastFailure, thrown.getCause());
    }

    @Test
    void successResetsLocationBackoff() {
        fallback.run(ALL, attempt(Map.of("fsn1", error("resource_unavailable"))));
        now.addAndGet(61_000);
        fallback.run(ALL, attempt(Map.of()));
        fallback.run(ALL, attempt(Map.of("fsn1", error("resource_unavailable"))));
        now.addAndGet(61_000);
        assertEquals(ALL, fallback.order(ALL));
    }
}
