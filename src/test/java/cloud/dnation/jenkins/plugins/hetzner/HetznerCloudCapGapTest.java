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
import com.google.common.collect.Lists;
import hudson.model.Label;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner.PlannedNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * A server listing is a snapshot. A creation that returns while a {@code provision()} call still works
 * with an older snapshot must stay counted for that call. All orderings are forced with latches.
 */
@WithJenkins
class HetznerCloudCapGapTest {
    private static final long CREATE_ACTION = 1;
    private static final long START_ACTION = 2;

    private final HetznerCloudResourceManager rsrcMgr = mock(HetznerCloudResourceManager.class);
    private final CountDownLatch finishCreate = new CountDownLatch(1);
    private final CountDownLatch staleListingStarted = new CountDownLatch(1);
    private final CountDownLatch finishStaleListing = new CountDownLatch(1);
    private final AtomicInteger listings = new AtomicInteger();
    private final List<ServerDetail> servers = new ArrayList<>();
    private ExecutorService pool;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        pool = Executors.newSingleThreadExecutor();
        // The second listing takes its snapshot and then stays on the way until the test lets it go.
        when(rsrcMgr.fetchAllServers(anyString())).thenAnswer(in -> {
            final List<ServerDetail> snapshot;
            synchronized (servers) {
                snapshot = new ArrayList<>(servers);
            }
            if (listings.incrementAndGet() == 2) {
                staleListingStarted.countDown();
                await(finishStaleListing);
            }
            return snapshot;
        });
        when(rsrcMgr.createServer(any())).thenAnswer(in -> {
            await(finishCreate);
            final HetznerServerAgent agent = in.getArgument(0);
            final ServerDetail detail = new ServerDetail();
            detail.setId(1L);
            detail.setName(agent.getNodeName());
            detail.setStatus("initializing");
            synchronized (servers) {
                servers.add(detail);
            }
            return createdInfo(detail);
        });
    }

    @AfterEach
    void tearDown() {
        finishCreate.countDown();
        finishStaleListing.countDown();
        pool.shutdownNow();
    }

    @Test
    void serverCreatedWhileAListingIsOnTheWayStillCounts() throws Exception {
        final HetznerCloud cloud = cloudWithCap(1);
        final PlannedNode first = single(cloud.provision(state(), 1));
        final Future<Collection<PlannedNode>> stale = pool.submit(() -> cloud.provision(state(), 1));
        await(staleListingStarted);

        finishCreation(first);
        finishStaleListing.countDown();

        assertEquals(0, stale.get(60, TimeUnit.SECONDS).size(), "the cap of 1 is already used up");
    }

    @Test
    void laterListingThatSeesTheServerDoesNotFreeItForAnOlderOne() throws Exception {
        final HetznerCloud cloud = cloudWithCap(1);
        final PlannedNode first = single(cloud.provision(state(), 1));
        final Future<Collection<PlannedNode>> stale = pool.submit(() -> cloud.provision(state(), 1));
        await(staleListingStarted);

        finishCreation(first);
        assertEquals(0, cloud.provision(state(), 1).size(), "the newer listing shows the server");
        finishStaleListing.countDown();

        assertEquals(0, stale.get(60, TimeUnit.SECONDS).size(), "the cap of 1 is already used up");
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
        info.setCreateAction(action(CREATE_ACTION));
        info.setNextActions(new ArrayList<>(List.of(action(START_ACTION))));
        return info;
    }

    private static ActionDetail action(long id) {
        final ActionDetail action = new ActionDetail();
        action.setId(id);
        return action;
    }

    private void finishCreation(PlannedNode node) {
        finishCreate.countDown();
        assertThrows(ExecutionException.class, () -> node.future.get(60, TimeUnit.SECONDS));
    }

    private static PlannedNode single(Collection<PlannedNode> nodes) {
        assertEquals(1, nodes.size());
        return nodes.iterator().next();
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(60, TimeUnit.SECONDS), "latch was not released");
    }

    private static Cloud.CloudState state() {
        return new Cloud.CloudState(Label.get("java"), 1);
    }

    private HetznerCloud cloudWithCap(int cap) {
        final HetznerServerTemplate template = new HetznerServerTemplate("template-1", "java",
                "name=img1", "nbg1", "cx21");
        template.setConnector(mock(AbstractHetznerSshConnector.class));
        try (MockedStatic<HetznerCloudResourceManager> scope = mockStatic(HetznerCloudResourceManager.class)) {
            scope.when(() -> HetznerCloudResourceManager.create(anyString())).thenReturn(rsrcMgr);
            return new HetznerCloud("hcloud-01", "mock-credentials", String.valueOf(cap),
                    Lists.newArrayList(template));
        }
    }
}
