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

import hudson.util.FormValidation;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
