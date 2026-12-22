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

import hudson.model.TaskListener;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import hudson.tools.ToolLocationNodeProperty;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link HetznerServerAgent} exception safety.
 * <p>
 * Verify that _terminate() and isAlive() handle null transient fields gracefully,
 * which occurs after Jenkins restart/deserialization. An uncaught exception from
 * _terminate() kills the ComputerRetentionWork timer permanently (see issue #89).
 */
@WithJenkins
class HetznerServerAgentTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    private HetznerServerAgent createTestAgent() throws Exception {
        return createTestAgent(createTestTemplate());
    }

    private static HetznerServerTemplate createTestTemplate() {
        return new HetznerServerTemplate(
                "test-template", "test-label", "test-image", "fsn1", "cx31");
    }

    private HetznerServerAgent createTestAgent(HetznerServerTemplate template) throws Exception {
        HetznerCloud cloud = new HetznerCloud(
                "test-cloud", "mock-credentials", "10",
                Collections.singletonList(template));
        return new HetznerServerAgent(
                new ProvisioningActivity.Id("test-cloud", "test-template", "test-node"),
                "test-node",
                "/tmp/jenkins",
                new hudson.slaves.JNLPLauncher(),
                cloud,
                template
        );
    }

    private static void setFieldNull(Object obj, String fieldName) throws Exception {
        Field field = obj.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(obj, null);
    }

    // -- _terminate: must never throw (kills CRW timer) --

    @Test
    void terminateWithNullCloudDoesNotThrow() throws Exception {
        HetznerServerAgent agent = createTestAgent();
        setFieldNull(agent, "cloud");
        assertDoesNotThrow(() -> agent._terminate(TaskListener.NULL));
    }

    @Test
    void terminateWithNullServerInstanceDoesNotThrow() throws Exception {
        HetznerServerAgent agent = createTestAgent();
        agent.setServerInstance(null);
        assertDoesNotThrow(() -> agent._terminate(TaskListener.NULL));
    }

    @Test
    void terminateWithAllNullTransientsDoesNotThrow() throws Exception {
        HetznerServerAgent agent = createTestAgent();
        setFieldNull(agent, "cloud");
        agent.setServerInstance(null);
        assertDoesNotThrow(() -> agent._terminate(TaskListener.NULL));
    }

    // -- isAlive: must return false on error, never throw --

    @Test
    void isAliveReturnsFalseWhenCloudIsNull() throws Exception {
        HetznerServerAgent agent = createTestAgent();
        setFieldNull(agent, "cloud");
        assertFalse(agent.isAlive());
    }

    @Test
    void isAliveReturnsFalseWhenServerInstanceIsNull() throws Exception {
        HetznerServerAgent agent = createTestAgent();
        agent.setServerInstance(null);
        assertFalse(agent.isAlive());
    }

    // -- getDisplayName: must not throw --

    @Test
    void getDisplayNameDoesNotThrowWhenServerInstanceIsNull() throws Exception {
        HetznerServerAgent agent = createTestAgent();
        agent.setServerInstance(null);
        assertDoesNotThrow(agent::getDisplayName);
    }

    // -- cloudName: persistent field for multi-cloud ghost node scoping --

    @Test
    void cloudNameIsSetFromCloudOnConstruction() throws Exception {
        HetznerServerAgent agent = createTestAgent();
        assertEquals("test-cloud", agent.getCloudName());
    }

    @Test
    void cloudNameSurvivesWhenTransientCloudFieldIsNull() throws Exception {
        HetznerServerAgent agent = createTestAgent();
        setFieldNull(agent, "cloud");
        assertNull(agent.getCloud());
        assertEquals("test-cloud", agent.getCloudName(),
                "cloudName must survive after transient cloud field is nulled (deserialization)");
    }

    // -- node properties: every agent gets its own copy of the template's variables --

    @Test
    void agentFromTemplateWithoutVariablesHasNoNodeProperties() throws Exception {
        assertTrue(createTestAgent().getNodeProperties().isEmpty());
    }

    @Test
    void agentsGetIndependentCopiesOfTemplateVariables() throws Exception {
        HetznerServerTemplate template = createTestTemplate();
        template.setNodeProperties(List.of(envProperty("bar")));
        var source = envOf(template.getNodeProperties().get(EnvironmentVariablesNodeProperty.class));

        var first = envOf(createTestAgent(template).getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class));
        var second = envOf(createTestAgent(template).getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class));

        assertEquals(source.getEnvVars(), first.getEnvVars());
        assertEquals(source.getEnvVars(), second.getEnvVars());
        assertNotSame(first, second);
        assertNotSame(first, source);
        assertNotSame(second, source);
        assertNotSame(first.getEnvVars(), second.getEnvVars());
        assertNotSame(first.getEnvVars(), source.getEnvVars());
        assertNotSame(second.getEnvVars(), source.getEnvVars());

        first.getEnvVars().put("FOO", "changed");
        assertEquals("bar", second.getEnvVars().get("FOO"));
        assertEquals("bar", source.getEnvVars().get("FOO"));
    }

    @Test
    void templateChangesAffectOnlyLaterAgents() throws Exception {
        HetznerServerTemplate template = createTestTemplate();
        template.setNodeProperties(List.of(envProperty("bar")));
        HetznerServerAgent before = createTestAgent(template);

        template.getNodeProperties().get(EnvironmentVariablesNodeProperty.class).getEnvVars().put("FOO", "mutated");
        assertEquals("bar", before.getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars().get("FOO"));

        template.setNodeProperties(List.of(envProperty("new")));
        assertEquals("bar", before.getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars().get("FOO"));
        assertEquals("new", createTestAgent(template).getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars().get("FOO"));
    }

    @Test
    void addingAnotherNodePropertyKeepsEnvironmentVariables() throws Exception {
        HetznerServerTemplate template = createTestTemplate();
        template.setNodeProperties(List.of(envProperty("bar")));
        HetznerServerAgent agent = createTestAgent(template);

        agent.getNodeProperties().add(new ToolLocationNodeProperty());

        assertNotNull(agent.getNodeProperties().get(ToolLocationNodeProperty.class));
        assertEquals("bar", agent.getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars().get("FOO"));
    }

    @Test
    void propertyOfAnotherTypeIsNotCopiedToTheAgent() throws Exception {
        HetznerServerTemplate template = createTestTemplate();
        template.setNodeProperties(List.of(envProperty("bar")));
        // the setter rejects other types, but the list itself does not
        template.getNodeProperties().add(new ToolLocationNodeProperty());

        HetznerServerAgent agent = createTestAgent(template);

        assertNull(agent.getNodeProperties().get(ToolLocationNodeProperty.class));
        assertEquals(1, agent.getNodeProperties().size());
        assertEquals("bar", agent.getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars().get("FOO"));
    }

    private static EnvironmentVariablesNodeProperty envOf(EnvironmentVariablesNodeProperty property) {
        assertNotNull(property);
        return property;
    }

    private static EnvironmentVariablesNodeProperty envProperty(String value) {
        return new EnvironmentVariablesNodeProperty(new EnvironmentVariablesNodeProperty.Entry("FOO", value));
    }
}
