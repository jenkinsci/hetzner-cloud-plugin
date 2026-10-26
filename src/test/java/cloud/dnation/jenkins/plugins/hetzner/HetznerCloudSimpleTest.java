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

import cloud.dnation.jenkins.plugins.hetzner.launcher.AbstractHetznerSshConnector;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import hudson.model.Node;
import hudson.model.labels.LabelAtom;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import jenkins.model.Jenkins;
import lombok.extern.slf4j.Slf4j;
import org.jenkinsci.plugins.cloudstats.TrackedPlannedNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Slf4j
class HetznerCloudSimpleTest {

    private HetznerCloudResourceManager rsrcMgr;

    private MockedStatic<Jenkins> jenkinsMock;
    private MockedStatic<HetznerCloudResourceManager> hetznerCloudResourceManagerMockedStatic;

    @BeforeEach
    void setUp() {
        jenkinsMock = mockStatic(Jenkins.class);
        hetznerCloudResourceManagerMockedStatic = mockStatic(HetznerCloudResourceManager.class);

        rsrcMgr = mock(HetznerCloudResourceManager.class);
        when(HetznerCloudResourceManager.create(anyString())).thenReturn(rsrcMgr);

        Jenkins jenkins = mock(Jenkins.class);
        doAnswer((Answer<LabelAtom>) invocationOnMock -> new LabelAtom(invocationOnMock.getArgument(0)))
                .when(jenkins).getLabelAtom(anyString());
        when(Jenkins.get()).thenReturn(jenkins);
    }

    @AfterEach
    void tearDown() {
        jenkinsMock.close();
        hetznerCloudResourceManagerMockedStatic.close();
    }

