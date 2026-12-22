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

import cloud.dnation.jenkins.plugins.hetzner.launcher.SshConnectorAsRoot;
import com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.model.Node;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import hudson.util.Secret;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.HtmlButton;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Edits the environment variables of server templates through the real cloud configuration page.
 */
@WithJenkins
class HetznerTemplateEnvironmentFormTest {
    private static final String CLOUD = "hcloud-form";
    private static final String BLOCK = "hudson-slaves-EnvironmentVariablesNodeProperty";

    private JenkinsRule j;
    private JenkinsRule.WebClient webClient;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        webClient = j.createWebClient();
        SystemCredentialsProvider.getInstance().getCredentials().add(new StringCredentialsImpl(
                CredentialsScope.SYSTEM, "api-token", "token", Secret.fromString("not-a-real-token")));
        SystemCredentialsProvider.getInstance().getCredentials().add(new BasicSSHUserPrivateKey(
                CredentialsScope.SYSTEM, "ssh-key", "jenkins",
                new BasicSSHUserPrivateKey.DirectEntryPrivateKeySource("not-a-real-key"), "", "ssh"));
        SystemCredentialsProvider.getInstance().save();
    }

    @Test
    void savingUnchangedTemplateKeepsItAndItsEmptyList() throws Exception {
        addCloud(template("plain"));
        final String before = describe(savedTemplate(0));

        final HtmlPage page = open();
        assertTrue(page.asNormalizedText().contains("Existing agents keep their values"));
        save(page);

        assertTrue(savedTemplate(0).getNodeProperties().isEmpty());
        assertEquals(before, describe(savedTemplate(0)));
    }

    @Test
    void templateSavedWithoutNodePropertiesLoadsAndCanBeEdited() throws Exception {
        addCloud(template("old"));
        final String before = describe(savedTemplate(0));

        // make config.xml look like one written before templates had node properties
        final Path config = j.jenkins.getRootDir().toPath().resolve("config.xml");
        final String xml = Files.readString(config);
        final String tag = HetznerServerTemplate.class.getName();
        final int start = xml.indexOf("<" + tag + ">");
        final int end = xml.indexOf("</" + tag + ">");
        assertTrue(start >= 0 && end > start, xml);
        final String element = xml.substring(start, end);
        final String stripped = element.replaceAll("\\s*<nodeProperties\\s*/>", "");
        assertNotEquals(element, stripped);
        Files.writeString(config, xml.substring(0, start) + stripped + xml.substring(end));
        final String written = Files.readString(config);
        assertFalse(written.substring(start, written.indexOf("</" + tag + ">")).contains("nodeProperties"));

        reload();
        assertTrue(savedTemplate(0).getNodeProperties().isEmpty());

        save(open());
        reload();
        assertTrue(savedTemplate(0).getNodeProperties().isEmpty());
        assertEquals(before, describe(savedTemplate(0)));

        final HtmlPage page = open();
        final DomElement chunk = chunks(page).get(0);
        block(chunk).click();
        addRow(chunk, "FOO", "bar");
        save(page);
        assertEquals(Map.of("FOO", "bar"), savedEnv(0));
        reload();
        assertEquals(Map.of("FOO", "bar"), savedEnv(0));
        assertEquals(before, describe(savedTemplate(0)));
    }

    @Test
    void addsVariablesToAnEmptyTemplate() throws Exception {
        addCloud(template("plain"));
        final HtmlPage page = open();
        final DomElement chunk = chunks(page).get(0);
        assertFalse(block(chunk).isChecked());

        block(chunk).click();
        addRow(chunk, "FOO", "bar");
        addRow(chunk, "GREETING", "hello world");
        save(page);

        assertEquals(Map.of("FOO", "bar", "GREETING", "hello world"), savedEnv(0));
        final DomElement reopened = chunks(open()).get(0);
        assertTrue(block(reopened).isChecked());
        assertEquals(Map.of("FOO", "bar", "GREETING", "hello world"), rows(reopened));
    }

    @Test
    void changesRemovesAndDisablesPresetValues() throws Exception {
        addCloud(template("preset", "FOO", "bar", "KEEP", "me"));

        HtmlPage page = open();
        input(chunks(page).get(0), "FOO").setValue("changed");
        save(page);
        assertEquals(Map.of("FOO", "changed", "KEEP", "me"), savedEnv(0));

        // the values survive reading the configuration from disk again
        j.jenkins.reload();
        mockResourceManager();
        assertEquals(Map.of("FOO", "changed", "KEEP", "me"), savedEnv(0));

        page = open();
        final DomElement row = envRows(chunks(page).get(0)).stream()
                .filter(r -> "FOO".equals(value(r, "env.key")))
                .findFirst().orElseThrow();
        ((HtmlButton) row.querySelector("button.repeatable-delete")).click();
        webClient.waitForBackgroundJavaScript(1000);
        save(page);
        assertEquals(Map.of("KEEP", "me"), savedEnv(0));

        page = open();
        block(chunks(page).get(0)).click();
        save(page);
        assertTrue(savedTemplate(0).getNodeProperties().isEmpty());
    }

    @Test
    void keepsValuesWithTheirOwnTemplate() throws Exception {
        addCloud(template("first", "FOO", "one"), template("second", "FOO", "two", "ONLY", "second"));

        final HtmlPage page = open();
        assertEquals(2, chunks(page).size());
        save(page);
        assertEquals(Map.of("FOO", "one"), savedEnv(0));
        assertEquals(Map.of("FOO", "two", "ONLY", "second"), savedEnv(1));

        final HtmlPage again = open();
        input(chunks(again).get(1), "FOO").setValue("changed");
        save(again);
        assertEquals("first", savedTemplate(0).getName());
        assertEquals(Map.of("FOO", "one"), savedEnv(0));
        assertEquals("second", savedTemplate(1).getName());
        assertEquals(Map.of("FOO", "changed", "ONLY", "second"), savedEnv(1));
    }

    @Test
    void savingKeepsABlockAppendedToTheLiveList() throws Exception {
        addCloud(template("appended", "ONLY_FIRST", "a"));
        // bypasses the setter which merges the blocks, and there is no reload before the form opens
        savedTemplate(0).getNodeProperties().add(new EnvironmentVariablesNodeProperty(
                List.of(new EnvironmentVariablesNodeProperty.Entry("ONLY_SECOND", "b"))));

        final HtmlPage page = open();
        // showing the form leaves the template as it is
        assertEquals(2, savedTemplate(0).getNodeProperties().size());
        save(page);

        assertEquals(1, savedTemplate(0).getNodeProperties().size());
        assertEquals(Map.of("ONLY_FIRST", "a", "ONLY_SECOND", "b"), savedEnv(0));
    }

    @Test
    void templateAddedInTheFormStartsWithoutVariables() throws Exception {
        addCloud(template("preset", "FOO", "bar"));
        final HtmlPage page = open();

        final HtmlButton add = page.getFormByName("config").querySelectorAll("button.repeatable-add").stream()
                .map(HtmlButton.class::cast)
                .filter(button -> chunks(page).stream().noneMatch(chunk -> chunk.isAncestorOf(button)))
                .findFirst().orElseThrow();
        add.click();
        webClient.waitForBackgroundJavaScript(2000);

        assertEquals(2, chunks(page).size());
        final DomElement added = chunks(page).get(1);
        assertFalse(block(added).isChecked());
        assertTrue(rows(added).values().stream().allMatch(String::isEmpty));
    }

    private static HetznerServerTemplate template(String name, String... keysAndValues) throws Exception {
        final HetznerServerTemplate template = new HetznerServerTemplate(name, "java", "name=img", "fsn1", "cx21");
        template.setConnector(new SshConnectorAsRoot("ssh-key"));
        template.setMode(Node.Mode.EXCLUSIVE);
        template.setRemoteFs("/var/lib/jenkins");
        template.setPrefix("agent");
        template.setNumExecutors(3);
        template.setBootDeadline(7);
        template.setNetwork("net=a");
        template.setFirewall("fw=a");
        template.setJvmOpts("-Xmx1g");
        template.setUserData("#cloud-config");
        template.setPlacementGroup("1000");
        template.setVolumeIds("12345");
        template.setAutomountVolumes(true);
        if (keysAndValues.length > 0) {
            final List<EnvironmentVariablesNodeProperty.Entry> entries = new ArrayList<>();
            for (int i = 0; i < keysAndValues.length; i += 2) {
                entries.add(new EnvironmentVariablesNodeProperty.Entry(keysAndValues[i], keysAndValues[i + 1]));
            }
            template.setNodeProperties(List.of(new EnvironmentVariablesNodeProperty(entries)));
        }
        return template;
    }

    private static String describe(HetznerServerTemplate t) {
        return String.join("|", t.getName(), t.getLabelStr(), t.getImage(), t.getLocation(), t.getServerType(),
                String.valueOf(t.getMode()), t.getRemoteFs(), t.getPrefix(), String.valueOf(t.getNumExecutors()),
                String.valueOf(t.getBootDeadline()), t.getNetwork(), t.getFirewall(), t.getJvmOpts(),
                t.getUserData(), t.getPlacementGroup(), t.getVolumeIds(), String.valueOf(t.isAutomountVolumes()),
                t.getConnector().getClass().getName(), t.getConnector().getSshCredentialsId(),
                String.valueOf(t.getConnector().getSshPort()), t.getShutdownPolicy().getClass().getName(),
                t.getPrimaryIp().getClass().getName(), t.getConnectivity().getClass().getName());
    }

    private void addCloud(HetznerServerTemplate... templates) throws Exception {
        j.jenkins.clouds.add(new HetznerCloud(CLOUD, "api-token", "10", new ArrayList<>(List.of(templates))));
        mockResourceManager();
        j.jenkins.save();
    }

    private void reload() throws Exception {
        j.jenkins.reload();
        mockResourceManager();
    }

    private HetznerCloud savedCloud() {
        return (HetznerCloud) j.jenkins.clouds.getByName(CLOUD);
    }

    private HetznerServerTemplate savedTemplate(int index) {
        return savedCloud().getServerTemplates().get(index);
    }

    private Map<String, String> savedEnv(int index) {
        return savedTemplate(index).getNodeProperties().get(EnvironmentVariablesNodeProperty.class).getEnvVars();
    }

    /** Saving and reloading create a new cloud object; keep {@code OrphanedNodesCleaner} away from Hetzner. */
    private void mockResourceManager() throws Exception {
        final java.lang.reflect.Field field = HetznerCloud.class.getDeclaredField("resourceManager");
        field.setAccessible(true);
        field.set(savedCloud(), mock(HetznerCloudResourceManager.class));
    }

    private HtmlPage open() throws Exception {
        final HtmlPage page = webClient.goTo("manage/cloud/" + CLOUD + "/configure");
        webClient.waitForBackgroundJavaScript(2000);
        // clicks on elements in a collapsed section have no effect, so expand all of them like a user would
        for (Object button : page.getFormByName("config").querySelectorAll("button.advanced-button")) {
            ((HtmlButton) button).click();
        }
        webClient.waitForBackgroundJavaScript(1000);
        return page;
    }

    private void save(HtmlPage page) throws Exception {
        final HtmlForm form = page.getFormByName("config");
        j.submit(form);
        mockResourceManager();
    }

    private static List<DomElement> chunks(HtmlPage page) {
        return page.getFormByName("config").querySelectorAll("div[name='serverTemplates']").stream()
                .map(DomElement.class::cast)
                .toList();
    }

    private static HtmlCheckBoxInput block(DomElement chunk) {
        return chunk.querySelector("input[name='" + BLOCK + "']");
    }

    private static List<DomElement> envRows(DomElement chunk) {
        return chunk.querySelectorAll("div[name='env']").stream().map(DomElement.class::cast).toList();
    }

    private static String value(DomNode row, String name) {
        return ((HtmlInput) row.querySelector("input[name='" + name + "']")).getValue();
    }

    private static Map<String, String> rows(DomElement chunk) {
        final Map<String, String> result = new LinkedHashMap<>();
        envRows(chunk).forEach(row -> result.put(value(row, "env.key"), value(row, "env.value")));
        return result;
    }

    private static HtmlInput input(DomElement chunk, String key) {
        return envRows(chunk).stream()
                .filter(row -> key.equals(value(row, "env.key")))
                .map(row -> (HtmlInput) row.querySelector("input[name='env.value']"))
                .findFirst().orElseThrow();
    }

    private void addRow(DomElement chunk, String key, String value) throws Exception {
        final int count = envRows(chunk).size();
        ((HtmlButton) chunk.querySelector("button.repeatable-add")).click();
        webClient.waitForBackgroundJavaScript(1000);
        final List<DomElement> rows = envRows(chunk);
        assertEquals(count + 1, rows.size());
        final DomElement row = rows.get(count);
        ((HtmlInput) row.querySelector("input[name='env.key']")).setValue(key);
        ((HtmlInput) row.querySelector("input[name='env.value']")).setValue(value);
    }
}
