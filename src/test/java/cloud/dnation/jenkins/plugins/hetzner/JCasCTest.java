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

import hudson.slaves.EnvironmentVariablesNodeProperty;
import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import io.jenkins.plugins.casc.model.CNode;
import io.jenkins.plugins.casc.model.Mapping;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.DataBoundConstructor;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.CaptureEnvironmentBuilder;
import org.jenkinsci.Symbol;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import hudson.model.Node;
import hudson.model.FreeStyleProject;
import org.htmlunit.html.HtmlPage;
import org.jvnet.hudson.test.JenkinsRule;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.jenkins.plugins.casc.misc.Util.getJenkinsRoot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@WithJenkinsConfiguredWithCode
class JCasCTest {

    @Test
    @ConfiguredWithCode("jcasc.yaml")
    void testConfigure(JenkinsConfiguredWithCodeRule j) {
        final HetznerCloud cloud = (HetznerCloud) Jenkins.get().clouds.getByName("hcloud-01");
        assertNotNull(cloud);
        assertEquals("hcloud-01", cloud.getDisplayName());
        assertEquals(10, cloud.getInstanceCap());
        assertEquals(1, cloud.getServerTemplates().size());
        assertEquals("name=jenkins", cloud.getServerTemplates().get(0).getImage());
        assertEquals("fsn1", cloud.getServerTemplates().get(0).getLocation());
    }

    @Test
    @ConfiguredWithCode("jcasc.yaml")
    void testExport(JenkinsConfiguredWithCodeRule j) throws Exception {
        final ConfigurationContext ctx = new ConfigurationContext(ConfiguratorRegistry.get());
        final CNode cloud = getJenkinsRoot(ctx).get("clouds");
        assertNotNull(cloud);
    }

    @Test
    @ConfiguredWithCode("jcasc-locations.yaml")
    void testConfigureLocationList(JenkinsConfiguredWithCodeRule j) {
        final HetznerCloud cloud = (HetznerCloud) Jenkins.get().clouds.getByName("hcloud-01");
        assertNotNull(cloud);
        assertEquals(List.of("fsn1", "nbg1"), cloud.getServerTemplates().get(0).getLocations());
        assertEquals("fsn1, nbg1", cloud.getServerTemplates().get(0).getLocation());
    }

    @Test
    @ConfiguredWithCode("jcasc.yaml")
    void testTemplateWithoutNodePropertiesHasEmptyList(JenkinsConfiguredWithCodeRule j) {
        final HetznerCloud cloud = (HetznerCloud) Jenkins.get().clouds.getByName("hcloud-01");
        assertTrue(cloud.getServerTemplates().get(0).getNodeProperties().isEmpty());
    }

    @Test
    @ConfiguredWithCode("jcasc-env.yaml")
    void testConfigureEnvironmentVariables(JenkinsConfiguredWithCodeRule j) {
        final HetznerCloud cloud = (HetznerCloud) Jenkins.get().clouds.getByName("hcloud-env");
        final HetznerServerTemplate withEnv = cloud.getServerTemplates().get(0);
        assertEquals(1, withEnv.getNodeProperties().size());
        final EnvironmentVariablesNodeProperty property =
                withEnv.getNodeProperties().get(EnvironmentVariablesNodeProperty.class);
        assertEquals(Map.of("FOO", "bar", "GREETING", "hello world"), property.getEnvVars());
        assertTrue(cloud.getServerTemplates().get(1).getNodeProperties().isEmpty());
    }

    @Test
    @ConfiguredWithCode("jcasc-env-blocks.yaml")
    void testTwoEnvironmentBlocksSurviveSavingTheForm(JenkinsConfiguredWithCodeRule j) throws Exception {
        final Map<String, String> expected = Map.of("FOO", "second", "ONLY_FIRST", "a", "ONLY_SECOND", "b");
        mockResourceManager("hcloud-blocks");
        final String before = describe("hcloud-blocks");
        assertEquals(expected, environment("hcloud-blocks"));

        final JenkinsRule.WebClient webClient = j.createWebClient();
        final HtmlPage page = webClient.goTo("manage/cloud/hcloud-blocks/configure");
        webClient.waitForBackgroundJavaScript(2000);
        j.submit(page.getFormByName("config"));
        mockResourceManager("hcloud-blocks");
        assertEquals(expected, environment("hcloud-blocks"));

        j.jenkins.reload();
        mockResourceManager("hcloud-blocks");
        assertEquals(expected, environment("hcloud-blocks"));
        assertEquals(before, describe("hcloud-blocks"));

        final List<CNode> properties = exportedTemplates().get(0).asMapping().get("nodeProperties").asSequence();
        assertEquals(1, properties.size());
        assertEquals(expected, exportedVariables(properties.get(0)));
    }

