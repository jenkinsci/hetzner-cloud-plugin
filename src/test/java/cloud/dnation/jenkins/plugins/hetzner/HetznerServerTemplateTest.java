/*
 *     Copyright 2025 https://dnation.cloud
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
import hudson.tools.ToolLocationNodeProperty;
import hudson.util.FormValidation;
import jenkins.model.Jenkins;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@WithJenkins
@Slf4j
public class HetznerServerTemplateTest {
    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }
    @Test
    public void testValidPrefix() {
        var tmpl  = new HetznerServerTemplate("my-template-1", "lbl", "img", "loc", "cx12");
        tmpl.setPrefix("myprefix1");
        assertTrue(tmpl.isPrefixValid());
        assertTrue(tmpl.generateNodeName().startsWith("myprefix1-"));
        tmpl.setPrefix("0");
        assertFalse(tmpl.isPrefixValid());
        assertTrue(tmpl.generateNodeName().startsWith("hcloud-"));
        tmpl.setPrefix("");
        assertFalse(tmpl.isPrefixValid());
    }

    @Test
    public void testLocationListParsed() {
        var tmpl = new HetznerServerTemplate("tmpl", "lbl", "img", "fsn1, nbg1", "cx12");
        assertEquals(List.of("fsn1", "nbg1"), tmpl.getLocations());
        assertEquals("fsn1, nbg1", tmpl.getLocation());
    }

    @Test
    public void testLocationListIgnoresBlankEntries() {
        var tmpl = new HetznerServerTemplate("tmpl", "lbl", "img", "fsn1,", "cx12");
        assertEquals(List.of("fsn1"), tmpl.getLocations());
    }

    @Test
    public void testLegacySingleValueUnchanged() {
        var tmpl = new HetznerServerTemplate("tmpl", "lbl", "img", "nbg1-dc3", "cx12");
        assertEquals(List.of("nbg1-dc3"), tmpl.getLocations());
        assertEquals("nbg1-dc3", tmpl.getLocation());
    }

    @Test
    public void testBlankLocationListRejected() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> new HetznerServerTemplate("tmpl", "lbl", "img", " , ", "cx12"));
        assertEquals("Location must be specified", e.getMessage());
    }

    @Test
    public void testVolumesUseFirstLocationOnly() {
        var tmpl = new HetznerServerTemplate("tmpl", "lbl", "img", "fsn1, nbg1", "cx12");
        tmpl.setVolumeIds("123");
        assertEquals(List.of("fsn1"), tmpl.getCandidateLocations());
    }

    @Test
    public void testCandidateLocationsFollowBackoff() {
        var tmpl = new HetznerServerTemplate("tmpl", "lbl", "img", "fsn1, nbg1", "cx12");
        assertEquals(List.of("fsn1", "nbg1"), tmpl.getCandidateLocations());
        tmpl.getLocationFallback().run(List.of("fsn1", "nbg1"), location -> {
            if ("fsn1".equals(location)) {
                throw new ServerCreationException("resource_unavailable", "no capacity");
            }
            return location;
        });
        assertEquals(List.of("nbg1", "fsn1"), tmpl.getCandidateLocations());
    }

    private FormValidation checkLocation(String location, String volumeIds) {
        return j.jenkins.getDescriptorByType(HetznerServerTemplate.DescriptorImpl.class)
                .doCheckLocation(location, volumeIds);
    }

    @Test
    public void testCheckLocationAcceptsList() {
        assertEquals(FormValidation.Kind.OK, checkLocation("fsn1, nbg1", "").kind);
    }

    @Test
    public void testCheckLocationRejectsEmptyEntry() {
        var result = checkLocation("fsn1, ,nbg1", "");
        assertEquals(FormValidation.Kind.ERROR, result.kind);
        assertEquals("Location list contains an empty entry", result.getMessage());
    }

    @Test
    public void testCheckLocationRejectsDuplicate() {
        var result = checkLocation("fsn1, fsn1", "");
        assertEquals(FormValidation.Kind.ERROR, result.kind);
        assertEquals("Location fsn1 is listed more than once", result.getMessage());
    }

    @Test
    public void testCheckLocationWithVolumes() {
        var result = checkLocation("fsn1, nbg1", "123");
        assertEquals(FormValidation.Kind.ERROR, result.kind);
        assertEquals("Volumes belong to one location; only the first location is used", result.getMessage());
        assertEquals(FormValidation.Kind.OK, checkLocation("fsn1", "123").kind);
    }

    @Test
    public void testCheckLocationEmpty() {
        assertEquals(FormValidation.Kind.ERROR, checkLocation("", "").kind);
    }

    @Test
    public void testDuplicateLocationsTriedOnce() {
        var tmpl = new HetznerServerTemplate("tmpl", "lbl", "img", "fsn1, fsn1, nbg1", "cx12");
        assertEquals(List.of("fsn1", "nbg1"), tmpl.getLocations());
    }

    @Test
    void newTemplateHasEmptyNodeProperties() {
        assertTrue(createTemplate().getNodeProperties().isEmpty());
    }

    @Test
    void templateSavedWithoutNodePropertiesLoadsWithEmptyList() throws Exception {
        String xml = Jenkins.XSTREAM2.toXML(createTemplate())
                .replaceAll("(?s)<nodeProperties\\s*/>|<nodeProperties>.*?</nodeProperties>", "");
        assertFalse(xml.contains("nodeProperties"));

        var loaded = (HetznerServerTemplate) Jenkins.XSTREAM2.fromXML(xml);

        assertTrue(loaded.getNodeProperties().isEmpty());
    }

    @Test
    void environmentVariablesSurviveXStreamRoundTrip() throws Exception {
        HetznerServerTemplate template = createTemplate();
        template.setNodeProperties(List.of(envProperty("bar")));

        var loaded = (HetznerServerTemplate) Jenkins.XSTREAM2.fromXML(Jenkins.XSTREAM2.toXML(template));

        var property = loaded.getNodeProperties().get(EnvironmentVariablesNodeProperty.class);
        assertEquals("bar", property.getEnvVars().get("FOO"));
        loaded.setNodeProperties(List.of(envProperty("baz")));
        assertEquals("baz", loaded.getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars().get("FOO"));
    }

    @Test
    void nullNodePropertiesGiveEmptyList() throws Exception {
        HetznerServerTemplate template = createTemplate();
        template.setNodeProperties(List.of(envProperty("bar")));

        template.setNodeProperties(null);

        assertTrue(template.getNodeProperties().isEmpty());
    }

    @Test
    void otherNodePropertyTypeIsRejected() throws Exception {
        HetznerServerTemplate template = createTemplate();
        template.setNodeProperties(List.of(envProperty("bar")));

        var e = assertThrows(IllegalArgumentException.class, () -> template.setNodeProperties(
                List.of(envProperty("baz"), new ToolLocationNodeProperty())));

        assertTrue(e.getMessage().contains(ToolLocationNodeProperty.class.getName()), e.getMessage());
        assertEquals("bar", template.getNodeProperties()
                .get(EnvironmentVariablesNodeProperty.class).getEnvVars().get("FOO"));
    }

    @Test
    void severalEnvironmentBlocksAreMergedAndTheLaterOneWins() throws Exception {
        HetznerServerTemplate template = createTemplate();

        template.setNodeProperties(List.of(
                envProperty("FOO", "first", "ONLY_FIRST", "a"),
                envProperty("foo", "second", "ONLY_SECOND", "b")));

        assertMerged(template);
    }

    @Test
    void templateSavedWithTwoEnvironmentBlocksIsMergedOnLoad() throws Exception {
        HetznerServerTemplate template = createTemplate();
        template.setNodeProperties(List.of(envProperty("FOO", "first", "ONLY_FIRST", "a")));
        template.getNodeProperties().add(envProperty("foo", "second", "ONLY_SECOND", "b"));
        String xml = Jenkins.XSTREAM2.toXML(template);
        assertEquals(3, xml.split("<hudson.slaves.EnvironmentVariablesNodeProperty>", -1).length, xml);

        var loaded = (HetznerServerTemplate) Jenkins.XSTREAM2.fromXML(xml);

        assertMerged(loaded);
    }

    /** The setter rejects other types, but they can get into the list directly or through config.xml. */
    @Test
    void mergingBlocksOnLoadKeepsAPropertyOfAnotherType() throws Exception {
        HetznerServerTemplate template = createTemplate();
        template.setNodeProperties(List.of(envProperty("FOO", "first", "ONLY_FIRST", "a")));
        template.getNodeProperties().add(new ToolLocationNodeProperty());
        template.getNodeProperties().add(envProperty("foo", "second", "ONLY_SECOND", "b"));

        var loaded = (HetznerServerTemplate) Jenkins.XSTREAM2.fromXML(Jenkins.XSTREAM2.toXML(template));

        assertEquals(2, loaded.getNodeProperties().size());
        assertNotNull(loaded.getNodeProperties().get(ToolLocationNodeProperty.class));
        assertEquals(Map.of("FOO", "second", "ONLY_FIRST", "a", "ONLY_SECOND", "b"),
                loaded.getNodeProperties().get(EnvironmentVariablesNodeProperty.class).getEnvVars());
    }

    @Test
    void nullNodePropertyEntryIsRejected() {
        HetznerServerTemplate template = createTemplate();

        var e = assertThrows(IllegalArgumentException.class,
                () -> template.setNodeProperties(Arrays.asList(envProperty("bar"), null)));

        assertTrue(e.getMessage().contains("null"), e.getMessage());
    }

    private static void assertMerged(HetznerServerTemplate template) {
        assertEquals(1, template.getNodeProperties().size());
        assertEquals(Map.of("FOO", "second", "ONLY_FIRST", "a", "ONLY_SECOND", "b"),
                template.getNodeProperties().get(EnvironmentVariablesNodeProperty.class).getEnvVars());
    }

    private static EnvironmentVariablesNodeProperty envProperty(String key, String value,
                                                                String otherKey, String otherValue) {
        return new EnvironmentVariablesNodeProperty(
                new EnvironmentVariablesNodeProperty.Entry(key, value),
                new EnvironmentVariablesNodeProperty.Entry(otherKey, otherValue));
    }

    @Test
    void descriptorOffersOnlyEnvironmentVariables() {
        var descriptor = j.jenkins.getDescriptorByType(HetznerServerTemplate.DescriptorImpl.class);

        assertEquals(List.of(j.jenkins.getDescriptorByType(EnvironmentVariablesNodeProperty.DescriptorImpl.class)),
                descriptor.getNodePropertyDescriptors());
    }

    private static HetznerServerTemplate createTemplate() {
        return new HetznerServerTemplate("tmpl", "lbl", "img", "loc", "cx12");
    }

    private static EnvironmentVariablesNodeProperty envProperty(String value) {
        return new EnvironmentVariablesNodeProperty(new EnvironmentVariablesNodeProperty.Entry("FOO", value));
    }
}
