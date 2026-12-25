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
import cloud.dnation.jenkins.plugins.hetzner.launcher.SshConnectorAsRoot;
import com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.google.common.collect.Lists;
import hudson.model.Label;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.util.Secret;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * A save of the cloud form, a configuration reload and {@code Jenkins.reload()} replace the
 * {@link HetznerCloud} object while servers are being created. The new object has to count them.
 * All orderings are forced with latches.
 */
@WithJenkins
class HetznerCloudReplaceTest {
    private static final String NAME = "hcloud-01";
    private static final long CREATE_ACTION = 1;
    private static final long START_ACTION = 2;
    private static final String ENDPOINT = "cloud.dnation.hetznerclient.apiendpoint";

    // A saved or reloaded cloud has a real resource manager until useFake() replaces it, and the orphan
    // cleaner can use it at any time. The endpoint therefore stays on the loopback address for as long as a
    // controller lives: JUnit stops it after each test, before the @AfterAll method.
    private static FakeHetznerApi api;
    private static String previousEndpoint;

    private final HetznerCloudResourceManager rsrcMgr = mock(HetznerCloudResourceManager.class);
    private final List<ServerDetail> servers = new ArrayList<>();
    private final CountDownLatch createStarted = new CountDownLatch(1);
    private final CountDownLatch finishCreate = new CountDownLatch(1);
    private final CountDownLatch startStarted = new CountDownLatch(1);
    private final CountDownLatch finishStart = new CountDownLatch(1);
    private final CountDownLatch listingStarted = new CountDownLatch(1);
    private final CountDownLatch finishListing = new CountDownLatch(1);
    private final AtomicBoolean failCreate = new AtomicBoolean();
    /** Set on the thread whose next listing waits for {@link #finishListing}. */
    private final ThreadLocal<Boolean> blockListing = ThreadLocal.withInitial(() -> false);
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private JenkinsRule j;

    @BeforeAll
    static void startFakeApi() throws IOException {
        api = new FakeHetznerApi(InetAddress.getByName("127.0.0.1"));
        previousEndpoint = System.getProperty(ENDPOINT);
        System.setProperty(ENDPOINT, api.url("127.0.0.1"));
    }

