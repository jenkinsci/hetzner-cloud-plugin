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

import cloud.dnation.hetznerclient.ActionDetail;
import cloud.dnation.hetznerclient.ServerDetail;
import cloud.dnation.jenkins.plugins.hetzner.launcher.AbstractHetznerSshConnector;
import cloud.dnation.jenkins.plugins.hetzner.launcher.HetznerServerComputerLauncher;
import cloud.dnation.jenkins.plugins.hetzner.shutdown.IdlePeriodPolicy;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import hudson.slaves.SlaveComputer;
import hudson.util.Secret;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jvnet.hudson.test.JenkinsRule;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Test support for running real builds on agents created from a server template. Only the Hetzner API is
 * mocked, and the agent process is started on this machine instead of over SSH.
 */
final class LocalAgents {
    static final String CLOUD = "hcloud-build";
    static final String LABEL = "hcloud-env";

    private static ComputerLauncher localLauncher;

    private final HetznerCloudResourceManager resourceManager = mock(HetznerCloudResourceManager.class);
    private final JenkinsRule j;

    LocalAgents(JenkinsRule j) throws Exception {
        this.j = j;
        localLauncher = j.createComputerLauncher(null);

        when(resourceManager.createServer(any())).thenAnswer(invocation -> {
            final HetznerServerAgent agent = invocation.getArgument(0);
            final HetznerServerInfo info = new HetznerServerInfo(null);
            info.setServerDetail(server(agent.getNodeName()));
            final ActionDetail action = new ActionDetail();
            action.setId(1L);
            action.setCommand("create_server");
            info.setCreateAction(action);
            return info;
        });
        when(resourceManager.refreshServerInfo(any())).thenAnswer(invocation -> invocation.getArgument(0));
        // every known agent has a server, so OrphanedNodesCleaner removes nothing
        when(resourceManager.fetchAllServers(anyString())).thenAnswer(invocation ->
                Helper.getHetznerAgents().stream().map(agent -> server(agent.getNodeName())).toList());
    }

    HetznerCloudResourceManager resourceManager() {
        return resourceManager;
    }

    /** Adds a cloud with one template using {@code connector} and the given variables. */
    void addCloud(Connector connector, String... keysAndValues) throws Exception {
        SystemCredentialsProvider.getInstance().getCredentials().add(new StringCredentialsImpl(
                CredentialsScope.SYSTEM, "api-token", "token", Secret.fromString("not-a-real-token")));
        SystemCredentialsProvider.getInstance().save();
        final HetznerServerTemplate template =
                new HetznerServerTemplate("env-template", LABEL, "name=img", "fsn1", "cx21");
        template.setConnector(connector);
        template.setRemoteFs(j.createTmpDir().getAbsolutePath());
        template.setMode(Node.Mode.EXCLUSIVE);
        template.setNumExecutors(2);
        template.setShutdownPolicy(new IdlePeriodPolicy(60));
        template.setNodeProperties(List.of(property(keysAndValues)));
        j.jenkins.clouds.add(new HetznerCloud(CLOUD, "api-token", "10", new ArrayList<>(List.of(template))));
        mockResourceManager(CLOUD);
        j.jenkins.save();
    }

    HetznerCloud cloud(String cloudName) {
        return (HetznerCloud) j.jenkins.clouds.getByName(cloudName);
    }

    /** Must be called again whenever the cloud object has been replaced, for example by saving the form. */
    void mockResourceManager(String cloudName) throws Exception {
        final java.lang.reflect.Field field = HetznerCloud.class.getDeclaredField("resourceManager");
        field.setAccessible(true);
        field.set(cloud(cloudName), resourceManager);
    }

    /** Creates an agent from the first template of the cloud without going through provisioning. */
    HetznerServerAgent startAgent(String cloudName, String name) throws Exception {
        final HetznerServerTemplate template = cloud(cloudName).getServerTemplates().get(0);
        final HetznerServerAgent agent = template.createAgent(
                new ProvisioningActivity.Id(cloudName, template.getName(), name), name);
        j.jenkins.addNode(agent);
        j.waitOnline(agent);
        return agent;
    }

    /**
     * Waits for a queued build whose label only the cloud can serve, so Jenkins calls
     * {@code cloud.provision} which runs {@code NodeCallable}.
     */
    static <T> T awaitProvisionedBuild(Future<T> scheduled) throws Exception {
        // without the nudge the first provisioning run happens 100 seconds after Jenkins has started
        await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(1)).until(() -> {
            Label.get(LABEL).nodeProvisioner.suggestReviewNow();
            return scheduled.isDone();
        });
        return scheduled.get();
    }

    /** Changes one variable of the first template through the real configuration form. */
    void changeVariableThroughForm(String key, String value) throws Exception {
        final JenkinsRule.WebClient webClient = j.createWebClient();
        final HtmlPage page = webClient.goTo("manage/cloud/" + CLOUD + "/configure");
        webClient.waitForBackgroundJavaScript(2000);
        final HtmlForm form = page.getFormByName("config");
        final HtmlInput input = form.querySelectorAll("div[name='env']").stream()
                .filter(row -> key.equals(((HtmlInput) row.querySelector("input[name='env.key']")).getValue()))
                .map(row -> (HtmlInput) row.querySelector("input[name='env.value']"))
                .findFirst().orElseThrow();
        input.setValue(value);
        j.submit(form);
        // saving creates a new cloud object
        mockResourceManager(CLOUD);
        final HetznerServerTemplate saved = cloud(CLOUD).getServerTemplates().get(0);
        assertEquals(value, saved.getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars().get(key));
    }

    /** Disconnects and removes all agents, so that no agent process outlives the test. */
    void stopAgents() throws Exception {
        for (Node node : new ArrayList<>(j.jenkins.getNodes())) {
            if (node.toComputer() != null) {
                node.toComputer().disconnect(null).get(30, TimeUnit.SECONDS);
            }
            j.jenkins.removeNode(node);
        }
    }

    static EnvironmentVariablesNodeProperty property(String... keysAndValues) {
        final List<EnvironmentVariablesNodeProperty.Entry> entries = new ArrayList<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            entries.add(new EnvironmentVariablesNodeProperty.Entry(keysAndValues[i], keysAndValues[i + 1]));
        }
        return new EnvironmentVariablesNodeProperty(entries);
    }

    private static ServerDetail server(String name) {
        final ServerDetail server = new ServerDetail();
        server.setId(1L);
        server.setName(name);
        server.setStatus("running");
        return server;
    }

    /**
     * Base of the test connectors. Each test class subclasses it with its own {@code @TestExtension}
     * descriptor, as such an extension is only active for the class which encloses it.
     */
    abstract static class Connector extends AbstractHetznerSshConnector {
        @Override
        public HetznerServerComputerLauncher createLauncher() {
            return new LocalLauncher(this);
        }
    }

    private static final class LocalLauncher extends HetznerServerComputerLauncher {
        LocalLauncher(AbstractHetznerSshConnector connector) {
            super(connector);
        }

        @Override
        public void launch(SlaveComputer computer, TaskListener listener)
                throws IOException, InterruptedException {
            localLauncher.launch(computer, listener);
        }
    }
}
