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

import cloud.dnation.jenkins.plugins.hetzner.connect.AbstractConnectivity;
import cloud.dnation.jenkins.plugins.hetzner.launcher.AbstractHetznerSshConnector;
import cloud.dnation.jenkins.plugins.hetzner.primaryip.AbstractPrimaryIpStrategy;
import cloud.dnation.jenkins.plugins.hetzner.shutdown.AbstractShutdownPolicy;
import com.google.common.base.Strings;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.model.Label;
import hudson.model.Saveable;
import hudson.model.Node.Mode;
import hudson.model.labels.LabelAtom;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import hudson.slaves.NodeProperty;
import hudson.slaves.NodePropertyDescriptor;
import hudson.util.DescribableList;
import hudson.util.FormValidation;
import jenkins.model.Jenkins;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.doCheckNonEmpty;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.doCheckPositiveInt;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.verifyFirewall;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.verifyImage;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.verifyLocation;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.verifyNetwork;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.verifyPlacementGroup;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.verifyPrefix;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.verifyServerType;
import static cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.verifyVolumes;
import static cloud.dnation.jenkins.plugins.hetzner.Helper.getStringOrDefault;
import static cloud.dnation.jenkins.plugins.hetzner.HetznerConstants.DEFAULT_REMOTE_FS;

@ToString
@Slf4j
public class HetznerServerTemplate extends AbstractDescribableImpl<HetznerServerTemplate> {
    private static final Pattern PREFIX_RE = Pattern.compile("^[a-z][\\w_-]+$");
    @Getter
    private final String name;

    @Getter
    private final String labelStr;

    @Getter
    private final String image;

    @Getter
    private final String location;

    @Getter
    private final String serverType;

    @Getter
    private transient Set<LabelAtom> labels;

    @Setter(AccessLevel.PACKAGE)
    @Getter(AccessLevel.PACKAGE)
    @NonNull
    private transient HetznerCloud cloud;

    @ToString.Exclude
    private transient CreationBackoff creationBackoff;

    @ToString.Exclude
    private transient LocationFallback locationFallback;

    @Setter(onMethod = @__({@DataBoundSetter}))
    @Getter
    private AbstractHetznerSshConnector connector;

    @Setter(onMethod = @__({@DataBoundSetter}))
    @Getter
    private String remoteFs;

    @Setter(onMethod = @__({@DataBoundSetter}))
    @Getter
    private String placementGroup;

    @Setter(onMethod = @__({@DataBoundSetter}))
    @Getter
    private String userData;

    @Setter(onMethod = @__({@DataBoundSetter}))
    @Getter
    private String jvmOpts;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private int numExecutors;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private int bootDeadline;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private String network;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private String firewall;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private String prefix;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private Mode mode = Mode.EXCLUSIVE;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private AbstractShutdownPolicy shutdownPolicy;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private AbstractPrimaryIpStrategy primaryIp;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private AbstractConnectivity connectivity;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private boolean automountVolumes;

    @Getter
    @Setter(onMethod = @__({@DataBoundSetter}))
    private String volumeIds;

    /**
     * Node properties copied to every agent. Excluded from toString, as variable values may be sensitive.
     */
    @ToString.Exclude
    private DescribableList<NodeProperty<?>, NodePropertyDescriptor> nodeProperties;

    @DataBoundConstructor
    @SuppressFBWarnings("NP_NONNULL_FIELD_NOT_INITIALIZED_IN_CONSTRUCTOR")
    public HetznerServerTemplate(String name, String labelStr, String image,
                                 String location, String serverType) {
        this.name = name;
        this.labelStr = Util.fixNull(labelStr);
        this.image = image;
        this.location = location;
        this.serverType = serverType;
        readResolve();
    }

    /**
     * @return locations in the order they are tried, parsed from the comma-separated {@link #getLocation()}
     */
    public List<String> getLocations() {
        return Helper.nameList(location).stream().distinct().toList();
    }

    /**
     * @return backoff state for failed server creations of this template
     */
    synchronized CreationBackoff getCreationBackoff() {
        if (creationBackoff == null) {
            creationBackoff = new CreationBackoff();
        }
        return creationBackoff;
    }

    synchronized void setCreationBackoff(CreationBackoff creationBackoff) {
        this.creationBackoff = creationBackoff;
    }

    synchronized LocationFallback getLocationFallback() {
        if (locationFallback == null) {
            locationFallback = new LocationFallback();
        }
        return locationFallback;
    }