    @AfterAll
    static void stopFakeApi() {
        if (previousEndpoint == null) {
            System.clearProperty(ENDPOINT);
        } else {
            System.setProperty(ENDPOINT, previousEndpoint);
        }
        api.close();
    }

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        SystemCredentialsProvider.getInstance().getCredentials().add(new StringCredentialsImpl(
                CredentialsScope.SYSTEM, "mock-credentials", "API token", Secret.fromString("token")));
        SystemCredentialsProvider.getInstance().getCredentials().add(new BasicSSHUserPrivateKey(
                CredentialsScope.SYSTEM, "ssh-private-key", "jenkins",
                new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource("not a key"), null, "SSH key"));
        when(rsrcMgr.fetchAllServers(anyString())).thenAnswer(in -> {
            final List<ServerDetail> snapshot = listServers();
            if (blockListing.get()) {
                blockListing.remove();
                listingStarted.countDown();
                await(finishListing);
            }
            return snapshot;
        });
        // A create call waits for finishCreate and the start action for finishStart.
        when(rsrcMgr.createServer(any())).thenAnswer(in -> {
            createStarted.countDown();
            await(finishCreate);
            if (failCreate.get()) {
                throw new IllegalStateException("no server for you");
            }
            final HetznerServerAgent agent = in.getArgument(0);
            final ServerDetail listed = server(agent.getNodeName(), "off");
            synchronized (servers) {
                servers.add(listed);
            }
            final HetznerServerInfo info = new HetznerServerInfo(mock(SshKeyDetail.class));
            info.setServerDetail(server(agent.getNodeName(), "initializing"));
            info.setCreateAction(action(CREATE_ACTION));
            info.setNextActions(new ArrayList<>(List.of(action(START_ACTION))));
            return info;
        });
        when(rsrcMgr.waitForAction(eq(START_ACTION), anyLong(), anyLong())).thenAnswer(in -> {
            startStarted.countDown();
            await(finishStart);
            servers.get(0).setStatus("running");
            return null;
        });
    }

    @AfterEach
    void tearDown() {
        finishCreate.countDown();
        finishStart.countDown();
        finishListing.countDown();
        pool.shutdownNow();
    }

    @Test
    void savingTheFormWhileTheServerIsCreatedKeepsTheOrder() throws Exception {
        final HetznerCloud cloud = addCloud(NAME, 1);
        final PlannedNode first = single(cloud.provision(state(), 1));
        await(createStarted);

        final HetznerCloud saved = saveForm(1);
        assertEquals(0, saved.provision(state(), 1).size(), "the create call runs");

        finishCreate.countDown();
        finishStart.countDown();
        finish(first);
        assertEquals(0, saved.provision(state(), 1).size(), "the server is listed");
        assertCountsOnce(saved);
    }

    @Test
    void savingTheFormWhileTheServerIsStartedKeepsTheOrder() throws Exception {
        finishCreate.countDown();
        final HetznerCloud cloud = addCloud(NAME, 1);
        final PlannedNode first = single(cloud.provision(state(), 1));
        await(startStarted);

        final HetznerCloud saved = saveForm(1);
        assertEquals(0, saved.provision(state(), 1).size(), "the server is listed as off");

        finishStart.countDown();
        finish(first);
        assertEquals(0, saved.provision(state(), 1).size(), "the server is listed as running");
        assertCountsOnce(saved);
    }

    @Test
    void configurationAsCodeReloadKeepsTheOrder() throws Exception {
        final String yaml = getClass().getResource("jcasc-replaced.yaml").toExternalForm();
        ConfigurationAsCode.get().configure(yaml);
        final HetznerCloud cloud = useFake((HetznerCloud) j.jenkins.clouds.getByName(NAME));
        final PlannedNode first = single(cloud.provision(state(), 1));
        await(createStarted);

        ConfigurationAsCode.get().configure(yaml);
        final HetznerCloud reloaded = useFake((HetznerCloud) j.jenkins.clouds.getByName(NAME));
        assertNotSame(cloud, reloaded);
        assertEquals(0, reloaded.provision(state(), 1).size());

        finishCreate.countDown();
        finishStart.countDown();
        finish(first);
        assertCountsOnce(reloaded);
    }

    @Test
    void jenkinsReloadKeepsTheOrder() throws Exception {
        final HetznerCloud cloud = addCloud(NAME, 1);
        j.jenkins.save();
        final PlannedNode first = single(cloud.provision(state(), 1));
        await(createStarted);

        j.jenkins.reload();
        final HetznerCloud reloaded = useFake((HetznerCloud) j.jenkins.clouds.getByName(NAME));
        assertNotSame(cloud, reloaded);
        assertEquals(0, reloaded.provision(state(), 1).size());

        finishCreate.countDown();
        finishStart.countDown();
        finish(first);
        assertCountsOnce(reloaded);
    }

    @Test
    void listingOfTheOldObjectAndDecisionOfTheNewOneShareTheCap() throws Exception {
        final HetznerCloud cloud = addCloud(NAME, 1);
        final Future<Collection<PlannedNode>> old = pool.submit(() -> {
            blockListing.set(true);
            return cloud.provision(state(), 1);
        });
        await(listingStarted);

        final HetznerCloud saved = saveForm(1);
        final int planned = saved.provision(state(), 1).size();
        finishListing.countDown();

        assertEquals(1, planned + old.get(60, TimeUnit.SECONDS).size());
    }

    @Test
    void replacedObjectDoesNotOrderUpToItsOldCap() throws Exception {
        failCreate.set(true);
        final HetznerCloud cloud = addCloud(NAME, 2);
        final Future<Collection<PlannedNode>> old = pool.submit(() -> {
            blockListing.set(true);
            return cloud.provision(new Cloud.CloudState(Label.get("java"), 5), 5);
        });
        await(listingStarted);
        final HetznerCloud saved = saveForm(1);
        // the failed creation at the end must not pause the template
        final AtomicLong clock = new AtomicLong();
        saved.getServerTemplates().get(0).setCreationBackoff(new CreationBackoff(
                () -> clock.addAndGet(CreationBackoff.MAX_DELAY.toMillis() + 1)));
        final PlannedNode replacement = single(saved.provision(state(), 1));
        await(createStarted);

        finishListing.countDown();

        assertEquals(0, old.get(60, TimeUnit.SECONDS).size(), "the object has been replaced");
        assertEquals(1, saved.getServerOrders().trackedCount(), "its order has been withdrawn");
        finishCreate.countDown();
        finish(replacement);
        assertEquals(1, saved.provision(state(), 1).size(), "the new object has its whole cap");
    }

    @Test
    void failedCreationAfterTheReplacementFreesTheCapacity() throws Exception {
        failCreate.set(true);
        final HetznerCloud cloud = addCloud(NAME, 1);
        final PlannedNode first = single(cloud.provision(state(), 1));
        await(createStarted);

        final HetznerCloud saved = saveForm(1);
        assertEquals(0, saved.provision(state(), 1).size());

        finishCreate.countDown();
        finish(first);
        assertEquals(1, saved.provision(state(), 1).size());
    }

    @Test
    void lowerCapAppliesToTheNextDecision() throws Exception {
        final HetznerCloud cloud = addCloud(NAME, 2);
        single(cloud.provision(state(), 1));
        await(createStarted);

        final HetznerCloud saved = saveForm(1);

        assertEquals(1, saved.getInstanceCap());
        assertEquals(0, saved.provision(state(), 1).size());
    }

    @Test
    void cloudThatIsDeletedAndCreatedAgainKeepsTheOrder() throws Exception {
        final HetznerCloud cloud = addCloud(NAME, 1);
        single(cloud.provision(state(), 1));
        await(createStarted);

        j.jenkins.clouds.remove(cloud);
        final HetznerCloud again = addCloud(NAME, 1);

        assertEquals(0, again.provision(state(), 1).size());
    }

    @Test
    void cloudsWithDifferentNamesDoNotShareOrders() throws Exception {
        final HetznerCloud first = addCloud(NAME, 1);
        final HetznerCloud second = addCloud("hcloud-02", 1);

        assertEquals(1, first.provision(state(), 1).size());
        assertEquals(1, second.provision(state(), 1).size());
    }

    @Test
    void cleanerOfASavedCloudReachesOnlyTheFakeApi() throws Exception {
        addCloud(NAME, 1);
        submitForm(1);
        final int before = api.listRequests.size();

        OrphanedNodesCleaner.doCleanup();

        assertTrue(api.listRequests.size() > before, "the real client of the saved cloud uses the fake");
    }

    private HetznerCloud addCloud(String name, int cap) throws Exception {
        final HetznerServerTemplate template = new HetznerServerTemplate("template-1", "java",
                "name=img1", "nbg1", "cx21");
        template.setConnector(new SshConnectorAsRoot("ssh-private-key"));
        final HetznerCloud cloud;
        try (MockedStatic<HetznerCloudResourceManager> scope = mockStatic(HetznerCloudResourceManager.class)) {
            scope.when(() -> HetznerCloudResourceManager.create(anyString())).thenReturn(rsrcMgr);
            cloud = new HetznerCloud(name, "mock-credentials", String.valueOf(cap), Lists.newArrayList(template));
        }
        j.jenkins.clouds.add(cloud);
        return cloud;
    }

    /** Save the cloud through its form page, as a user does. */
    private HetznerCloud saveForm(int cap) throws Exception {
        return useFake(submitForm(cap));
    }

    private HetznerCloud submitForm(int cap) throws Exception {
        final Cloud before = j.jenkins.clouds.getByName(NAME);
        try (JenkinsRule.WebClient webClient = j.createWebClient()) {
            final HtmlPage page = webClient.goTo("cloud/" + NAME + "/configure");
            final HtmlForm form = page.getFormByName("config");
            final HtmlInput capInput = form.getInputByName("_.instanceCapStr");
            capInput.setValue(String.valueOf(cap));
            j.submit(form);
        }
        final HetznerCloud saved = (HetznerCloud) j.jenkins.clouds.getByName(NAME);
        assertNotSame(before, saved, "the form creates a new object");
        assertEquals(1, saved.getServerTemplates().size());
        return saved;
    }

    /** The new object creates its own resource manager on a thread that a static mock does not reach. */
    private HetznerCloud useFake(HetznerCloud cloud) throws Exception {
        final Field field = HetznerCloud.class.getDeclaredField("resourceManager");
        field.setAccessible(true);
        field.set(cloud, rsrcMgr);
        return cloud;
    }

    private void assertCountsOnce(HetznerCloud cloud) {
        final ServerOrders orders = cloud.getServerOrders();
        assertEquals(0, orders.pendingCount(), "the launch has ended the order");
        assertFreeCapacity(orders, 1);
        synchronized (servers) {
            servers.clear();
        }
        assertFreeCapacity(orders, 2);
    }

    /** At a cap of 2, with the current listing. */
    private void assertFreeCapacity(ServerOrders orders, int expected) {
        final List<ServerOrders.Order> probes = new ArrayList<>();
        try (ServerOrders.Listing listing = orders.startListing()) {
            listing.record(listServers());
            ServerOrders.Order probe = listing.tryReserve("probe-0", 2);
            while (probe != null) {
                probes.add(probe);
                probe = listing.tryReserve("probe-" + probes.size(), 2);
            }
            assertEquals(expected, probes.size());
        } finally {
            probes.forEach(ServerOrders.Order::release);
        }
    }

    private static void finish(PlannedNode node) {
        assertThrows(ExecutionException.class, () -> node.future.get(60, TimeUnit.SECONDS));
    }

    private static PlannedNode single(Collection<PlannedNode> nodes) {
        assertEquals(1, nodes.size());
        return nodes.iterator().next();
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(60, TimeUnit.SECONDS), "latch was not released");
    }

    private List<ServerDetail> listServers() {
        synchronized (servers) {
            return new ArrayList<>(servers);
        }
    }

    private static ServerDetail server(String name, String status) {
        final ServerDetail detail = new ServerDetail();
        detail.setId(1L);
        detail.setName(name);
        detail.setStatus(status);
        return detail;
    }

    private static ActionDetail action(long id) {
        final ActionDetail action = new ActionDetail();
        action.setId(id);
        return action;
    }

    private static Cloud.CloudState state() {
        return new Cloud.CloudState(Label.get("java"), 1);
    }
}
