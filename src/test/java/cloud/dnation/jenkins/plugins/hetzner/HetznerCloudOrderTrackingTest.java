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

import cloud.dnation.hetznerclient.ActionDetail;
import cloud.dnation.hetznerclient.ServerDetail;
import cloud.dnation.hetznerclient.SshKeyDetail;
import cloud.dnation.jenkins.plugins.hetzner.launcher.AbstractHetznerSshConnector;
import cloud.dnation.jenkins.plugins.hetzner.launcher.HetznerServerComputerLauncher;
import com.google.common.collect.Lists;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.slaves.Cloud;
import hudson.slaves.CloudProvisioningListener;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.slaves.SlaveComputer;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * How {@link HetznerCloud} takes, keeps and releases the orders that count against its cap.
 */
@WithJenkins
class HetznerCloudOrderTrackingTest {
    private static final long CREATE_ACTION = 1;
    private static final long START_ACTION = 2;
    private static final long ATTACH_ACTION = 3;

    private final HetznerCloudResourceManager rsrcMgr = mock(HetznerCloudResourceManager.class);
    private final AbstractHetznerSshConnector connector = mock(AbstractHetznerSshConnector.class);
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final ServerOrders orders = new ServerOrders(now::get);
    private final List<ServerDetail> servers = new ArrayList<>();
    /** Whether a listing shows a server as soon as it has been created. */
    private final AtomicBoolean listCreatedServers = new AtomicBoolean(true);
    private final AtomicBoolean failCreate = new AtomicBoolean();
    /** Changes the answer of a create call. */
    private final AtomicReference<Consumer<HetznerServerInfo>> spoilInfo = new AtomicReference<>(info -> { });
    private final AtomicReference<String> createdStatus = new AtomicReference<>("initializing");
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private JenkinsRule jenkins;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        jenkins = rule;
        when(rsrcMgr.fetchAllServers(anyString())).thenAnswer(in -> listServers());
        when(rsrcMgr.createServer(any())).thenAnswer(in -> {
            if (failCreate.get()) {
                throw new IllegalStateException("no server for you");
            }
            final HetznerServerAgent agent = in.getArgument(0);
            final ServerDetail detail = server(agent.getNodeName());
            detail.setStatus(createdStatus.get());
            if (listCreatedServers.get()) {
                synchronized (servers) {
                    servers.add(detail);
                }
            }
            final HetznerServerInfo info = createdInfo(detail);
            spoilInfo.get().accept(info);
            return info;
        });
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void oneCallOrdersUpToTheCap() {
        servers.add(server("existing"));

        assertEquals(2, finish(cloudWithCap(3).provision(state(20), 20)));
    }

    @Test
    void overlappingCallsShareTheCap() throws Exception {
        final CyclicBarrier bothListed = new CyclicBarrier(2);
        when(rsrcMgr.fetchAllServers(anyString())).thenAnswer(in -> {
            final List<ServerDetail> snapshot = listServers();
            bothListed.await(60, TimeUnit.SECONDS);
            return snapshot;
        });
        final HetznerCloud cloud = cloudWithCap(3);

        final Future<Collection<PlannedNode>> first = pool.submit(() -> cloud.provision(state(3), 3));
        final Future<Collection<PlannedNode>> second = pool.submit(() -> cloud.provision(state(3), 3));

        assertEquals(3, first.get(60, TimeUnit.SECONDS).size() + second.get(60, TimeUnit.SECONDS).size());
    }

    @Test
    void createdServerCountsOnceWhenListed() {
        final HetznerCloud cloud = cloudWithCap(2);
        assertEquals(1, finish(cloud.provision(state(1), 1)));

        assertEquals(1, finish(cloud.provision(state(5), 5)));
    }

