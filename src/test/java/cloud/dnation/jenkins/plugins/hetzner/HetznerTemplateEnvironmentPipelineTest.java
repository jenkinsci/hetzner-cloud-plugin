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

import hudson.slaves.DumbSlave;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

import java.io.IOException;
import java.util.List;

import static cloud.dnation.jenkins.plugins.hetzner.LocalAgents.CLOUD;
import static cloud.dnation.jenkins.plugins.hetzner.LocalAgents.LABEL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

/**
 * Runs real Pipeline builds on agents created from a server template, see {@link LocalAgents}.
 */
@WithJenkins
class HetznerTemplateEnvironmentPipelineTest {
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
    void provisionedAgentPassesVariablesToPipelineLikeAPermanentAgent() throws Exception {
        agents.addCloud(new LocalConnector(), "FOO", "bar", "GREETING", "hello world");
        assertTrue(j.jenkins.getNodes().isEmpty());
        final WorkflowJob job = pipeline(script(LABEL, false));

        final WorkflowRun provisioned = j.assertBuildStatusSuccess(
                LocalAgents.awaitProvisionedBuild(job.scheduleBuild2(0)));

        verify(agents.resourceManager()).createServer(any());
        assertEquals(expected("step", "bar", "hello world"), results(provisioned));

        final DumbSlave permanent = j.createSlave("permanent", null);
        permanent.getNodeProperties().add(LocalAgents.property("FOO", "bar", "GREETING", "hello world"));
        j.waitOnline(permanent);
        assertEquals(results(provisioned), results(j.buildAndAssertSuccess(pipeline(script("permanent", false)))));
    }

    /** Checks the merging of blocks against what core itself does for a permanent agent. */
    @Test
    void severalBlocksGiveTheSameResultAsOnAPermanentAgent() throws Exception {
        agents.addCloud(new LocalConnector(), "FOO", "unused");
        agents.cloud(CLOUD).getServerTemplates().get(0).setNodeProperties(List.of(
                LocalAgents.property("FOO", "first", "GREETING", "hello"),
                LocalAgents.property("foo", "second")));
        final DumbSlave permanent = j.createSlave("permanent", null);
        permanent.getNodeProperties().add(LocalAgents.property("FOO", "first", "GREETING", "hello"));
        permanent.getNodeProperties().add(LocalAgents.property("foo", "second"));
        assertEquals(2, permanent.getNodeProperties().size());
        j.waitOnline(permanent);
        agents.startAgent(CLOUD, "agent-a");

        final List<String> onPermanent =
                results(j.buildAndAssertSuccess(pipeline(script("permanent", false))));
        final List<String> onTemplate = results(j.buildAndAssertSuccess(pipeline(script("agent-a", false))));

        assertEquals(expected("step", "second", "hello"), onPermanent);
        assertEquals(onPermanent, onTemplate);
    }

    @Test
    void templateChangeReachesNewAgentsOnly() throws Exception {
        agents.addCloud(new LocalConnector(), "FOO", "old", "GREETING", "hello");
        final HetznerServerAgent agentA = agents.startAgent(CLOUD, "agent-a");
        final WorkflowJob job = pipeline(script("agent-a", true));

        // the pipeline holds between its two steps while the template is saved
        final WorkflowRun running = job.scheduleBuild2(0).waitForStart();
        try {
            j.waitForMessage("HOLDING", running);
            agents.changeVariableThroughForm("FOO", "new");
        } finally {
            // a failure above must not strand the waiting build
            agentA.getWorkspaceFor(job).child("release").write("", "UTF-8");
        }
        j.assertBuildStatusSuccess(j.waitForCompletion(running));

        final List<String> old = expected("step", "old", "hello");
        final List<String> heldResults = new java.util.ArrayList<>(old);
        heldResults.addAll(expected("after", "old", "hello"));
        assertEquals(heldResults, results(running));

        assertEquals(old, results(j.buildAndAssertSuccess(pipeline(script("agent-a", false)))));

        agents.startAgent(CLOUD, "agent-b");
        assertEquals(expected("step", "new", "hello"),
                results(j.buildAndAssertSuccess(pipeline(script("agent-b", false)))));
    }

    private WorkflowJob pipeline(String script) throws Exception {
        final WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition(script, true));
        return job;
    }

    private static String script(String label, boolean hold) {
        return String.join("\n",
                "def printVariables(String tag) {",
                "  echo \"GROOVY ${tag} FOO=[${env.FOO}]\"",
                "  echo \"GROOVY ${tag} GREETING=[${env.GREETING}]\"",
                "  withEnv([\"TAG=${tag}\"]) {",
                "    if (isUnix()) {",
                "      sh '''set +x",
                "echo \"RESULT $TAG FOO=[$FOO]\"",
                "echo \"RESULT $TAG GREETING=[$GREETING]\"'''",
                "    } else {",
                "      bat '''@echo off",
                "echo RESULT %TAG% FOO=[%FOO%]",
                "echo RESULT %TAG% GREETING=[%GREETING%]'''",
                "    }",
                "  }",
                "}",
                "node('" + label + "') {",
                "  printVariables('step')",
                hold ? "  echo 'HOLDING'\n  waitUntil { fileExists('release') }\n  printVariables('after')" : "",
                "}");
    }

    /** Lines printed for one call of {@code printVariables}: first from Groovy, then from the shell. */
    private static List<String> expected(String tag, String foo, String greeting) {
        return List.of(
                "GROOVY " + tag + " FOO=[" + foo + "]",
                "GROOVY " + tag + " GREETING=[" + greeting + "]",
                "RESULT " + tag + " FOO=[" + foo + "]",
                "RESULT " + tag + " GREETING=[" + greeting + "]");
    }

    private static List<String> results(WorkflowRun run) throws IOException {
        return run.getLog(1000).stream()
                .filter(line -> line.startsWith("RESULT ") || line.startsWith("GROOVY "))
                .toList();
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