    /**
     * @return locations to try for the next server, in order; only the first one when volumes are attached,
     * because a volume belongs to a single location
     */
    List<String> getCandidateLocations() {
        final List<String> locations = getLocations();
        if (!Strings.isNullOrEmpty(volumeIds) && locations.size() > 1) {
            log.warn("Template '{}' has Volume IDs, so only location {} is used", name, locations.get(0));
            return List.of(locations.get(0));
        }
        return getLocationFallback().order(locations);
    }

    /**
     * @return node properties of agents provisioned from this template, never null
     */
    @NonNull
    public DescribableList<NodeProperty<?>, NodePropertyDescriptor> getNodeProperties() {
        return nodeProperties;
    }

    /**
     * @param nodeProperties node properties, only environment variables are supported; null means none.
     *                       Several environment variable blocks are merged into one.
     * @throws IllegalArgumentException if any property is null or of an unsupported type
     */
    @DataBoundSetter
    public void setNodeProperties(List<? extends NodeProperty<?>> nodeProperties) throws IOException {
        final List<? extends NodeProperty<?>> properties = Util.fixNull(nodeProperties);
        for (NodeProperty<?> property : properties) {
            if (property == null) {
                throw new IllegalArgumentException("A node property must not be null");
            }
            if (!(property instanceof EnvironmentVariablesNodeProperty)) {
                throw new IllegalArgumentException("Unsupported node property type: "
                        + property.getClass().getName());
            }
        }
        this.nodeProperties.replaceBy(mergeEnvironmentVariables(properties));
    }

    /**
     * Combine all environment variable blocks into one, as the configuration form can only show one block
     * and would drop the others on save. The result is what a permanent agent with several blocks gets:
     * the later block wins for the same name.
     */
    private static List<NodeProperty<?>> mergeEnvironmentVariables(List<? extends NodeProperty<?>> properties) {
        final List<NodeProperty<?>> result = new ArrayList<>();
        final List<EnvironmentVariablesNodeProperty.Entry> entries = new ArrayList<>();
        final List<EnvironmentVariablesNodeProperty> blocks = new ArrayList<>();
        for (NodeProperty<?> property : properties) {
            if (property instanceof EnvironmentVariablesNodeProperty block) {
                blocks.add(block);
                entries.addAll(block.getEnv());
            } else {
                result.add(property);
            }
        }
        if (blocks.size() == 1) {
            result.add(blocks.get(0));
        } else if (!blocks.isEmpty()) {
            result.add(new EnvironmentVariablesNodeProperty(entries));
        }
        return result;
    }