    @Test
    @ConfiguredWithCode("jcasc-env.yaml")
    void testExportEnvironmentVariables(JenkinsConfiguredWithCodeRule j) throws Exception {
        final List<CNode> templates = exportedTemplates();

        final List<CNode> properties = templates.get(0).asMapping().get("nodeProperties").asSequence();
        assertEquals(1, properties.size());
        assertEquals(Map.of("FOO", "bar", "GREETING", "hello world"), exportedVariables(properties.get(0)));
        // the variables are exported under this one name only
        assertEquals(List.of("nodeProperties"), templates.get(0).asMapping().keySet().stream()
                .filter(key -> key.startsWith("nodeProperties"))
                .toList());

        final CNode none = templates.get(1).asMapping().get("nodeProperties");
        assertTrue(none == null || none.asSequence().isEmpty());
    }

    @Test
    void testReloadChangesNewAgentsOnly(JenkinsConfiguredWithCodeRule j) throws Exception {
        final LocalAgents agents = new LocalAgents(j);
        final String previousRemoteFs =
                System.setProperty("RELOAD_REMOTE_FS", j.createTmpDir().getAbsolutePath());
        try {
            configure("jcasc-reload-old.yaml");
            agents.mockResourceManager("hcloud-reload");
            final HetznerServerAgent existing = agents.startAgent("hcloud-reload", "agent-old");

            configure("jcasc-reload-new.yaml");
            agents.mockResourceManager("hcloud-reload");

            assertEquals(Map.of("FOO", "new"), environment("hcloud-reload"));
            assertEquals("old", variableOfBuildOn(j, existing));
            assertEquals("new", variableOfBuildOn(j, agents.startAgent("hcloud-reload", "agent-new")));
        } finally {
            try {
                agents.stopAgents();
            } finally {
                if (previousRemoteFs == null) {
                    System.clearProperty("RELOAD_REMOTE_FS");
                } else {
                    System.setProperty("RELOAD_REMOTE_FS", previousRemoteFs);
                }
            }
        }
    }

    private void configure(String resource) {
        ConfigurationAsCode.get().configure(getClass().getResource(resource).toExternalForm());
    }

    private static String variableOfBuildOn(JenkinsRule j, Node node) throws Exception {
        final FreeStyleProject job = j.createFreeStyleProject();
        job.setAssignedNode(node);
        final CaptureEnvironmentBuilder capture = new CaptureEnvironmentBuilder();
        job.getBuildersList().add(capture);
        j.buildAndAssertSuccess(job);
        return capture.getEnvVars().get("FOO");
    }

    private static List<CNode> exportedTemplates() throws Exception {
        final ConfigurationContext ctx = new ConfigurationContext(ConfiguratorRegistry.get());
        final Mapping cloud = getJenkinsRoot(ctx).get("clouds").asSequence().get(0).asMapping()
                .get("hetzner").asMapping();
        return cloud.get("serverTemplates").asSequence();
    }

    private static Map<String, String> exportedVariables(CNode property) throws Exception {
        final Map<String, String> exported = new LinkedHashMap<>();
        for (CNode entry : property.asMapping().get("envVars").asMapping().get("env").asSequence()) {
            exported.put(entry.asMapping().getScalarValue("key"), entry.asMapping().getScalarValue("value"));
        }
        return exported;
    }

    private static HetznerServerTemplate firstTemplate(String cloudName) {
        return ((HetznerCloud) Jenkins.get().clouds.getByName(cloudName)).getServerTemplates().get(0);
    }

    private static Map<String, String> environment(String cloudName) {
        return firstTemplate(cloudName).getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars();
    }

    private static String describe(String cloudName) {
        final HetznerServerTemplate t = firstTemplate(cloudName);
        return String.join("|", t.getName(), t.getLabelStr(), t.getImage(), t.getLocation(), t.getServerType(),
                String.valueOf(t.getNumExecutors()), String.valueOf(t.getBootDeadline()),
                t.getConnector().getClass().getName(), t.getConnector().getSshCredentialsId());
    }

    /** Keeps {@code OrphanedNodesCleaner} away from Hetzner; saving and reloading create a new cloud object. */
    private static void mockResourceManager(String cloudName) throws Exception {
        final Field field = HetznerCloud.class.getDeclaredField("resourceManager");
        field.setAccessible(true);
        field.set(Jenkins.get().clouds.getByName(cloudName), mock(HetznerCloudResourceManager.class));
    }

    public static class LocalConnector extends LocalAgents.Connector {
        @DataBoundConstructor
        public LocalConnector() {
        }

        @Symbol("local")
        @TestExtension
        public static final class DescriptorImpl extends LocalAgents.Connector.DescriptorImpl {
        }
    }
}
