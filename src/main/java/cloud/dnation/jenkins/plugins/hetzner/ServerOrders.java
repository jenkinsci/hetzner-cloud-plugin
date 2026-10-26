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

import cloud.dnation.hetznerclient.ServerDetail;

import jenkins.model.Jenkins;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Servers that a cloud has ordered and that a server listing may not show yet, so that the instance
 * cap holds against them. See <a href="https://github.com/jenkinsci/hetzner-cloud-plugin/issues/85">
 * issue #85</a>.
 * <p>
 * A listing is a snapshot that can be older than the decision based on it. Every decision therefore
 * uses a {@link Listing}, which is opened before the servers are fetched and closed when the decision
 * is done. An {@link Order} is kept by server name. A listing that shows that name in a state of
 * {@link HetznerConstants#RUNNABLE_STATE_SET} counts the server itself. For any other listing, also one
 * that shows the server in another state, the order counts
 * <ul>
 * <li>while it is open: the create call runs, or the plugin still waits for the create action and its
 * follow-up actions, like starting the server. A server can be listed as {@code off} in that time, after
 * it has been listed as {@code initializing}. An open order is never dropped,</li>
 * <li>if it ended after the listing was started, however it ended,</li>
 * <li>for {@link #LISTING_GRACE} after the server has been started, unless a listing had already shown it
 * as runnable when this listing was started,</li>
 * <li>for {@link #LISTING_GRACE} after it ended with an unknown outcome, unless a listing had already
 * shown the server as {@code running} when this listing was started.</li>
 * </ul>
 * A failed order, where the API has refused the server for good or reports the action that creates or starts it as
 * failed, gets no grace period: listings started after it show the real state. An order whose create call
 * was never started is removed at once.
 * <p>
 * The outcome is unknown when the create call may have succeeded without the plugin learning it
 * ({@link UncertainServerCreationException}), when an action could not be observed to its end, for
 * example because polling it failed or timed out, and when another action than those two has failed, like
 * the attachment of a volume. The start of the server can then still go on. The order is
 * retained for a bounded time only, so this does not exclude an exceeded cap: a server that appears or
 * starts after the period is not held for. This can happen again with every further order, so the excess
 * is not limited to one server. The API offers nothing to decide this: the create request has no
 * idempotency key and cannot be looked up, and a listing without the name proves nothing, because the
 * API can still complete the request later. Only an unlimited reservation would exclude it, which could
 * block capacity for a server that never appears.
 * <p>
 * A listing selects the servers by a label with the name of the cloud, so the servers belong to that
 * name and not to a {@link HetznerCloud} object. Saving the configuration form, a configuration reload
 * and {@code Jenkins.reload()} replace the object while servers are being created. All objects with the
 * same name in one Jenkins instance therefore share one tracker, see {@link #of(Jenkins, String)}. This
 * also holds for a cloud that is deleted and created again. A renamed cloud does not list the servers
 * that were created under its old name, so it counts neither them nor their orders. A tracker is kept for
 * every name that has been used, as long as the controller lives.
 * <p>
 * All methods are thread-safe and none of them calls the API. The state is kept in memory only.
 */
final class ServerOrders {
    /**
     * How long an ended order counts without a listing that settles it. After that a server that is missing
     * from new listings is no longer held for.
     */
    static final Duration LISTING_GRACE = Duration.ofMinutes(1);

    /**
     * The key is weak, so that the trackers go away with their Jenkins instance. No value refers to it.
     */
    private static final Map<Jenkins, Map<String, ServerOrders>> REGISTRY = new WeakHashMap<>();

    private final LongSupplier clock;
    private final Map<String, Order> orders = new HashMap<>();
    private final Set<Listing> openListings = new HashSet<>();
    /**
     * Orders the events. The clock cannot do that, two events can happen in the same millisecond.
     */
    private long sequence;

    ServerOrders() {
        // monotonic, a change of the system time must not change the grace period
        this(() -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }

    /**
     * @param clock monotonic time in milliseconds, only differences between its readings are used
     */
    ServerOrders(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * @return the tracker for the cloud with this name, the same one for every call
     */
    static ServerOrders of(Jenkins jenkins, String cloudName) {
        synchronized (REGISTRY) {
            return REGISTRY.computeIfAbsent(jenkins, key -> new HashMap<>())
                    .computeIfAbsent(cloudName, key -> new ServerOrders());
        }
    }

    /**
     * Open a listing. Call this before the servers are fetched.
     */
    synchronized Listing startListing() {
        dropSettledOrders();
        final Listing listing = new Listing(++sequence, clock.getAsLong());
        openListings.add(listing);
        return listing;
    }

    /**
     * @return number of open orders
     */
    synchronized int pendingCount() {
        return (int) orders.values().stream().filter(Order::isPending).count();
    }

    synchronized int openListingCount() {
        return openListings.size();
    }

    synchronized int trackedCount() {
        return orders.size();
    }

    private void dropSettledOrders() {
        final long now = clock.getAsLong();
        orders.values().removeIf(order -> !order.isPending()
                && (order.failed || order.settledAt() > 0 || !order.inGracePeriod(now))
                && openListings.stream().noneMatch(order::countsFor));
    }

    /**
     * The servers of one {@code provision()} call.
     */
    final class Listing implements AutoCloseable {
        private final long startedAt;
        private final long startTime;
        private final Set<String> runnableNames = new HashSet<>();
        private int running;

        private Listing(long startedAt, long startTime) {
            this.startedAt = startedAt;
            this.startTime = startTime;
        }

        /**
         * Store the fetched servers.
         */
        void record(List<ServerDetail> servers) {
            synchronized (ServerOrders.this) {
                final long now = ++sequence;
                for (ServerDetail server : servers) {
                    if (!HetznerConstants.RUNNABLE_STATE_SET.contains(server.getStatus())) {
                        continue;
                    }
                    running++;
                    runnableNames.add(server.getName());
                    final Order order = orders.get(server.getName());
                    if (order != null) {
                        order.seen(now, server.getStatus());
                    }
                }
            }
        }

        /**
         * Decide about one more server and reserve its capacity in the same step.
         *
         * @return the order, or {@code null} if the cap does not allow another server
         */
        Order tryReserve(String serverName, int cap) {
            synchronized (ServerOrders.this) {
                if (running + outstanding() >= cap) {
                    return null;
                }
                final Order order = new Order(serverName);
                orders.put(serverName, order);
                return order;
            }
        }

        int getRunning() {
            synchronized (ServerOrders.this) {
                return running;
            }
        }

        /**
         * @return number of orders that use capacity in addition to the listed servers
         */
        int outstanding() {
            synchronized (ServerOrders.this) {
                return (int) orders.values().stream()
                        .filter(order -> !runnableNames.contains(order.serverName) && order.countsFor(this))
                        .count();
            }
        }

        @Override
        public void close() {
            synchronized (ServerOrders.this) {
                if (openListings.remove(this)) {
                    dropSettledOrders();
                }
            }
        }
    }

    /**
     * One server, from the decision to create it. The first of {@link #created()},
     * {@link #outcomeUnknown()} and {@link #release()} ends the order, later calls have no effect.
     */
    final class Order {
        private final String serverName;
        private boolean createStarted;
        private boolean failed;
        /** Position of the end of the order, 0 while it is open. */
        private long endedAt;
        private long endedTime;
        /** Whether the create call or an action ended without telling its outcome. */
        private boolean unknown;
        /** Position of the first listing result that showed the server as runnable, 0 if none did. */
        private long seenAt;
        /** Position of the first listing result that showed the server as running, 0 if none did. */
        private long runningAt;

        private Order(String serverName) {
            this.serverName = serverName;
        }

        /**
         * The create call is about to start, from now on the server may exist.
         */
        void createStarted() {
            synchronized (ServerOrders.this) {
                createStarted = true;
            }
        }

        /**
         * The plugin does not wait for the server any more, which may exist: the create action and all
         * follow-up actions have ended successfully, or the outcome is unknown.
         */
        void created() {
            synchronized (ServerOrders.this) {
                if (isPending() && orders.get(serverName) == this) {
                    end();
                }
            }
        }

        /**
         * The create call or an action ended without telling whether the server exists or gets started.
         * The order is counted like a started server, for {@link #LISTING_GRACE} at most, but only a
         * listing that shows the server as running settles it: a server that is still booting can be
         * listed as {@code off} again.
         */
        void outcomeUnknown() {
            synchronized (ServerOrders.this) {
                if (isPending()) {
                    unknown = true;
                    created();
                }
            }
        }

        /**
         * The order ends without a started server: the API has refused the create call or reports the
         * action that creates or starts the server as failed, or the create call was never started.
         */
        void release() {
            synchronized (ServerOrders.this) {
                if (!isPending()) {
                    return;
                }
                if (createStarted) {
                    failed = true;
                    end();
                    dropSettledOrders();
                } else {
                    orders.remove(serverName, this);
                }
            }
        }

        private void seen(long position, String status) {
            if (seenAt == 0) {
                seenAt = position;
            }
            if (runningAt == 0 && "running".equals(status)) {
                runningAt = position;
            }
        }

        /** Position from which listings are trusted to tell whether the server exists, 0 if not yet. */
        private long settledAt() {
            return unknown ? runningAt : seenAt;
        }

        private void end() {
            // the callers hold this lock already, repeated here because SpotBugs does not see that
            synchronized (ServerOrders.this) {
                endedAt = ++sequence;
                endedTime = clock.getAsLong();
            }
        }

        private boolean isPending() {
            return endedAt == 0;
        }

        private boolean inGracePeriod(long time) {
            return time - endedTime < LISTING_GRACE.toMillis();
        }

        private boolean countsFor(Listing listing) {
            if (isPending() || endedAt > listing.startedAt) {
                return true;
            }
            final boolean settledBefore = settledAt() > 0 && settledAt() < listing.startedAt;
            return !failed && !settledBefore && inGracePeriod(listing.startTime);
        }
    }
}