    @Test
    void testCanProvision() throws Exception {
        HetznerServerTemplate template1 = new HetznerServerTemplate("template-1", "java",
                "name=img1", "nbg1", "cx21");
        final AbstractHetznerSshConnector connector = mock(AbstractHetznerSshConnector.class);
        template1.setConnector(connector);

        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(template1));
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 1);
        assertTrue(cloud.canProvision(cloudState));

        final Collection<NodeProvisioner.PlannedNode> plannedNodes = cloud.provision(cloudState, 1);
        final NodeProvisioner.PlannedNode node = Iterables.getOnlyElement(plannedNodes);
        await().atMost(30, TimeUnit.SECONDS).until(node.future::isDone);
        verify(connector, times(1)).createLauncher();
        verify(rsrcMgr, times(1)).fetchAllServers(anyString());

        Cloud.CloudState cloudState2 = new Cloud.CloudState(new LabelAtom("unknown"), 1);
        assertFalse(cloud.canProvision(cloudState2));
    }

    @Test
    void testCannotProvisionInExclusiveMode() {
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", "label1", "img1", "fsn1", "cx31");
        tmpl1.setMode(Node.Mode.EXCLUSIVE);
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1)
        );
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 1);
        assertFalse(cloud.canProvision(cloudState));
    }

    @Test
    void testCanProvisionInNormalMode() {
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", null, "img1", "fsn1", "cx31");
        tmpl1.setMode(Node.Mode.NORMAL);
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1)
        );
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 1);
        assertTrue(cloud.canProvision(cloudState));
    }

    //see https://github.com/jenkinsci/hetzner-cloud-plugin/issues/125
    @Test
    void testFailedCreationPausesTemplate() throws Exception {
        when(rsrcMgr.createServer(any())).thenThrow(new IllegalStateException("server type unavailable"));
        final AtomicLong now = new AtomicLong(1_000_000L);
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", "java", "img1", "fsn1", "ccx43");
        tmpl1.setConnector(mock(AbstractHetznerSshConnector.class));
        tmpl1.setCreationBackoff(new CreationBackoff(now::get));
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1));
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 1);
        assertTrue(cloud.canProvision(cloudState));

        // Run the callable on this thread: the static Jenkins mock does not reach the remoting pool.
        final HetznerServerAgent agent = mock(HetznerServerAgent.class);
        when(agent.getTemplate()).thenReturn(tmpl1);
        assertThrows(IllegalStateException.class, () -> new NodeCallable(agent, cloud, mock(ServerOrders.Order.class)).call());
        assertEquals(1, tmpl1.getCreationBackoff().getFailures());
        assertFalse(cloud.canProvision(cloudState));
        assertTrue(cloud.provision(cloudState, 1).isEmpty());

        now.addAndGet(CreationBackoff.INITIAL_DELAY.toMillis());
        assertTrue(cloud.canProvision(cloudState));
    }

    //see https://github.com/jenkinsci/hetzner-cloud-plugin/issues/125
    @Test
    void testPausedTemplateIsSkippedForTheSameLabel() {
        HetznerServerTemplate fsn = new HetznerServerTemplate("fsn", "java", "img1", "fsn1", "ccx43");
        HetznerServerTemplate nbg = new HetznerServerTemplate("nbg", "java", "img1", "nbg1", "ccx43");
        fsn.setConnector(mock(AbstractHetznerSshConnector.class));
        nbg.setConnector(mock(AbstractHetznerSshConnector.class));
        fsn.getCreationBackoff().recordFailure();
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(fsn, nbg));
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 5);

        assertTrue(cloud.canProvision(cloudState));
        final Collection<NodeProvisioner.PlannedNode> plannedNodes = cloud.provision(cloudState, 5);
        assertEquals(5, plannedNodes.size());
        for (NodeProvisioner.PlannedNode node : plannedNodes) {
            assertEquals("nbg", ((TrackedPlannedNode) node).getId().getTemplateName());
        }
    }

    //see https://github.com/jenkinsci/hetzner-cloud-plugin/issues/125
    @Test
    void testServersAreListedOncePerProvisionCall() throws Exception {
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", "java", "img1", "fsn1", "cx31");
        tmpl1.setConnector(mock(AbstractHetznerSshConnector.class));
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1));

        assertEquals(3, cloud.provision(new Cloud.CloudState(new LabelAtom("java"), 3), 3).size());
        verify(rsrcMgr, times(1)).fetchAllServers(anyString());
    }

    //see https://github.com/jenkinsci/hetzner-cloud-plugin/issues/125
    @Test
    void testRateLimitedListingPausesCloud() throws Exception {
        when(rsrcMgr.fetchAllServers(anyString()))
                .thenThrow(new IllegalArgumentException("Invalid response code: 429"))
                .thenReturn(Collections.emptyList());
        final AtomicLong now = new AtomicLong(1_000_000L);
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", "java", "img1", "fsn1", "cx31");
        tmpl1.setConnector(mock(AbstractHetznerSshConnector.class));
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1));
        cloud.setListingBackoff(new CreationBackoff(now::get));
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 1);

        assertTrue(cloud.provision(cloudState, 1).isEmpty());
        assertFalse(cloud.canProvision(cloudState));
        assertTrue(cloud.provision(cloudState, 1).isEmpty());
        verify(rsrcMgr, times(1)).fetchAllServers(anyString());

        now.addAndGet(CreationBackoff.INITIAL_DELAY.toMillis());
        assertTrue(cloud.canProvision(cloudState));
        assertEquals(1, cloud.provision(cloudState, 1).size());
        assertEquals(0, cloud.getListingBackoff().getFailures());
    }

    @Test
    void testOverlappingSuccessDoesNotEndPause() throws Exception {
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", "java", "img1", "fsn1", "cx31");
        tmpl1.setConnector(mock(AbstractHetznerSshConnector.class));
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1));
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 1);
        when(rsrcMgr.fetchAllServers(anyString())).thenAnswer(invocation -> {
            cloud.provision(cloudState, 1);
            return Collections.emptyList();
        }).thenThrow(new IllegalArgumentException("Invalid response code: 429"));

        cloud.provision(cloudState, 1);
        verify(rsrcMgr, times(2)).fetchAllServers(anyString());
        assertFalse(cloud.canProvision(cloudState));
    }

    @Test
    void testOverlappingFailuresCountOnce() throws Exception {
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", "java", "img1", "fsn1", "cx31");
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1));
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 1);
        when(rsrcMgr.fetchAllServers(anyString())).thenAnswer(invocation -> {
            cloud.provision(cloudState, 1);
            throw new IllegalArgumentException("Invalid response code: 429");
        }).thenThrow(new IllegalArgumentException("Invalid response code: 429"));

        cloud.provision(cloudState, 1);
        verify(rsrcMgr, times(2)).fetchAllServers(anyString());
        assertEquals(1, cloud.getListingBackoff().getFailures());
    }

    @Test
    void testUnreachableApiPausesCloud() throws Exception {
        when(rsrcMgr.fetchAllServers(anyString())).thenThrow(new IOException("timeout"));
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", "java", "img1", "fsn1", "cx31");
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1));
        Cloud.CloudState cloudState = new Cloud.CloudState(new LabelAtom("java"), 1);

        assertTrue(cloud.provision(cloudState, 1).isEmpty());
        assertFalse(cloud.canProvision(cloudState));
    }

    //see https://github.com/jenkinsci/hetzner-cloud-plugin/issues/15
    @Test
    void testCanProvisionNullJobLabel() {
        HetznerServerTemplate tmpl1 = new HetznerServerTemplate("tmpl1", null, "img1", "fsn1", "cx31");
        tmpl1.setMode(Node.Mode.NORMAL);
        HetznerServerTemplate tmpl2 = new HetznerServerTemplate("tmpl1", "label2,label3", "img1", "fsn1", "cx31");
        tmpl2.setMode(Node.Mode.EXCLUSIVE);
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", "10",
                Lists.newArrayList(tmpl1, tmpl2)
        );
        Cloud.CloudState cloudState = new Cloud.CloudState(null, 1);
        assertTrue(cloud.canProvision(cloudState));
        Cloud.CloudState cloudState2 = new Cloud.CloudState(new LabelAtom("label3"), 1);
        assertTrue(cloud.canProvision(cloudState2));
    }
}
