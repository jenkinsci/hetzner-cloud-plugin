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

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.google.common.annotations.VisibleForTesting;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Computer;
import hudson.model.Descriptor;
import hudson.model.Item;
import hudson.model.Label;
import hudson.model.Node;
import hudson.security.ACL;
import hudson.slaves.AbstractCloudImpl;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.Objects;
import jenkins.model.Jenkins;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedPlannedNode;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

@Slf4j
public class HetznerCloud extends AbstractCloudImpl {
    @Getter
    private final String credentialsId;
    @Getter
    private List<HetznerServerTemplate> serverTemplates;
    @Getter
    private transient HetznerCloudResourceManager resourceManager;
    private transient CreationBackoff listingBackoff;
    private transient ServerOrders serverOrders;

    @DataBoundConstructor
    public HetznerCloud(String name, String credentialsId, String instanceCapStr,
                        List<HetznerServerTemplate> serverTemplates) {
        super(name, instanceCapStr);
        this.credentialsId = credentialsId;
        this.serverTemplates = serverTemplates;
        readResolve();
    }

    /**
     * Pick random template from provided list.
     *
     * @param matchingTemplates List of all matching templates.
     * @return picked template
     */
    private static HetznerServerTemplate pickTemplate(List<HetznerServerTemplate> matchingTemplates) {
        if (matchingTemplates.size() == 1) {
            return matchingTemplates.get(0);
        }
        final List<HetznerServerTemplate> shuffled = new ArrayList<>(matchingTemplates);
        Collections.shuffle(shuffled);
        return shuffled.get(0);
    }

    @DataBoundSetter
    public void setServerTemplates(List<HetznerServerTemplate> serverTemplates) {
      this.serverTemplates = Objects.requireNonNullElse(serverTemplates, Collections.emptyList());
        readResolve();
    }

    protected Object readResolve() {
        resourceManager = HetznerCloudResourceManager.create(credentialsId);
        if (serverTemplates == null) {
            setServerTemplates(Collections.emptyList());
        }
        for (HetznerServerTemplate template : serverTemplates) {
            template.setCloud(this);
            template.readResolve();
        }
        return this;
    }

    /**
     * @return backoff state for failed server listings, shared by all templates of this cloud
     */
    synchronized CreationBackoff getListingBackoff() {
        if (listingBackoff == null) {
            listingBackoff = new CreationBackoff();
        }
        return listingBackoff;
    }

    synchronized void setListingBackoff(CreationBackoff listingBackoff) {
        this.listingBackoff = listingBackoff;
    }

    // Jenkins provisions labels concurrently, so listings can overlap. One that ends after another has
    // already started a pause neither extends nor ends that pause.
    private void listingFailed(Exception e) {
        final CreationBackoff backoff = getListingBackoff();
        synchronized (backoff) {
            if (backoff.isActive()) {
                log.debug("Unable to list servers of cloud {}, which is already paused", name, e);
                return;
            }
            final Duration delay = backoff.recordFailure();
            log.warn("Unable to list servers of cloud {} ({} failures in a row), not provisioning for {} seconds",
                    name, backoff.getFailures(), delay.toSeconds(), e);
        }
    }

    private void listingSucceeded() {
        final CreationBackoff backoff = getListingBackoff();
        synchronized (backoff) {
            if (!backoff.isActive()) {
                backoff.recordSuccess();
            }
        }
    }

    /**
     * @return servers ordered under the name of this cloud that a listing may not show yet, shared with
     * every other object of that name, see {@link ServerOrders#of(Jenkins, String)}
     */
    synchronized ServerOrders getServerOrders() {
        return serverOrders != null ? serverOrders : ServerOrders.of(Jenkins.get(), name);
    }

    synchronized void setServerOrders(ServerOrders serverOrders) {
        this.serverOrders = serverOrders;
    }

    @VisibleForTesting
    Future<Node> submit(Callable<Node> task) {
        return Computer.threadPoolForRemoting.submit(task);
    }

    @VisibleForTesting
    int getPendingProvisions() {
        return getServerOrders().pendingCount();
    }

