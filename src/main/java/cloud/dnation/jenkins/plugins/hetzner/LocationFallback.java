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

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Tries the locations of a template in order and remembers, per location, when Hetzner had no
 * capacity there, so that later creations start with a location that is more likely to work.
 */
@Slf4j
final class LocationFallback {
    static final Set<String> NO_CAPACITY_CODES = Set.of("resource_unavailable", "placement_error");

    private final LongSupplier clock;
    private final Map<String, CreationBackoff> backoffs = new HashMap<>();

    LocationFallback() {
        this(System::currentTimeMillis);
    }

    LocationFallback(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * @return configured locations, with the ones that recently had no capacity moved to the end
     */
    synchronized List<String> order(List<String> configured) {
        final Map<Boolean, List<String>> byBackoff = configured.stream()
                .collect(Collectors.partitioningBy(this::isBackedOff));
        final List<String> ordered = new ArrayList<>(byBackoff.get(false));
        ordered.addAll(byBackoff.get(true));
        return ordered;
    }

    <T> T run(List<String> candidates, Attempt<T> attempt) {
        for (int i = 0; i < candidates.size(); i++) {
            final String location = candidates.get(i);
            try {
                final T result = attempt.create(location);
                backoff(location).recordSuccess();
                return result;
            } catch (ServerCreationException e) {
                if (!isNoCapacity(e)) {
                    throw e;
                }
                backoff(location).recordFailure();
                if (i + 1 < candidates.size()) {
                    log.info("No capacity in {} ({}), trying {}", location, e.getErrorCode(), candidates.get(i + 1));
                } else if (candidates.size() == 1) {
                    throw e;
                } else {
                    throw new ServerCreationException(e.getErrorCode(),
                            "No capacity in any of locations " + candidates + ": " + e.getMessage(), e);
                }
            }
        }
        throw new IllegalArgumentException("No location to create the server in");
    }

    private static boolean isNoCapacity(ServerCreationException e) {
        return e.getErrorCode() != null && NO_CAPACITY_CODES.contains(e.getErrorCode());
    }

    private synchronized boolean isBackedOff(String location) {
        final CreationBackoff backoff = backoffs.get(location);
        return backoff != null && backoff.isActive();
    }

    private synchronized CreationBackoff backoff(String location) {
        return backoffs.computeIfAbsent(location, l -> new CreationBackoff(clock));
    }

    @FunctionalInterface
    interface Attempt<T> {
        T create(String location);
    }
}
