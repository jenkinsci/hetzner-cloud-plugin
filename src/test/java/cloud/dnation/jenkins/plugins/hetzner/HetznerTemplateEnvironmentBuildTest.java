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

import hudson.Functions;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.slaves.DumbSlave;
import hudson.tasks.BatchFile;
import hudson.tasks.Builder;
import hudson.tasks.Shell;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static cloud.dnation.jenkins.plugins.hetzner.LocalAgents.CLOUD;
import static cloud.dnation.jenkins.plugins.hetzner.LocalAgents.LABEL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;

/**
 * Runs real freestyle builds on agents created from a server template, see {@link LocalAgents}.
 */
@WithJenkins
class HetznerTemplateEnvironmentBuildTest {
    private JenkinsRule j;
    private LocalAgents agents;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        agents = new LocalAgents(rule);
    }

    @AfterEach
    void stopAgents() throws Exception {
        agents.stopAgents();
    }

    @Test
    void provisionedAgentPassesVariablesToBuildsLikeAPermanentAgent() throws Exception {
        agents.addCloud(new LocalConnector(), "FOO", "bar", "GREETING", "hello world");
        final FreeStyleProject job = j.createFreeStyleProject();
        job.setAssignedLabel(Label.get(LABEL));
        job.getBuildersList().add(printVariables());

        // the queued build makes Jenkins call cloud.provision, which runs NodeCallable
        final FreeStyleBuild provisioned = j.assertBuildStatusSuccess(
                LocalAgents.awaitProvisionedBuild(job.scheduleBuild2(0)));

        final HetznerServerAgent agent = (HetznerServerAgent) provisioned.getBuiltOn();
        verify(agents.resourceManager()).createServer(agent);
        assertEquals(List.of("RESULT FOO=[bar]", "RESULT GREETING=[hello world]"), results(provisioned));

        final DumbSlave permanent = j.createSlave();
        permanent.getNodeProperties().add(LocalAgents.property("FOO", "bar", "GREETING", "hello world"));
        j.waitOnline(permanent);
        job.setAssignedNode(permanent);
        assertEquals(results(provisioned), results(j.buildAndAssertSuccess(job)));
    }

    /** Checks the merging of blocks against what core itself does for a permanent agent. */
    @Test
    void severalBlocksGiveTheSameResultAsOnAPermanentAgent() throws Exception {
        agents.addCloud(new LocalConnector(), "FOO", "unused");
        agents.cloud(CLOUD).getServerTemplates().get(0).setNodeProperties(List.of(
                LocalAgents.property("FOO", "first", "GREETING", "hello"),
                LocalAgents.property("foo", "second")));
        final DumbSlave permanent = j.createSlave();
        permanent.getNodeProperties().add(LocalAgents.property("FOO", "first", "GREETING", "hello"));
        permanent.getNodeProperties().add(LocalAgents.property("foo", "second"));
        assertEquals(2, permanent.getNodeProperties().size());
        j.waitOnline(permanent);

        final FreeStyleProject job = j.createFreeStyleProject();
        job.getBuildersList().add(printVariables());
        job.setAssignedNode(permanent);
        final List<String> onPermanent = results(j.buildAndAssertSuccess(job));
        job.setAssignedNode(agents.startAgent(CLOUD, "agent-a"));

        assertEquals(List.of("RESULT FOO=[second]", "RESULT GREETING=[hello]"), onPermanent);
        assertEquals(onPermanent, results(j.buildAndAssertSuccess(job)));
    }

    @Test
    void templateChangeReachesNewAgentsOnly() throws Exception {
        agents.addCloud(new LocalConnector(), "FOO", "old", "GREETING", "hello");
        final HetznerServerAgent agentA = agents.startAgent(CLOUD, "agent-a");
        final FreeStyleProject jobA = j.createFreeStyleProject();
        jobA.setAssignedNode(agentA);
        jobA.getBuildersList().add(printVariables());
        assertEquals(List.of("RESULT FOO=[old]", "RESULT GREETING=[hello]"), results(j.buildAndAssertSuccess(jobA)));

        // a build that is running on A while the template is saved
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final FreeStyleProject running = j.createFreeStyleProject();
        running.setAssignedNode(agentA);
        running.getBuildersList().add(new BlockingBuilder(started, release));
        // runs after the save, so its environment is computed after the template has changed
        running.getBuildersList().add(printVariables());
        // the second executor keeps jobA independent from the blocked build
        final var runningBuild = running.scheduleBuild2(0);
        final FreeStyleBuild finished;
        try {
            assertTrue(started.await(1, TimeUnit.MINUTES));
            agents.changeVariableThroughForm("FOO", "new");
            assertEquals(LocalConnector.class,
                    agents.cloud(CLOUD).getServerTemplates().get(0).getConnector().getClass());
        } finally {
            release.countDown();
            finished = j.assertBuildStatusSuccess(runningBuild.get(2, TimeUnit.MINUTES));
        }
        assertEquals(List.of("RESULT FOO=[old]", "RESULT GREETING=[hello]"), results(finished));

        assertEquals(List.of("RESULT FOO=[old]", "RESULT GREETING=[hello]"), results(j.buildAndAssertSuccess(jobA)));

        final HetznerServerAgent agentB = agents.startAgent(CLOUD, "agent-b");
        final FreeStyleProject jobB = j.createFreeStyleProject();
        jobB.setAssignedNode(agentB);
        jobB.getBuildersList().add(printVariables());
        assertEquals(List.of("RESULT FOO=[new]", "RESULT GREETING=[hello]"), results(j.buildAndAssertSuccess(jobB)));
    }

    private static final class BlockingBuilder extends TestBuilder {
        private final CountDownLatch started;
        private final CountDownLatch release;

        BlockingBuilder(CountDownLatch started, CountDownLatch release) {
            this.started = started;
            this.release = release;
        }

        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener)
                throws InterruptedException {
            started.countDown();
            return release.await(2, TimeUnit.MINUTES);
        }
    }

    private static Builder printVariables() throws IOException {
        return Functions.isWindows()
                ? new BatchFile("@echo off\r\necho RESULT FOO=[%FOO%]\r\necho RESULT GREETING=[%GREETING%]")
                : new Shell("set +x\necho \"RESULT FOO=[$FOO]\"\necho \"RESULT GREETING=[$GREETING]\"");
    }

    private static List<String> results(FreeStyleBuild build) throws IOException {
        return build.getLog(1000).stream().filter(line -> line.startsWith("RESULT ")).toList();
    }

    public static class LocalConnector extends LocalAgents.Connector {
        @DataBoundConstructor
        public LocalConnector() {
        }

        @TestExtension
        public static final class DescriptorImpl extends LocalAgents.Connector.DescriptorImpl {
        }
    }
}