    @Override
    public Collection<PlannedNode> provision(CloudState state, int excessWorkload) {
        log.debug("provision(cloud={},label={},excessWorkload={})", name, state.getLabel(), excessWorkload);
        final List<PlannedNode> plannedNodes = new ArrayList<>();
        final Label label = state.getLabel();
        final List<HetznerServerTemplate> matchingTemplates = getTemplates(label);
        if (matchingTemplates.isEmpty() || excessWorkload <= 0) {
            return plannedNodes;
        }
        final Jenkins jenkinsInstance = Jenkins.get();
        // One server listing per call. It is opened before the servers are fetched, so that every server
        // created from then on is still counted for this call, see ServerOrders.
        try (ServerOrders.Listing listing = getServerOrders().startListing()) {
            try {
                listing.record(resourceManager.fetchAllServers(name));
            } catch (IOException | RuntimeException e) {
                // An exception thrown from here ends the NodeProvisioner run for all clouds, not only this one.
                listingFailed(e);
                return plannedNodes;
            }
            listingSucceeded();
            final int instanceCap = getInstanceCap();
            while (excessWorkload > 0) {
                if (jenkinsInstance.isQuietingDown() || jenkinsInstance.isTerminating()) {
                    log.warn("Jenkins is going down, no new nodes will be provisioned");
                    break;
                }
                final HetznerServerTemplate template = pickTemplate(matchingTemplates);
                final String serverName = template.generateNodeName();
                final ServerOrders.Order order = listing.tryReserve(serverName, instanceCap);
                if (order == null) {
                    log.warn("Cloud capacity reached ({}). Has {} VMs running and {} more on order, "
                                    + "but want {} more executors",
                            instanceCap, listing.getRunning(), listing.outstanding(), excessWorkload);
                    break;
                }
                boolean submitted = false;
                try {
                    // Look only after reserving: an order reserved before a new object is published is
                    // visible to that object, one reserved after it is withdrawn here.
                    if (isSuperseded(jenkinsInstance)) {
                        log.info("Cloud {} has been replaced, not ordering with its old configuration", name);
                        break;
                    }
                    log.info("Creating new agent with {} executors, have {} running VMs and {} on order",
                            template.getNumExecutors(), listing.getRunning(), listing.outstanding());
                    final ProvisioningActivity.Id provisioningId = new ProvisioningActivity.Id(name, template.getName(),
                            serverName);
                    final HetznerServerAgent agent = template.createAgent(provisioningId, serverName);
                    agent.setMode(template.getMode());
                    final Future<Node> node = submit(new NodeCallable(agent, this, order));
                    submitted = true;
                    plannedNodes.add(new TrackedPlannedNode(provisioningId, agent.getNumExecutors(), node));
                    excessWorkload -= agent.getNumExecutors();
                } finally {
                    if (!submitted) {
                        order.release();
                    }
                }
            }
        } catch (IOException | Descriptor.FormException e) {
            log.error("Unable to provision node", e);
        }
        return plannedNodes;
    }

    /**
     * @return whether Jenkins has another cloud object under this name. {@code false} if it has none, as
     * after a deletion or a rename.
     */
    private boolean isSuperseded(Jenkins jenkins) {
        final Cloud current = jenkins.getCloud(name);
        return current != null && current != this;
    }

    @Override
    public boolean canProvision(CloudState state) {
        return !getTemplates(state.getLabel()).isEmpty();
    }

    /**
     * Jenkins caches this answer per label and does not provision labels without a cloud, so it must not
     * depend on a pause, which would then outlast its delay.
     */
    @Override
    public boolean canProvision(Label label) {
        return serverTemplates.stream().anyMatch(t -> matches(t, label));
    }

    /**
     * Templates that match the label and are not backing off after a failed server creation. Empty
     * while the whole cloud is backing off after a failed server listing.
     */
    private List<HetznerServerTemplate> getTemplates(Label label) {
        if (getListingBackoff().isActive()) {
            return Collections.emptyList();
        }
        return serverTemplates.stream()
                .filter(t -> !t.getCreationBackoff().isActive())
                .filter(t -> matches(t, label))
                .collect(Collectors.toList());
    }

    private static boolean matches(HetznerServerTemplate template, Label label) {
        //no labels has been provided in template
        if (template.getLabels().isEmpty()) {
            return Node.Mode.NORMAL.equals(template.getMode());
        }
        if (Node.Mode.NORMAL.equals(template.getMode())) {
            return label == null || label.matches(template.getLabels());
        }
        return label != null && label.matches(template.getLabels());
    }

    @SuppressWarnings("unused")
    @Extension
    public static class DescriptorImpl extends Descriptor<Cloud> {
        @Override
        @NonNull
        public String getDisplayName() {
            return Messages.plugin_displayName();
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doVerifyConfiguration(@QueryParameter String credentialsId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            final ConfigurationValidator.ValidationResult result = ConfigurationValidator.validateCloudConfig(credentialsId);
            if (result.isSuccess()) {
                return FormValidation.ok(Messages.cloudConfigPassed());
            } else {
                return FormValidation.error(result.getMessage());
            }
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doCheckCloudName(@QueryParameter String name) {
            if (Helper.isValidLabelValue(name)) {
                return FormValidation.ok();
            }
            return FormValidation.error("Cloud name is not a valid label value: %s", name);
        }

        @Restricted(NoExternalUse.class)
        @RequirePOST
        public ListBoxModel doFillCredentialsIdItems(@AncestorInPath Item owner) {
            final StandardListBoxModel result = new StandardListBoxModel();
            if (owner == null) {
                if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                    return result;
                }
            } else {
                if (!owner.hasPermission(Item.EXTENDED_READ)
                        && !owner.hasPermission(CredentialsProvider.USE_ITEM)) {
                    return result;
                }
            }
            return new StandardListBoxModel()
                    .includeEmptyValue()
                    .includeMatchingAs(ACL.SYSTEM2, owner, StringCredentialsImpl.class,
                            Collections.emptyList(), CredentialsMatchers.always());
        }
    }
}