    protected Object readResolve() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        labels = Label.parse(labelStr);
        if (getLocations().isEmpty()) {
            throw new IllegalArgumentException("Location must be specified");
        }
        if (numExecutors == 0) {
            setNumExecutors(HetznerConstants.DEFAULT_NUM_EXECUTORS);
        }
        if (bootDeadline == 0) {
            setBootDeadline(HetznerConstants.DEFAULT_BOOT_DEADLINE);
        }
        if (shutdownPolicy == null) {
            shutdownPolicy = HetznerConstants.DEFAULT_SHUTDOWN_POLICY;
        }
        if (primaryIp == null) {
            primaryIp = HetznerConstants.DEFAULT_PRIMARY_IP_STRATEGY;
        }
        if (connectivity == null ) {
            connectivity = HetznerConstants.DEFAULT_CONNECTIVITY;
        }
        if (placementGroup == null) {
            placementGroup = "";
        }
        if (userData == null) {
            userData = "";
        }
        if (volumeIds == null) {
            volumeIds = "";
        }
        if (prefix == null) {
            prefix = "";
        }
        prefix = prefix.toLowerCase(Locale.ROOT);
        if (nodeProperties == null) {
            nodeProperties = new DescribableList<>(Saveable.NOOP);
        } else {
            nodeProperties = new DescribableList<>(Saveable.NOOP, mergeEnvironmentVariables(nodeProperties));
        }
        return this;
    }

    boolean isPrefixValid() {
        return checkPrefixValue(prefix);
    }

    static boolean checkPrefixValue(String prefixStr) {
        return PREFIX_RE.matcher(prefixStr).matches();
    }

    String generateNodeName() {
        final String prefixStr = isPrefixValid() ? prefix : "hcloud";
        return  prefixStr + "-" + RandomStringUtils.randomAlphanumeric(16)
                .toLowerCase(Locale.ROOT);
    }

    /**
     * Create new {@link HetznerServerAgent}.
     *
     * @param provisioningId ID to track activity of provisioning
     * @param nodeName       name of server
     * @return new agent instance
     */
    HetznerServerAgent createAgent(ProvisioningActivity.Id provisioningId, String nodeName)
            throws IOException, Descriptor.FormException {
        return new HetznerServerAgent(
                provisioningId,
                nodeName,
                getStringOrDefault(remoteFs, DEFAULT_REMOTE_FS),
                connector.createLauncher(),
                cloud,
                this
        );
    }

    @SuppressWarnings("unused")
    @Extension
    public static final class DescriptorImpl extends Descriptor<HetznerServerTemplate> {
        @Override
        @NonNull
        public String getDisplayName() {
            return Messages.serverTemplate_displayName();
        }

        /**
         * The list of a template can be changed without going through its setter. The configuration form can
         * only show one environment variable block, so it gets the blocks merged. This is not a getter of the
         * template, as Configuration as Code would export that as a second attribute.
         *
         * @param template the template shown in the form, null for a new one
         * @return a copy of its node properties with all environment variable blocks merged into one, or null
         */
        @CheckForNull
        public DescribableList<NodeProperty<?>, NodePropertyDescriptor> nodePropertiesForForm(
                @CheckForNull HetznerServerTemplate template) {
            return template == null ? null
                    : new DescribableList<>(Saveable.NOOP, mergeEnvironmentVariables(template.nodeProperties));
        }

        /**
         * @return node property types which can be configured on a server template
         */
        @NonNull
        public List<NodePropertyDescriptor> getNodePropertyDescriptors() {
            return List.of(Jenkins.get()
                    .getDescriptorByType(EnvironmentVariablesNodeProperty.DescriptorImpl.class));
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyPrefix(@QueryParameter String prefix) {
            return verifyPrefix(prefix);
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyLocation(@QueryParameter String location,
                                               @QueryParameter String credentialsId,
                                               @QueryParameter String network) {
            return verifyLocation(location, credentialsId, network).toFormValidation();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyImage(@QueryParameter String image,
                                            @QueryParameter String credentialsId) {
            return verifyImage(image, credentialsId).toFormValidation();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyNetwork(@QueryParameter String network,
                                              @QueryParameter String credentialsId) {
            return verifyNetwork(network, credentialsId).toFormValidation();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyFirewall(@QueryParameter String firewall,
                                              @QueryParameter String credentialsId) {
            return verifyFirewall(firewall, credentialsId).toFormValidation();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyPlacementGroup(@QueryParameter String placementGroup,
                                              @QueryParameter String credentialsId) {
            return verifyPlacementGroup(placementGroup, credentialsId).toFormValidation();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyServerType(@QueryParameter String serverType,
                                                 @QueryParameter String credentialsId) {
            return verifyServerType(serverType, credentialsId).toFormValidation();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyVolumes(@QueryParameter String volumeIds,
                                                 @QueryParameter String credentialsId) {
            return verifyVolumes(volumeIds, credentialsId).toFormValidation();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckImage(@QueryParameter String image) {
            return doCheckNonEmpty(image, "Image");
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckLabelStr(@QueryParameter String labelStr, @QueryParameter Mode mode) {
            if (Strings.isNullOrEmpty(labelStr) && Mode.EXCLUSIVE == mode) {
                return FormValidation.warning("You may want to assign labels to this node;"
                        + " it's marked to only run jobs that are exclusively tied to itself or a label.");
            }
            return FormValidation.ok();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckServerType(@QueryParameter String serverType) {
            return doCheckNonEmpty(serverType, "Server type");
        }

        // this method does not have any side effect, nor does it read any state.
        @SuppressWarnings("lgtm[jenkins/no-permission-check]")
        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckLocation(@QueryParameter String location, @QueryParameter String volumeIds) {
            if (Strings.isNullOrEmpty(location)) {
                return doCheckNonEmpty(location, "Location");
            }
            final List<String> entries = Arrays.stream(location.split(",", -1)).map(String::trim).toList();
            if (entries.contains("")) {
                return FormValidation.error("Location list contains an empty entry");
            }
            final Set<String> seen = new HashSet<>();
            for (String entry : entries) {
                if (!seen.add(entry)) {
                    return FormValidation.error("Location " + entry + " is listed more than once");
                }
            }
            if (!Strings.isNullOrEmpty(volumeIds) && entries.size() > 1) {
                return FormValidation.error("Volumes belong to one location; only the first location is used");
            }
            return FormValidation.ok();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckName(@QueryParameter String name) {
            return doCheckNonEmpty(name, "Name");
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckNumExecutors(@QueryParameter String numExecutors) {
            return doCheckPositiveInt(numExecutors, "Number of executors");
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckBootDeadline(@QueryParameter String bootDeadline) {
            return doCheckPositiveInt(bootDeadline, "Boot deadline");
        }
    }
}
