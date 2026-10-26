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

import cloud.dnation.jenkins.plugins.hetzner.launcher.SshConnectorAsRoot;
import com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.google.common.collect.Lists;
import hudson.model.Label;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.util.Secret;
import okhttp3.OkHttp;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A server creation whose response does not arrive, tested with the real resource manager and API client
 * against {@link FakeHetznerApi}.
 * <p>
 * After such a failure the plugin does not know whether the server exists. It counts the order until a
 * listing shows the server or the grace period ends. This bounds the error, it does not exclude it:
 * the API has no idempotency key and no lookup of the create request, and a listing that does not show a
 * name proves nothing, because the API can still complete the request later. Only an unlimited
 * reservation would exclude it, and that could block capacity for a server that never appears.
 * {@link OrphanedNodesCleaner} removes a server without a node later.
 */
@WithJenkins
class HetznerCloudLostResponseTest {
    private static final String ENDPOINT = "cloud.dnation.hetznerclient.apiendpoint";

    private final AtomicLong now = new AtomicLong(1_000_000);
    private String previousEndpoint;
    private FakeHetznerApi api;
    /** Every launch of a test, so that none of them is still running when the endpoint is restored. */
    private final List<PlannedNode> launches = new ArrayList<>();

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        SystemCredentialsProvider.getInstance().getCredentials().add(new StringCredentialsImpl(
                CredentialsScope.SYSTEM, "mock-credentials", "API token", Secret.fromString("token")));
        SystemCredentialsProvider.getInstance().getCredentials().add(new BasicSSHUserPrivateKey(
                CredentialsScope.SYSTEM, "ssh-private-key", "jenkins",
                new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource("not a key"), null, "SSH key"));
        previousEndpoint = System.getProperty(ENDPOINT);
        useApi("127.0.0.1", InetAddress.getByName("127.0.0.1"));
    }

    @AfterEach
    void tearDown() throws InterruptedException, TimeoutException {
        // A launch reads the endpoint for each API client, without the property it would use the real one.
        // A timeout leaves the property pointing at the fake.
        for (PlannedNode node : launches) {
            try {
                node.future.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                // the launches of these tests are expected to fail
            }
        }
        if (previousEndpoint == null) {
            System.clearProperty(ENDPOINT);
        } else {
            System.setProperty(ENDPOINT, previousEndpoint);
        }
        api.close();
    }

    @Test
    void lostResponseOnAReusedConnectionIsRepeatedOnceByOkHttp() {
        final HetznerCloud cloud = cloudWithCapOne();

        createOne(cloud);

        assertEquals(2, api.posts.size(), "OkHttp " + OkHttp.VERSION);
        assertEquals(api.posts.get(0), api.posts.get(1), "the same request again");
    }

    @Test
    void lostResponseOnANewConnectionIsNotRepeated() {
        api.closeAfterLookup = true;
        final HetznerCloud cloud = cloudWithCapOne();

        createOne(cloud);

        assertEquals(1, api.posts.size(), "OkHttp " + OkHttp.VERSION);
    }

    @Test
    void lostResponseOnANewConnectionIsRepeatedIfTheHostHasAnotherAddress() throws IOException {
        final InetAddress[] addresses = InetAddress.getAllByName("localhost");
        assumeTrue(addresses.length == 2, "localhost has one address");
        api.close();
        useApi("localhost", addresses);
        api.closeAfterLookup = true;
        final HetznerCloud cloud = cloudWithCapOne();

        createOne(cloud);

        assertEquals(2, api.posts.size(), "OkHttp " + OkHttp.VERSION);
    }

    @Test
    void requestTimeoutStatusIsRepeatedOnceByOkHttp() {
        api.answers.add(new FakeHetznerApi.Answer(408, "{}"));
        final HetznerCloud cloud = cloudWithCapOne();

        createOne(cloud);

        assertEquals(2, api.posts.size(), "OkHttp " + OkHttp.VERSION);
    }

    @Test
    void serverOfALostResponseCountsUntilItIsListed() {
        final HetznerCloud cloud = cloudWithCapOne();
        createOne(cloud);

        assertEquals(0, provision(cloud).size(), "the server may exist");
        api.visible.add(api.posts.get(0));
        assertEquals(0, provision(cloud).size(), "the server is listed");
        api.visible.clear();
        assertEquals(1, provision(cloud).size(), "a server that was seen and is gone");
    }

    @Test
    void uniquenessErrorOfTheRepeatedRequestCountsAsUncertain() {
        api.answers.add(null);
        api.answers.add(error(409, "uniqueness_error"));
        final HetznerCloud cloud = cloudWithCapOne();

        createOne(cloud);

        assertEquals(2, api.posts.size());
        assertEquals(0, provision(cloud).size());
    }

    @ParameterizedTest(name = "lost, then {0}")
    @CsvSource({"429,rate_limit_exceeded", "409,conflict", "408,timeout"})
    void refusalOfTheRepeatedRequestKeepsTheOrder(int status, String code) {
        if (status != 408) {
            // the response of the first request is lost, OkHttp sends it again
            api.answers.add(null);
        }
        api.answers.add(error(status, code));
        final HetznerCloud cloud = cloudWithCapOne();
        createOne(cloud);

        assertEquals(2, api.posts.size());
        assertEquals(0, provision(cloud).size(), "the first request may have created the server");
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, provision(cloud).size(), "the grace period is bounded");
    }

    @Test
    void actionThatTheApiReportsAsFailedFreesTheCapacityAtOnce() {
        api.answers.add(created());
        api.action = new FakeHetznerApi.Answer(200,
                "{\"action\":{\"id\":1,\"status\":\"error\",\"error\":{\"message\":\"no\"}}}");
        final HetznerCloud cloud = cloudWithCapOne();
        createOne(cloud);

        assertEquals(1, provision(cloud).size());
    }

    @Test
    void errorAnswerOfTheActionLookupKeepsTheOrder() {
        api.answers.add(created());
        api.action = new FakeHetznerApi.Answer(500, "{}");
        final HetznerCloud cloud = cloudWithCapOne();
        createOne(cloud);

        assertEquals(0, provision(cloud).size());
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, provision(cloud).size());
    }

    @Test
    void createRequestThatTakesTooLongHasAnUnknownOutcome() {
        api.answers.add(new FakeHetznerApi.Answer(201, "{}", true));

        assertCallTimesOut();
        assertEquals(1, api.posts.size(), "a timed out call is not repeated");
    }

    @Test
    void actionLookupThatTakesTooLongHasAnUnknownOutcome() {
        api.answers.add(created());
        api.action = new FakeHetznerApi.Answer(200, "{}", true);

        assertCallTimesOut();
    }

    private void assertCallTimesOut() {
        final HetznerCloud cloud = cloudWithCapOne();
        cloud.getResourceManager().setCallTimeout(Duration.ofSeconds(2));

        final Collection<PlannedNode> nodes = provision(cloud);
        // without a timeout of the whole call, the answer takes 30 seconds
        assertThrows(ExecutionException.class,
                () -> nodes.iterator().next().future.get(15, TimeUnit.SECONDS));
        assertEquals(0, provision(cloud).size());
    }

    @Test
    void serverThatAppearsOnlyAfterTheGracePeriodExceedsTheCapByOne() {
        api.closeAfterLookup = true;
        final HetznerCloud cloud = cloudWithCapOne();
        createOne(cloud);
        assertEquals(0, provision(cloud).size());

        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        createOne(cloud);
        api.visible.addAll(api.posts);

        assertEquals(2, api.visible.size(), "two servers at a cap of one, the limit that remains");
        assertEquals(0, provision(cloud).size());
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', value = {
            "500|{\"error\":{\"code\":\"server_error\"}}",
            "502|<html>Bad Gateway</html>",
            "503|{\"error\":{\"code\":\"unavailable\"}}",
            "201|{\"server\":",
            "201|<html>OK</html>",
            "201|''",
            "201|{}",
            "201|{\"server\":{\"id\":1,\"name\":\"x\",\"status\":\"initializing\"}}",
            "409|{\"error\":{\"code\":\"uniqueness_error\"}}",
            // a status that is definite without this code
            "422|{\"error\":{\"code\":\"uniqueness_error\"}}",
            "409|{\"error\":{\"code\":\"conflict\"}}",
            "408|{}",
            "429|{\"error\":{\"code\":\"rate_limit_exceeded\"}}",
    })
    void uncertainAnswerKeepsTheOrderForTheGracePeriod(int status, String body) {
        api.answers.add(new FakeHetznerApi.Answer(status, body));
        final HetznerCloud cloud = cloudWithCapOne();
        createOne(cloud);

        assertEquals(0, provision(cloud).size());
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, provision(cloud).size(), "the grace period is bounded");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "null|API returned HTTP 201 with null body",
            "{}|API returned HTTP 201 without a server",
    })
    void successfulAnswerWithoutAServerIsAnUnknownOutcome(String body, String message) {
        api.answers.add(new FakeHetznerApi.Answer(201, body));
        final HetznerCloud cloud = cloudWithCapOne();
        final Collection<PlannedNode> nodes = provision(cloud);
        final ExecutionException failure = assertThrows(ExecutionException.class,
                () -> nodes.iterator().next().future.get(60, TimeUnit.SECONDS));

        assertEquals(UncertainServerCreationException.class, failure.getCause().getClass());
        assertEquals(message, failure.getCause().getMessage());
        assertEquals(0, provision(cloud).size());
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, provision(cloud).size());
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "400,invalid_input",
            "401,unauthorized",
            "403,resource_limit_exceeded",
            "412,placement_error",
            "422,invalid_input",
    })
    void errorAnswerFreesTheCapacityAtOnce(int status, String code) {
        api.answers.add(error(status, code));
        final HetznerCloud cloud = cloudWithCapOne();
        createOne(cloud);

        assertEquals(1, provision(cloud).size());
    }

    @Test
    void serverOfTheSecondLocationIsOneOrderAndCountsOnce() throws InterruptedException, TimeoutException {
        api.answers.add(error(503, "resource_unavailable"));
        api.answers.add(created());
        api.action = new FakeHetznerApi.Answer(200, "{\"action\":{\"id\":1,\"status\":\"success\"}}");
        // ends the launch after its actions, before it waits for the agent to connect
        api.server = new FakeHetznerApi.Answer(200, "{\"server\":{\"id\":1,\"name\":\"x\",\"status\":\"off\"}}");
        final HetznerCloud cloud = cloud("2", "fsn1, nbg1");
        final ServerOrders orders = new ServerOrders(now::get);
        cloud.setServerOrders(orders);

        final Collection<PlannedNode> nodes = provision(cloud);
        try {
            nodes.iterator().next().future.get(60, TimeUnit.SECONDS);
            fail("the server is off");
        } catch (ExecutionException e) {
            // a failed action lookup would end the launch with another message
            assertEquals("Server 'x' actions completed but server is not running (status: off)",
                    e.getCause().getMessage());
        }

        assertEquals(List.of("fsn1", "nbg1"), api.locations);
        assertEquals(api.posts.get(0), api.posts.get(1), "one order");
        assertEquals(1, orders.trackedCount());
        api.visible.add("another-server");
        assertEquals(0, cloud.provision(state(), 2).size(), "a listed server and the order use both slots");
        api.visible.set(0, api.posts.get(0));
        assertEquals(1, cloud.provision(state(), 2).stream().peek(launches::add).count(),
                "the listed server and its order use one slot together");
    }

    @Test
    void noCapacityAfterALostResponseKeepsTheOrderForTheGracePeriod() {
        // the response of the first request is lost, OkHttp sends it again
        api.answers.add(null);
        api.answers.add(error(503, "resource_unavailable"));
        final HetznerCloud cloud = cloud("1", "fsn1, nbg1");

        createOne(cloud);

        assertEquals(List.of("fsn1", "fsn1", "nbg1"), api.locations, "OkHttp " + OkHttp.VERSION);
        assertEquals(1, Set.copyOf(api.posts).size(), "one order");
        assertEquals(0, provision(cloud).size(), "the first request may have created the server");
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, provision(cloud).size(), "the grace period is bounded");
    }

    @Test
    void noCapacityInAnyLocationFreesTheCapacityAtOnce() {
        api.answers.add(error(412, "placement_error"));
        final HetznerCloud cloud = cloud("1", "fsn1, nbg1");

        assertEquals(ServerCreationException.class, failureOfOne(cloud).getClass());
        assertEquals(List.of("fsn1", "nbg1"), api.locations);
        assertEquals(1, provision(cloud).size());
    }

    @Test
    void noCapacityWithAServerErrorStatusKeepsTheOrderForTheGracePeriod() {
        api.answers.add(error(503, "resource_unavailable"));
        final HetznerCloud cloud = cloud("1", "fsn1, nbg1");

        assertEquals(UncertainServerCreationException.class, failureOfOne(cloud).getClass());
        assertEquals(List.of("fsn1", "nbg1"), api.locations);
        assertEquals(0, provision(cloud).size());
        now.addAndGet(ServerOrders.LISTING_GRACE.toMillis());
        assertEquals(1, provision(cloud).size(), "the grace period is bounded");
    }

    @ParameterizedTest(name = "SSH key lookup answers {0}")
    @CsvSource({"500", "0"})
    void failureBeforeThePostRequestFreesTheCapacityAtOnce(int status) {
        api.sshKeys = status == 0 ? null : new FakeHetznerApi.Answer(status, "{}");
        final HetznerCloud cloud = cloudWithCapOne();
        finish(provision(cloud));

        assertEquals(0, api.posts.size());
        assertEquals(1, provision(cloud).size());
    }

    private void useApi(String host, InetAddress... addresses) throws IOException {
        api = new FakeHetznerApi(addresses);
        System.setProperty(ENDPOINT, api.url(host));
    }

    private Collection<PlannedNode> provision(HetznerCloud cloud) {
        final Collection<PlannedNode> nodes = cloud.provision(state(), 1);
        launches.addAll(nodes);
        return nodes;
    }

    /** Successful answer of a create call, with one action. */
    private static FakeHetznerApi.Answer created() {
        return new FakeHetznerApi.Answer(201, "{\"server\":{\"id\":1,\"name\":\"x\",\"status\":\"initializing\"},"
                + "\"action\":{\"id\":1,\"command\":\"create_server\",\"status\":\"running\"}}");
    }

    private static FakeHetznerApi.Answer error(int status, String code) {
        return new FakeHetznerApi.Answer(status, "{\"error\":{\"code\":\"" + code + "\"}}");
    }

    /** One provision() call that orders one server, whose creation fails. */
    private void createOne(HetznerCloud cloud) {
        final Collection<PlannedNode> nodes = provision(cloud);
        assertEquals(1, nodes.size());
        finish(nodes);
    }

    /** One provision() call that orders one server, returns why its launch failed. */
    private Throwable failureOfOne(HetznerCloud cloud) {
        final Collection<PlannedNode> nodes = provision(cloud);
        return assertThrows(ExecutionException.class,
                () -> nodes.iterator().next().future.get(60, TimeUnit.SECONDS)).getCause();
    }

    private static void finish(Collection<PlannedNode> nodes) {
        for (PlannedNode node : nodes) {
            assertThrows(ExecutionException.class, () -> node.future.get(60, TimeUnit.SECONDS));
        }
    }

    private static Cloud.CloudState state() {
        return new Cloud.CloudState(Label.get("java"), 1);
    }

    private HetznerCloud cloudWithCapOne() {
        return cloud("1", "nbg1");
    }

    private HetznerCloud cloud(String cap, String location) {
        final HetznerServerTemplate template = new HetznerServerTemplate("template-1", "java",
                "123", location, "cx21");
        template.setConnector(new SshConnectorAsRoot("ssh-private-key"));
        // a clock that jumps past the longest pause on every read, so that a failed creation
        // does not take the template out of use
        final AtomicLong clock = new AtomicLong();
        template.setCreationBackoff(new CreationBackoff(
                () -> clock.addAndGet(CreationBackoff.MAX_DELAY.toMillis() + 1)));
        final HetznerCloud cloud = new HetznerCloud("hcloud-01", "mock-credentials", cap,
                Lists.newArrayList(template));
        cloud.setServerOrders(new ServerOrders(now::get));
        return cloud;
    }
}
