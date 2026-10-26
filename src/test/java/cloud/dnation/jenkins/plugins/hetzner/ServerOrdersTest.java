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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerOrdersTest {
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final ServerOrders orders = new ServerOrders(now::get);

    @Test
    void oneListingCanOrderUpToTheCap() {
        try (ServerOrders.Listing listing = listing(server("a", "running"), server("off", "off"))) {
            assertNotNull(listing.tryReserve("b", 3));
            assertNotNull(listing.tryReserve("c", 3));
            assertNull(listing.tryReserve("d", 3));
        }
    }

    @Test
    void overlappingListingsShareTheOrders() {
        try (ServerOrders.Listing first = listing(); ServerOrders.Listing second = listing()) {
            assertNotNull(first.tryReserve("a", 1));
            assertNull(second.tryReserve("b", 1));
        }
    }

    @Test
    void orderCreatedAfterAListingStartedStillCountsForIt() {
        final ServerOrders.Order order = order("a");
        try (ServerOrders.Listing stale = listing()) {
            order.created();
            now.addAndGet(ServerOrders.LISTING_GRACE.toMillis() * 10);

            assertNull(stale.tryReserve("b", 1));
        }
    }

    @Test
    void newerListingThatShowsTheServerDoesNotDropItForAnOlderOne() {
        final ServerOrders.Order order = order("a");
        try (ServerOrders.Listing older = listing()) {
            order.created();
            try (ServerOrders.Listing newer = listing(server("a", "initializing"))) {
                assertNull(newer.tryReserve("b", 1));
            }
            assertNull(older.tryReserve("b", 1));
        }
        assertEquals(0, orders.trackedCount(), "no listing needs the order any more");
    }

    @Test
    void serverListedWhileStillOnOrderCountsOnce() {
        order("a");
        try (ServerOrders.Listing listing = listing(server("a", "initializing"))) {
            assertNotNull(listing.tryReserve("b", 2));
            assertNull(listing.tryReserve("c", 2));
        }
    }

    @Test
    void createdServerCountsOnceWhenItIsListed() {
        order("a").created();
        try (ServerOrders.Listing listing = listing(server("a", "running"))) {
            assertNotNull(listing.tryReserve("b", 2));
            assertNull(listing.tryReserve("c", 2));
        }
    }

    @Test
    void createdServerThatIsNotListedYetCountsUntilTheGracePeriodEnds() {
        order("a").created();
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis() - 1);
        try (ServerOrders.Listing listing = listing()) {
            assertNull(listing.tryReserve("b", 1));
        }
        now.addAndGet(1);
        try (ServerOrders.Listing listing = listing()) {
            assertNotNull(listing.tryReserve("b", 1));
        }
        assertEquals(1, orders.trackedCount(), "only the new order is left");
    }

    @Test
    void gracePeriodIsMeasuredWhenTheListingStarts() {
        order("a").created();
        try (ServerOrders.Listing slow = listing()) {
            now.addAndGet(ServerOrders.LISTING_GRACE.toMillis() * 2);
            listing().close();

            assertNull(slow.tryReserve("b", 1));
        }
    }

    @Test
    void listingStartedBeforeTheServerWasSeenStillCountsTheOrder() {
        order("a").created();
        try (ServerOrders.Listing delayed = listing()) {
            listing(server("a", "initializing")).close();

            assertNull(delayed.tryReserve("b", 1));
        }
    }

    @Test
    void serverThatWasSeenAndIsGoneFreesItsCapacityAtOnce() {
        order("a").created();
        listing(server("a", "running")).close();
        try (ServerOrders.Listing listing = listing()) {
            assertNotNull(listing.tryReserve("b", 1));
        }
    }

    @Test
    void releasedOrderFreesItsCapacityExactlyOnce() {
        final ServerOrders.Order failed = order("a");
        order("b");
        failed.release();
        failed.release();
        failed.created();

        assertEquals(1, orders.pendingCount());
        try (ServerOrders.Listing listing = listing()) {
            assertNotNull(listing.tryReserve("c", 2));
            assertNull(listing.tryReserve("d", 2));
        }
    }

    @Test
    void releaseAfterCreationKeepsTheServerCounted() {
        final ServerOrders.Order order = order("a");
        order.created();
        order.release();

        try (ServerOrders.Listing listing = listing()) {
            assertNull(listing.tryReserve("b", 1));
        }
    }

    @Test
    void failedCreateCallCountsForOlderListingsOnly() {
        final ServerOrders.Order order = order("a");
        order.createStarted();
        try (ServerOrders.Listing older = listing()) {
            order.release();

            try (ServerOrders.Listing newer = listing()) {
                assertNotNull(newer.tryReserve("b", 1), "no grace period after a failed call");
            }
            assertNull(older.tryReserve("c", 2), "a and b");
            assertEquals(2, orders.trackedCount());
        }
        assertEquals(1, orders.trackedCount(), "only b is left");
    }

    @Test
    void failedCreateCallThatNoListingNeedsIsDroppedAtOnce() {
        final ServerOrders.Order order = order("a");
        order.createStarted();
        order.release();
        order.created();

        assertEquals(0, orders.trackedCount());
    }

    @Test
    void orderWithoutACreateCallIsRemovedAtOnce() {
        final ServerOrders.Order order = order("a");
        try (ServerOrders.Listing older = listing()) {
            order.release();

            assertNotNull(older.tryReserve("b", 1));
        }
    }

    @Test
    void serverListedAsOffIsNotTakenAsSeen() {
        order("a").created();
        listing(server("a", "off")).close();

        try (ServerOrders.Listing listing = listing()) {
            assertNull(listing.tryReserve("b", 1));
        }
    }

    @Test
    void serverListedAsOffCountsOnceWhileOnOrder() {
        order("a");
        try (ServerOrders.Listing listing = listing(server("a", "off"))) {
            assertNotNull(listing.tryReserve("b", 2));
            assertNull(listing.tryReserve("c", 2));
        }
    }

    @Test
    void openOrderIsKeptAfterTheServerWasListedAsRunnable() {
        order("a");
        listing(server("a", "initializing")).close();
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis() * 3);

        try (ServerOrders.Listing listing = listing(server("a", "off"))) {
            assertNull(listing.tryReserve("b", 1));
        }
        assertEquals(1, orders.trackedCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"initializing", "starting"})
    void unknownOrderSeenBootingBeforeTheOutcomeStaysProtected(String status) {
        final ServerOrders.Order order = order("a");
        order.createStarted();
        listing(server("a", status)).close();
        order.outcomeUnknown();

        try (ServerOrders.Listing off = listing(server("a", "off"))) {
            assertNull(off.tryReserve("b", 1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"initializing", "starting"})
    void unknownOrderSeenBootingAfterTheOutcomeStaysProtected(String status) {
        final ServerOrders.Order order = order("a");
        order.createStarted();
        order.outcomeUnknown();
        try (ServerOrders.Listing booting = listing(server("a", status))) {
            assertNotNull(booting.tryReserve("b", 2), "the listed server counts once");
            assertNull(booting.tryReserve("c", 2));
        }
        try (ServerOrders.Listing off = listing(server("a", "off"))) {
            assertNull(off.tryReserve("c", 2), "a and b");
        }
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        try (ServerOrders.Listing off = listing(server("a", "off"))) {
            assertNotNull(off.tryReserve("c", 2), "the grace period is over");
        }
    }

    @Test
    void unknownOrderSeenRunningIsSettled() {
        final ServerOrders.Order order = order("a");
        order.createStarted();
        listing(server("a", "running")).close();
        order.outcomeUnknown();

        try (ServerOrders.Listing gone = listing()) {
            assertNotNull(gone.tryReserve("b", 1));
        }
    }

    @Test
    void closedListingIsNotKept() {
        final ServerOrders.Listing failed = orders.startListing();
        assertEquals(1, orders.openListingCount());
        failed.close();
        failed.close();

        assertEquals(0, orders.openListingCount());
    }

    @Test
    void defaultClockDoesNotFollowTheSystemTime() throws Exception {
        final Field field = ServerOrders.class.getDeclaredField("clock");
        field.setAccessible(true);
        final long reading = ((LongSupplier) field.get(new ServerOrders())).getAsLong();
        final long monotonic = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());

        assertTrue(Math.abs(monotonic - reading) < TimeUnit.MINUTES.toMillis(1),
                "expected a reading of System.nanoTime(), but got " + reading);
    }

    @Test
    void firstSightingAsRunningSettlesAnUnknownOrder() {
        // keeps the order tracked until the end of the test
        try (ServerOrders.Listing oldest = listing()) {
            final ServerOrders.Order order = order("a");
            order.createStarted();
            order.outcomeUnknown();
            listing(server("a", "running")).close();
            try (ServerOrders.Listing between = listing()) {
                listing(server("a", "running")).close();

                assertNotNull(between.tryReserve("b", 1), "the server has been seen before and is gone");
            }
        }
    }

    @Test
    void failedOrderThatAnOlderListingKeepsDoesNotCountForANewerOne() {
        try (ServerOrders.Listing older = listing()) {
            final ServerOrders.Order order = order("a");
            order.createStarted();
            order.release();
            try (ServerOrders.Listing newer = listing()) {
                final ServerOrders.Order next = newer.tryReserve("b", 1);
                assertNotNull(next);
                // without it, only the old order can fill the cap for the older listing
                next.release();
            }
            assertEquals(1, orders.trackedCount(), "the older listing needs the order");
            assertNull(older.tryReserve("c", 1));
        }
    }

    @Test
    void sightingAfterAListingStartedDoesNotSettleTheOrderForIt() {
        order("a").created();
        try (ServerOrders.Listing older = listing()) {
            listing(server("a", "running")).close();

            assertNull(older.tryReserve("b", 1), "its servers were fetched before the server was seen");
        }
    }

    @Test
    void expiredOrderThatAnOlderListingKeepsDoesNotCountForANewerOne() {
        try (ServerOrders.Listing older = listing()) {
            order("a").created();
            now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
            try (ServerOrders.Listing newer = listing()) {
                final ServerOrders.Order next = newer.tryReserve("b", 1);
                assertNotNull(next);
                // without it, only the old order can fill the cap for the older listing
                next.release();
            }
            assertEquals(1, orders.trackedCount(), "the older listing needs the order");
            assertNull(older.tryReserve("c", 1));
        }
    }

    private ServerOrders.Order order(String name) {
        try (ServerOrders.Listing listing = listing()) {
            final ServerOrders.Order order = listing.tryReserve(name, Integer.MAX_VALUE);
            assertNotNull(order);
            return order;
        }
    }

    private ServerOrders.Listing listing(ServerDetail... servers) {
        final ServerOrders.Listing listing = orders.startListing();
        listing.record(new ArrayList<>(List.of(servers)));
        return listing;
    }

    private static ServerDetail server(String name, String status) {
        final ServerDetail detail = new ServerDetail();
        detail.setName(name);
        detail.setStatus(status);
        return detail;
    }
}