    @Test
    void createdServerThatIsNotListedCountsUntilTheGracePeriodEnds() {
        listCreatedServers.set(false);
        final HetznerCloud cloud = cloudWithCap(1);
        assertEquals(1, finish(cloud.provision(state(1), 1)));

        assertEquals(0, cloud.provision(state(1), 1).size());
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, finish(cloud.provision(state(1), 1)));
    }

    @Test
    void wholeCapIsUsableAgainAfterTheServersAreGone() {
        final HetznerCloud cloud = cloudWithCap(2);
        assertEquals(2, finish(cloud.provision(state(2), 2)));
        assertEquals(0, cloud.provision(state(2), 2).size());

        synchronized (servers) {
            servers.clear();
        }

        assertEquals(2, finish(cloud.provision(state(2), 2)));
        assertEquals(0, orders.openListingCount());
    }

    @Test
    void failedCreationReleasesTheOrder() {
        failCreate.set(true);
        final HetznerCloud cloud = cloudWithCap(1);
        assertEquals(1, finish(cloud.provision(state(1), 1)));

        assertEquals(0, orders.trackedCount());
        failCreate.set(false);
        assertEquals(1, finish(cloud.provision(state(1), 1)));
    }

    @Test
    void failedListingClosesItsRecordAndPausesTheCloud() throws Exception {
        final HetznerCloud cloud = cloudWithCap(1);
        final CreationBackoff backoff = new CreationBackoff(now::get);
        cloud.setListingBackoff(backoff);
        when(rsrcMgr.fetchAllServers(anyString())).thenThrow(new IOException("timeout"));

        assertEquals(0, cloud.provision(state(1), 1).size());
        assertEquals(0, orders.openListingCount());
        assertEquals(1, backoff.getFailures());
        assertEquals(0, cloud.provision(state(1), 1).size(), "paused");

        now.addAndGet(CreationBackoff.INITIAL_DELAY.toMillis());
        doReturn(new ArrayList<>()).when(rsrcMgr).fetchAllServers(anyString());
        assertEquals(1, finish(cloud.provision(state(1), 1)));
    }

    @Test
    void failureBeforeTheTaskIsSubmittedReleasesTheOrder() {
        final HetznerCloud cloud = cloudWithCap(1);
        when(connector.createLauncher()).thenThrow(new IllegalStateException("no launcher"));

        assertThrows(IllegalStateException.class, () -> cloud.provision(state(1), 1));

        assertEquals(0, orders.trackedCount());
        assertEquals(0, orders.openListingCount());
    }

    @Test
    void rejectedSubmitReleasesTheOrder() {
        final HetznerCloud cloud = spy(cloudWithCap(1));
        doThrow(new RejectedExecutionException("shutting down")).when(cloud).submit(any());

        assertThrows(RejectedExecutionException.class, () -> cloud.provision(state(1), 1));

        assertEquals(0, orders.trackedCount());
        assertEquals(0, orders.openListingCount());
    }

    @Test
    void agentThatIsAlreadyOnlineReleasesTheOrder() throws Exception {
        final HetznerCloud cloud = cloudWithCap(1);
        final HetznerServerAgent agent = mock(HetznerServerAgent.class);
        final HetznerServerComputer computer = mock(HetznerServerComputer.class);
        when(computer.isOnline()).thenReturn(true);
        when(agent.getComputer()).thenReturn(computer);
        final ServerOrders.Order order;
        try (ServerOrders.Listing listing = orders.startListing()) {
            order = listing.tryReserve("online", 1);
        }

        new NodeCallable(agent, cloud, order).call();

        assertEquals(0, orders.trackedCount());
    }

    @Test
    void settingTheTemplatesKeepsTheOrders() {
        listCreatedServers.set(false);
        final HetznerCloud cloud = cloudWithCap(1);
        assertEquals(1, finish(cloud.provision(state(1), 1)));

        try (MockedStatic<HetznerCloudResourceManager> scope = mockStatic(HetznerCloudResourceManager.class)) {
            scope.when(() -> HetznerCloudResourceManager.create(anyString())).thenReturn(rsrcMgr);
            cloud.setServerTemplates(cloud.getServerTemplates());
        }

        assertEquals(0, cloud.provision(state(1), 1).size());
    }

    @Test
    void lostCreateResponseStillCountsForAListingStartedBeforeTheFailure() throws Exception {
        final CountDownLatch finishCreate = new CountDownLatch(1);
        final CountDownLatch listingStarted = new CountDownLatch(1);
        final CountDownLatch finishListing = new CountDownLatch(1);
        doAnswer(in -> {
            await(finishCreate);
            final HetznerServerAgent agent = in.getArgument(0);
            synchronized (servers) {
                servers.add(server(agent.getNodeName()));
            }
            throw new UncertainServerCreationException("response lost");
        }).when(rsrcMgr).createServer(any());
        // stubbed before the first launch: a stubbing in progress can be taken by a launch thread
        final AtomicInteger listings = new AtomicInteger();
        doAnswer(in -> {
            final List<ServerDetail> snapshot = listServers();
            if (listings.incrementAndGet() == 2) {
                listingStarted.countDown();
                await(finishListing);
            }
            return snapshot;
        }).when(rsrcMgr).fetchAllServers(anyString());
        final HetznerCloud cloud = cloudWithCap(1);
        final Collection<PlannedNode> first = cloud.provision(state(1), 1);
        final Future<Collection<PlannedNode>> stale = pool.submit(() -> cloud.provision(state(1), 1));
        await(listingStarted);

        finishCreate.countDown();
        assertEquals(1, finish(first));
        finishListing.countDown();

        assertEquals(0, stale.get(60, TimeUnit.SECONDS).size(), "the server exists and uses up the cap");
    }

    @Test
    void createdServerThatIsListedAsOffCountsUntilTheGracePeriodEnds() {
        createdStatus.set("off");
        final HetznerCloud cloud = cloudWithCap(1);
        assertEquals(1, finish(cloud.provision(state(1), 1)));

        assertEquals(0, cloud.provision(state(1), 1).size());
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, finish(cloud.provision(state(1), 1)));
    }

    @Test
    void serverListedAsOffWhileItIsBeingCreatedStillCounts() throws Exception {
        final CountDownLatch listed = new CountDownLatch(1);
        final CountDownLatch finishCreate = new CountDownLatch(1);
        doAnswer(in -> {
            final HetznerServerAgent agent = in.getArgument(0);
            final ServerDetail detail = server(agent.getNodeName());
            detail.setStatus("off");
            synchronized (servers) {
                servers.add(detail);
            }
            listed.countDown();
            await(finishCreate);
            throw new UncertainServerCreationException("response lost");
        }).when(rsrcMgr).createServer(any());
        final HetznerCloud cloud = cloudWithCap(1);
        final Collection<PlannedNode> first = cloud.provision(state(1), 1);
        await(listed);

        assertEquals(0, cloud.provision(state(1), 1).size());

        finishCreate.countDown();
        assertEquals(1, finish(first));
    }

    @Test
    void failureToGetTheComputerReleasesTheOrder() {
        final HetznerServerAgent agent = mock(HetznerServerAgent.class);
        when(agent.getComputer()).thenThrow(new IllegalStateException("no computer"));
        final ServerOrders.Order order;
        try (ServerOrders.Listing listing = orders.startListing()) {
            listing.record(new ArrayList<>());
            order = listing.tryReserve("broken", 1);
        }

        final NodeCallable callable = new NodeCallable(agent, cloudWithCap(1), order);
        assertThrows(IllegalStateException.class, callable::call);

        assertEquals(0, orders.trackedCount());
    }

    @Test
    void serverThatShowsOffWhileTheStartActionRunsStillCounts() throws Exception {
        final CountDownLatch starting = new CountDownLatch(1);
        final CountDownLatch finishStart = new CountDownLatch(1);
        blockStartAction(starting, finishStart);
        final HetznerCloud cloud = cloudWithCap(1);
        final Collection<PlannedNode> first = cloud.provision(state(1), 1);
        await(starting);

        assertEquals(0, cloud.provision(state(1), 1).size(), "listed as initializing");
        servers.get(0).setStatus("off");
        assertEquals(0, cloud.provision(state(1), 1).size(), "listed as off while it is started");

        servers.get(0).setStatus("running");
        finishStart.countDown();
        assertEquals(1, finish(first));
        assertEquals(0, cloud.provision(state(1), 1).size(), "listed as running");
        try (ServerOrders.Listing listing = orders.startListing()) {
            listing.record(listServers());
            assertNotNull(listing.tryReserve("second", 2), "the running server counts once");
        }
    }

    @Test
    void startActionThatTakesLongerThanTheGracePeriodKeepsTheOrder() throws Exception {
        createdStatus.set("off");
        final CountDownLatch starting = new CountDownLatch(1);
        final CountDownLatch finishStart = new CountDownLatch(1);
        blockStartAction(starting, finishStart);
        final HetznerCloud cloud = cloudWithCap(1);
        final Collection<PlannedNode> first = cloud.provision(state(1), 1);
        await(starting);

        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis() * 3);
        assertEquals(0, cloud.provision(state(1), 1).size());

        finishStart.countDown();
        assertEquals(1, finish(first));
    }

    @Test
    void serverThatBootsAndIsListedAsRunnableLeavesTheRestOfTheCapUsable() throws Exception {
        final CountDownLatch starting = new CountDownLatch(1);
        final CountDownLatch finishStart = new CountDownLatch(1);
        blockStartAction(starting, finishStart);
        final HetznerCloud cloud = cloudWithCap(2);
        final Collection<PlannedNode> first = cloud.provision(state(1), 1);
        await(starting);

        final Collection<PlannedNode> second = cloud.provision(state(5), 5);
        assertEquals(1, second.size());

        finishStart.countDown();
        assertEquals(1, finish(first));
        assertEquals(1, finish(second));
    }

    @Test
    void agentThatIsAlreadyOnlineIsReturnedWithoutACreateCall() throws Exception {
        final HetznerServerAgent agent = mock(HetznerServerAgent.class);
        final HetznerServerComputer computer = mock(HetznerServerComputer.class);
        when(computer.isOnline()).thenReturn(true);
        doReturn(computer).when(agent).getComputer();
        final HetznerCloud cloud = cloudWithCap(1);

        try (ServerOrders.Listing listing = orders.startListing()) {
            final ServerOrders.Order order = listing.tryReserve("online", 1);
            assertSame(agent, new NodeCallable(agent, cloud, order).call());
            assertEquals(0, orders.trackedCount(), "no listing that is still open needs the order");
        }

        verify(rsrcMgr, never()).createServer(any());
    }

    @Test
    void agentWithAnOfflineComputerIsStillCreated() {
        final HetznerServerAgent agent = mock(HetznerServerAgent.class);
        final HetznerServerComputer computer = mock(HetznerServerComputer.class);
        doReturn(computer).when(agent).getComputer();
        final HetznerCloud cloud = cloudWithCap(1);
        when(agent.getTemplate()).thenReturn(cloud.getServerTemplates().get(0));
        failCreate.set(true);

        try (ServerOrders.Listing listing = orders.startListing()) {
            final ServerOrders.Order order = listing.tryReserve("offline", 1);
            assertThrows(IllegalStateException.class, () -> new NodeCallable(agent, cloud, order).call());
        }

        verify(rsrcMgr).createServer(agent);
    }

    /** Takes 10 s, the pause of the launch after the server is running. */
    @Test
    void startedServerIsAddedAndConnectedAfterItsOrderHasEnded() throws Exception {
        final HetznerServerComputerLauncher launcher = mock(HetznerServerComputerLauncher.class);
        when(launcher.isLaunchSupported()).thenReturn(true);
        when(connector.createLauncher()).thenReturn(launcher);
        // Jenkins takes a launch without a channel as failed, an agent process on this machine provides one
        final ComputerLauncher localAgent = jenkins.createComputerLauncher(null);
        final AtomicReference<Boolean> endedBeforeLaunch = new AtomicReference<>();
        doAnswer(in -> {
            // an open order counts however much time passes, an ended one only for the grace period
            now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
            try (ServerOrders.Listing listing = orders.startListing()) {
                final ServerOrders.Order probe = listing.tryReserve("probe", 1);
                endedBeforeLaunch.compareAndSet(null, probe != null);
                if (probe != null) {
                    probe.release();
                }
            }
            localAgent.launch(in.<SlaveComputer>getArgument(0), in.<TaskListener>getArgument(1));
            return null;
        }).when(launcher).launch(any(SlaveComputer.class), any(TaskListener.class));
        doAnswer(in -> {
            final HetznerServerInfo info = in.getArgument(0);
            info.getServerDetail().setStatus("running");
            return info;
        }).when(rsrcMgr).refreshServerInfo(any());
        final HetznerCloud cloud = cloudWithCap(1);
        final Collection<PlannedNode> plannedNodes = cloud.provision(state(1), 1);
        // as the NodeProvisioner does, the cloud statistics refuse to launch an agent they do not know of
        CloudProvisioningListener.all().forEach(l -> l.onStarted(cloud, Label.get("java"), plannedNodes));
        final PlannedNode planned = plannedNodes.iterator().next();

        final Node node = planned.future.get(60, TimeUnit.SECONDS);

        assertSame(node, Jenkins.get().getNode(node.getNodeName()));
        assertTrue(((SlaveComputer) node.toComputer()).isOnline());
        verify(launcher, atLeastOnce()).launch(any(SlaveComputer.class), any(TaskListener.class));
        assertEquals(Boolean.TRUE, endedBeforeLaunch.get());
    }

    @Test
    void failedStartActionLetsTheCapacityFollowTheListing() throws Exception {
        createdStatus.set("off");
        doThrow(new ActionFailedException("Hetzner action 2 failed: no"))
                .when(rsrcMgr).waitForAction(eq(START_ACTION), anyLong(), anyLong());
        final HetznerCloud cloud = cloudWithCap(1);
        assertEquals(1, finish(cloud.provision(state(1), 1)));

        assertEquals(1, finish(cloud.provision(state(1), 1)), "a server that stayed off does not count");
        assertEquals(0, orders.trackedCount());
        servers.get(0).setStatus("running");
        assertEquals(0, cloud.provision(state(1), 1).size(), "a runnable server counts");
    }

    @Test
    void failedCreateActionLetsTheCapacityFollowTheListing() throws Exception {
        createdStatus.set("off");
        doThrow(new ActionFailedException("Hetzner action 1 failed: no"))
                .when(rsrcMgr).waitForAction(eq(CREATE_ACTION), anyLong(), anyLong());
        final HetznerCloud cloud = cloudWithCap(1);
        assertEquals(1, finish(cloud.provision(state(1), 1)));

        assertEquals(1, finish(cloud.provision(state(1), 1)), "there is no server that could start");
        assertEquals(0, orders.trackedCount());
    }

    /** The start of the server can still go on. */
    @ParameterizedTest
    @ValueSource(strings = {"attach_volume", "attach_to_network"})
    void failedAttachmentKeepsTheOrderForTheGracePeriod(String command) throws Exception {
        spoilInfo.set(info -> info.getNextActions().add(0, action(ATTACH_ACTION, command)));
        doThrow(new ActionFailedException("Hetzner action 3 failed: no"))
                .when(rsrcMgr).waitForAction(eq(ATTACH_ACTION), anyLong(), anyLong());

        assertUnknownOutcome();
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP error", "timeout", "interrupt"})
    void actionThatCannotBeObservedKeepsTheOrderForTheGracePeriod(String cause) throws Exception {
        final Exception failure = "HTTP error".equals(cause) ? new IOException("HTTP 500")
                : "interrupt".equals(cause) ? new InterruptedException()
                : new IllegalStateException("Hetzner action 2 did not complete within 1 ms");
        doAnswer(in -> {
            throw failure;
        }).when(rsrcMgr).waitForAction(eq(START_ACTION), anyLong(), anyLong());

        assertUnknownOutcome();
    }

    @Test
    void actionWithoutIdKeepsTheOrderForTheGracePeriod() {
        spoilInfo.set(info -> info.getCreateAction().setId(null));

        assertUnknownOutcome();
    }

    @Test
    void missingFollowUpActionKeepsTheOrderForTheGracePeriod() {
        spoilInfo.set(info -> info.getNextActions().add(null));

        assertUnknownOutcome();
    }

    /** The server is listed as off: it is counted by its order only. */
    private void assertUnknownOutcome() {
        createdStatus.set("off");
        final HetznerCloud cloud = cloudWithCap(1);
        assertEquals(1, finish(cloud.provision(state(1), 1)));

        assertEquals(0, cloud.provision(state(1), 1).size(), "the server may still be started");
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, finish(cloud.provision(state(1), 1)), "the grace period is bounded");
    }

    @Test
    void initializingSightingDoesNotSettleALostResponse() throws Exception {
        final CountDownLatch created = new CountDownLatch(1);
        final CountDownLatch loseResponse = new CountDownLatch(1);
        doAnswer(in -> {
            final HetznerServerAgent agent = in.getArgument(0);
            synchronized (servers) {
                servers.add(server(agent.getNodeName()));
            }
            created.countDown();
            await(loseResponse);
            throw new UncertainServerCreationException("response lost");
        }).when(rsrcMgr).createServer(any());
        final HetznerCloud cloud = cloudWithCap(1);
        final Collection<PlannedNode> first = cloud.provision(state(1), 1);
        await(created);

        assertEquals(0, cloud.provision(state(1), 1).size(), "listed as initializing");
        loseResponse.countDown();
        assertEquals(1, finish(first));
        assertEquals(0, cloud.provision(state(1), 1).size(), "listed as initializing");
        servers.get(0).setStatus("off");
        assertEquals(0, cloud.provision(state(1), 1).size(), "listed as off before it is started");
    }

    /** Wait for the launches to end, so that the order of events is fixed. All of them fail here. */
    private static int finish(Collection<PlannedNode> nodes) {
        for (PlannedNode node : nodes) {
            assertThrows(ExecutionException.class, () -> node.future.get(60, TimeUnit.SECONDS));
        }
        return nodes.size();
    }

    private void blockStartAction(CountDownLatch starting, CountDownLatch finishStart) throws Exception {
        doAnswer(in -> {
            starting.countDown();
            await(finishStart);
            return null;
        }).when(rsrcMgr).waitForAction(eq(START_ACTION), anyLong(), anyLong());
    }

    private List<ServerDetail> listServers() {
        synchronized (servers) {
            return new ArrayList<>(servers);
        }
    }

    /**
     * @return answer of a create call: the create action and the start action that follows it. The server
     * detail is a copy, so the launch ends at the status check, before it would add the node.
     */
    private static HetznerServerInfo createdInfo(ServerDetail listed) {
        final HetznerServerInfo info = new HetznerServerInfo(mock(SshKeyDetail.class));
        final ServerDetail detail = new ServerDetail();
        detail.setId(listed.getId());
        detail.setName(listed.getName());
        detail.setStatus("initializing");
        info.setServerDetail(detail);
        info.setCreateAction(action(CREATE_ACTION, "create_server"));
        info.setNextActions(new ArrayList<>(List.of(action(START_ACTION, "start_server"))));
        return info;
    }

    private static ActionDetail action(long id, String command) {
        final ActionDetail action = new ActionDetail();
        action.setId(id);
        action.setCommand(command);
        return action;
    }

    private static ServerDetail server(String name) {
        final ServerDetail detail = new ServerDetail();
        detail.setId(1L);
        detail.setName(name);
        detail.setStatus("initializing");
        return detail;
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(60, TimeUnit.SECONDS), "latch was not released");
    }

    private static Cloud.CloudState state(int workload) {
        return new Cloud.CloudState(Label.get("java"), workload);
    }

    private HetznerCloud cloudWithCap(int cap) {
        final HetznerServerTemplate template = new HetznerServerTemplate("template-1", "java",
                "name=img1", "nbg1", "cx21");
        template.setConnector(connector);
        // a clock that jumps past the longest pause on every read, so that a failed creation
        // does not take the template out of use
        final AtomicLong clock = new AtomicLong();
        template.setCreationBackoff(new CreationBackoff(
                () -> clock.addAndGet(CreationBackoff.MAX_DELAY.toMillis() + 1)));
        try (MockedStatic<HetznerCloudResourceManager> scope = mockStatic(HetznerCloudResourceManager.class)) {
            scope.when(() -> HetznerCloudResourceManager.create(anyString())).thenReturn(rsrcMgr);
            final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", String.valueOf(cap),
                    Lists.newArrayList(template));
            cloud.setServerOrders(orders);
            return cloud;
        }
    }
}
