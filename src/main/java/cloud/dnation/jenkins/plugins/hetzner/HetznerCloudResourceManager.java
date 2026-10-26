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

import cloud.dnation.hetznerclient.AbstractSearchResponse;
import cloud.dnation.hetznerclient.ActionDetail;
import cloud.dnation.hetznerclient.ActionResponse;
import cloud.dnation.hetznerclient.ClientFactory;
import cloud.dnation.hetznerclient.CreateServerFirewallsRequest;
import cloud.dnation.hetznerclient.CreateServerRequest;
import cloud.dnation.hetznerclient.CreateServerResponse;
import cloud.dnation.hetznerclient.CreateSshKeyRequest;
import cloud.dnation.hetznerclient.CreateSshKeyResponse;
import cloud.dnation.hetznerclient.GetFirewallsBySelectorResponse;
import cloud.dnation.hetznerclient.GetImagesBySelectorResponse;
import cloud.dnation.hetznerclient.GetNetworksBySelectorResponse;
import cloud.dnation.hetznerclient.GetPlacementGroupsResponse;
import cloud.dnation.hetznerclient.GetServerByIdResponse;
import cloud.dnation.hetznerclient.GetSshKeysBySelectorResponse;
import cloud.dnation.hetznerclient.HetznerApi;
import cloud.dnation.hetznerclient.IdentifiableResource;
import cloud.dnation.hetznerclient.PagedResourceHelper;
import cloud.dnation.hetznerclient.PublicNetRequest;
import cloud.dnation.hetznerclient.ServerDetail;
import cloud.dnation.hetznerclient.SshKeyDetail;
import cloud.dnation.jenkins.plugins.hetzner.connect.ConnectivityType;
import com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.util.Secret;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import retrofit2.Call;
import retrofit2.Response;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import static cloud.dnation.jenkins.plugins.hetzner.Helper.assertSshKey;
import static cloud.dnation.jenkins.plugins.hetzner.Helper.assertValidResponse;
import static cloud.dnation.jenkins.plugins.hetzner.Helper.getPayload;
import static cloud.dnation.jenkins.plugins.hetzner.Helper.getSSHPublicKeyFromPrivate;
import static cloud.dnation.jenkins.plugins.hetzner.HetznerConstants.LABEL_VALUE_PLUGIN;

@RequiredArgsConstructor
@Slf4j
public class HetznerCloudResourceManager {
    @NonNull
    private final String credentialsId;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    /**
     * Limit for a whole create request and for a whole request for an action status. The read timeout of
     * the client alone does not end a response that arrives in small pieces. Far above the usual time.
     */
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(60);
    private volatile Duration callTimeout = CALL_TIMEOUT;

    @VisibleForTesting
    void setCallTimeout(Duration callTimeout) {
        this.callTimeout = callTimeout;
    }

    public static HetznerCloudResourceManager create(String credentialsId) {
        return new HetznerCloudResourceManager(credentialsId);
    }

    private static Map<String, String> createLabelsForServer(String cloudName) {
        final LinkedHashMap<String, String> ret = new LinkedHashMap<>();
        ret.put(HetznerConstants.LABEL_MANAGED_BY, LABEL_VALUE_PLUGIN);
        ret.put(HetznerConstants.LABEL_CLOUD_NAME, cloudName);
        return ret;
    }

    private static Map<String, String> createLabelsForSshKey(String credentialsId) {
        return ImmutableMap.<String, String>builder()
                .put(HetznerConstants.LABEL_MANAGED_BY, LABEL_VALUE_PLUGIN)
                .put(HetznerConstants.LABEL_CREDENTIALS_ID, credentialsId)
                .build();
    }

    /**
     * Build label expression to query SSH key for server in particular cloud.
     *
     * @param credentialsId ID of credentials for SSH access to server
     * @return label expression
     */
    @VisibleForTesting
    static String buildLabelExpressionForSshKey(String credentialsId) {
        return createLabelsForSshKey(credentialsId)
                .entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(","));
    }

    private HetznerApi proxy() {
        return ClientFactory.create(JenkinsSecretTokenProvider.forCredentialsId(credentialsId));
    }

    /**
     * Attempt to obtain image ID based on label expression.
     * It's expected that provided label expression resolves to single image.
     *
     * @param labelExpression label expression used to filter image
     * @return image ID
     * @throws IOException              if fails to make API call
     * @throws IllegalStateException    if there was invalid response from API server
     * @throws IllegalArgumentException if label expression didn't yield single image
     */
    private long getImageIdForLabelExpression(String labelExpression) throws IOException {
        return searchResourceByLabelExpression(labelExpression, proxy()::getImagesBySelector,
                GetImagesBySelectorResponse::getImages);
    }

    /**
     * Attempt to obtain network ID based on label expression.
     * It's expected that provided label expression resolves to single network.
     *
     * @param labelExpression label expression used to filter network
     * @return network ID
     * @throws IOException              if fails to make API call
     * @throws IllegalStateException    if there was invalid response from API server
     * @throws IllegalArgumentException if label expression didn't yield single network
     */
    private long getNetworkIdForLabelExpression(String labelExpression) throws IOException {
        return searchResourceByLabelExpression(labelExpression, proxy()::getNetworkBySelector,
                GetNetworksBySelectorResponse::getNetworks);
    }

    /**
     * Attempt to obtain firewall ID based on label expression.
     * It's expected that provided label expression resolves to single firewall.
     *
     * @param labelExpression label expression used to filter firewall
     * @return firewall ID
     * @throws IOException              if fails to make API call
     * @throws IllegalStateException    if there was invalid response from API server
     * @throws IllegalArgumentException if label expression didn't yield single firewall
     */
    private long getFirewallIdForLabelExpression(String labelExpression) throws IOException {
        return searchResourceByLabelExpression(labelExpression, proxy()::getFirewallsBySelector,
                GetFirewallsBySelectorResponse::getFirewalls);
    }

    /**
     * Attempt to obtain placement group based on label expression.
     * It's expected that provided label expression resolves to single placement group.
     *
     * @param labelExpression label expression used to filter placement group
     * @return placement group ID
     * @throws IOException              if fails to make API call
     * @throws IllegalStateException    if there was invalid response from API server
     * @throws IllegalArgumentException if label expression didn't yield single placement group
     */
    private long getPlacementGroupForLabelExpression(String labelExpression) throws IOException {
        return searchResourceByLabelExpression(labelExpression, proxy()::getPlacementGroups,
                GetPlacementGroupsResponse::getPlacementGroups);
    }

    private <R extends AbstractSearchResponse, I extends IdentifiableResource> long searchResourceByLabelExpression(
            String labelExpression,
            Function<String, Call<R>> searchFunction,
            Function<R, List<I>> getItemsFunction) throws IOException {
        log.info("Trying to find single resource for label expression '{}'", labelExpression);
        final Response<R> response = searchFunction.apply(labelExpression).execute();
        assertValidResponse(response);
        List<I> items = getPayload(response, getItemsFunction);
        Preconditions.checkArgument(items.size() == 1,
                "No exact match found for expression '%s', results %d",
                labelExpression, items.size());
        return Iterables.getOnlyElement(items).getId();
    }

    /**
     * Poll a Hetzner action until it reaches a terminal state ("success" or "error").
     *
     * @param actionId      the action ID to poll
     * @param timeoutMillis maximum time to wait before giving up
     * @param intervalMillis time between polls
     * @return the final {@link ActionDetail}
     * @throws IOException           if an API call fails
     * @throws ActionFailedException if the action finished with status "error"
     * @throws IllegalStateException if the action did not complete within the timeout, or the API did not
     *                               answer the request for it with success
     */
    public ActionDetail waitForAction(long actionId, long timeoutMillis, long intervalMillis)
            throws IOException, InterruptedException {
        final long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            final Call<ActionResponse> call = proxy().getActionById(actionId);
            // not longer than the time that is left, but long enough for one request
            final long limit = callTimeout.toMillis();
            call.timeout().timeout(Math.max(Math.min(1_000, limit),
                    Math.min(limit, deadline - System.currentTimeMillis())), TimeUnit.MILLISECONDS);
            final Response<ActionResponse> response = call.execute();
            final ActionDetail action = assertValidResponse(response, ActionResponse::getAction);
            final String status = action.getStatus();
            if ("success".equals(status)) {
                return action;
            }
            if ("error".equals(status)) {
                String errorMsg = action.getError() != null ? action.getError().getMessage() : "unknown";
                throw new ActionFailedException(
                        String.format("Hetzner action %d failed: %s", actionId, errorMsg));
            }
            log.debug("Action {} progress: {}%, status: {}", actionId, action.getProgress(), status);
            Thread.sleep(intervalMillis);
        }
        throw new IllegalStateException(
                String.format("Hetzner action %d did not complete within %d ms", actionId, timeoutMillis));
    }

    /**
     * Destroy server.
     *
     * @param server server instance to remove from cloud
     */
    public void destroyServer(ServerDetail server) {
        final long serverId = server.getId();
        final HetznerApi client = proxy();
        try {
            final Response<ActionResponse> powerOffResponse = client.powerOffServer(serverId).execute();
            final ActionDetail powerOffAction = assertValidResponse(powerOffResponse, ActionResponse::getAction);
            log.info("Power off initiated for server with ID = {} (action {}), waiting for completion...",
                    serverId, powerOffAction.getId());

            try {
                waitForAction(powerOffAction.getId(), 300_000, 5_000);
                log.info("Server with ID = {} is now powered off, proceeding with deletion", serverId);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Interrupted while waiting for server {} shutdown", serverId);
            } catch (IllegalStateException e) {
                log.warn("Power-off action for server {} did not complete cleanly, proceeding with deletion anyway: {}",
                        serverId, e.getMessage());
            }

            // Delete the server
            assertValidResponse(client.deleteServer(serverId).execute());
            log.info("Server with ID = {} successfully deleted", serverId);
        } catch (Exception e) {
            // Catch ALL exceptions (IOException, IllegalStateException from
            // assertValidResponse on HTTP 429/412, and any other RuntimeException).
            // This method is called from _terminate() and OrphanedNodesCleaner,
            // both running inside periodic timers. An unchecked exception here
            // kills the timer thread permanently, disabling idle cleanup for
            // ALL nodes on this Jenkins instance.
            // The OrphanedNodesCleaner will retry deletion on its next hourly run.
            log.error("Unable to destroy server with ID = {} (name={}). "
                    + "Server may become orphaned and will be retried by OrphanedNodesCleaner.",
                    serverId, server.getName(), e);
        }
    }

    /**
     * Get or create SSH key in cloud for given credentialsId derived from server template.
     *
     * @param template instance of {@link HetznerServerTemplate} to get credentialsId from
     * @return SshKeyDetail
     */
    private SshKeyDetail getOrCreateSshKey(HetznerServerTemplate template) throws IOException {
        final HetznerApi client = proxy();
        final String credentialsId = template.getConnector().getSshCredentialsId();

        final BasicSSHUserPrivateKey privateKey = assertSshKey(credentialsId);
        final Response<GetSshKeysBySelectorResponse> searchResponse = client.getSshKeysBySelector(
                        buildLabelExpressionForSshKey(credentialsId))
                .execute();
        assertValidResponse(searchResponse);
        final List<SshKeyDetail> sshKeys = getPayload(searchResponse, GetSshKeysBySelectorResponse::getSshKeys);
        if (!sshKeys.isEmpty()) {
            return Iterables.getOnlyElement(sshKeys);
        }
        final String publicKey = getSSHPublicKeyFromPrivate(privateKey.getPrivateKey(),
                Secret.toString(privateKey.getPassphrase()));
        final Response<CreateSshKeyResponse> createResponse = proxy().createSshKey(new CreateSshKeyRequest()
                        .labels(createLabelsForSshKey(credentialsId))
                        .name(template.getConnector().getSshCredentialsId())
                        .publicKey(publicKey))
                .execute();
        return assertValidResponse(createResponse, CreateSshKeyResponse::getSshKey);
    }

    /**
     * Update {@link HetznerServerInfo} with fresh data from cloud.
     *
     * @param info server info
     * @return ServerDetail
     * @throws IllegalArgumentException if server didn't respond with code HTTP200
     * @throws IllegalStateException    if API call fails
     */
    public HetznerServerInfo refreshServerInfo(HetznerServerInfo info) throws IOException {
        final Response<GetServerByIdResponse> response = proxy().getServer(info.getServerDetail().getId())
                .execute();
        info.setServerDetail(assertValidResponse(response, GetServerByIdResponse::getServer));
        return info;
    }

    @SneakyThrows
    private void configurePrivateNetwork(CreateServerRequest req, String network) {
        if (!Strings.isNullOrEmpty(network)) {
            final long networkId;
            if (Helper.isPossiblyLong(network)) {
                networkId = Long.parseLong(network);
            } else {
                networkId = getNetworkIdForLabelExpression(network);
            }
            req.setNetworks(Lists.newArrayList(networkId));
        }
    }

    @VisibleForTesting
    static void customizeNetworking(ConnectivityType ct, CreateServerRequest req, String network,
                             BiConsumer<CreateServerRequest, String> privateNetConfig) throws IOException {
        req.setPublicNet(new PublicNetRequest());
        req.getPublicNet().setEnableIpv4(false);
        req.getPublicNet().setEnableIpv6(false);
        switch (ct) {
            case PRIVATE:
                privateNetConfig.accept(req, network);
                break;

            case BOTH:
                req.getPublicNet().setEnableIpv4(true);
                req.getPublicNet().setEnableIpv6(true);
                privateNetConfig.accept(req, network);
                break;

            case BOTH_V6:
                req.getPublicNet().setEnableIpv6(true);
                privateNetConfig.accept(req, network);
                break;

            case PUBLIC:
                req.getPublicNet().setEnableIpv4(true);
                req.getPublicNet().setEnableIpv6(true);
                break;

            case PUBLIC_V6:
                req.getPublicNet().setEnableIpv6(true);
                break;

            default:
                throw new IllegalArgumentException("Unknown connectivity type: " + ct);
        }
    }

    /**
     * Create new server instance.
     *
     * @param agent agent instance
     * @return instance of {@link CreateServerResponse}
     */
    public HetznerServerInfo createServer(HetznerServerAgent agent) {
        try {
            lock.writeLock().lock();
            final SshKeyDetail sshKey = getOrCreateSshKey(agent.getTemplate());
            final String imageId;
            //check if image is label expression
            if (agent.getTemplate().getImage().contains("=")) {
                //if so, query image ID
                imageId = String.valueOf(getImageIdForLabelExpression(agent.getTemplate().getImage()));
            } else {
                imageId = agent.getTemplate().getImage();
            }

            final CreateServerRequest createServerRequest = new CreateServerRequest();
            if (agent.getTemplate().isAutomountVolumes()) {
                createServerRequest.setAutomount(true);
            }
            if (!Strings.isNullOrEmpty(agent.getTemplate().getVolumeIds())) {
                createServerRequest.setVolumes(Helper.idList(agent.getTemplate().getVolumeIds()));
            }
            final ConnectivityType ct = agent.getTemplate().getConnectivity().getType();
            customizeNetworking(ct, createServerRequest, agent.getTemplate().getNetwork(),
                    this::configurePrivateNetwork);
            final String placementGroup = agent.getTemplate().getPlacementGroup();
            if (!Strings.isNullOrEmpty(placementGroup)) {
                if(Helper.isPossiblyLong(placementGroup)) {
                    createServerRequest.setPlacementGroup(Long.parseLong(placementGroup));
                } else {
                    createServerRequest.setPlacementGroup(getPlacementGroupForLabelExpression(placementGroup));
                }
            }
            final String firewall = agent.getTemplate().getFirewall();
            if (!Strings.isNullOrEmpty(agent.getTemplate().getFirewall())) {
                if(Helper.isPossiblyLong(firewall)) {
                    createServerRequest.setFirewalls(List.of(new CreateServerFirewallsRequest().
                            firewall(Long.parseLong(firewall))));
                } else {
                    createServerRequest.setFirewalls(List.of(new CreateServerFirewallsRequest().
                            firewall(getFirewallIdForLabelExpression(firewall))));
                }
            }
            if (!Strings.isNullOrEmpty(agent.getTemplate().getUserData())) {
                createServerRequest.setUserData(agent.getTemplate().getUserData());
            }
            createServerRequest.setServerType(agent.getTemplate().getServerType());
            createServerRequest.setImage(imageId);
            createServerRequest.setName(agent.getNodeName());
            createServerRequest.setSshKeys(Collections.singletonList(sshKey.getName()));
            createServerRequest.setLabels(createLabelsForServer(agent.getTemplate().getCloud().name));
            return createInLocations(proxy(), createServerRequest, agent.getTemplate(), sshKey);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Create the server in the first of the template's locations that has capacity.
     */
    @VisibleForTesting
    HetznerServerInfo createInLocations(HetznerApi api, CreateServerRequest request,
                                        HetznerServerTemplate template, SshKeyDetail sshKey) {
        final AtomicBoolean uncertain = new AtomicBoolean();
        try {
            return tryLocations(api, request, template, sshKey, uncertain);
        } catch (RuntimeException e) {
            // OkHttp may have repeated a request on its own, so a refusal does not settle an earlier
            // attempt, and a later location does not settle it either.
            if (!uncertain.get() || e instanceof UncertainServerCreationException) {
                throw e;
            }
            final String errorCode = e instanceof ServerCreationException
                    ? ((ServerCreationException) e).getErrorCode() : null;
            throw new UncertainServerCreationException(errorCode, e.getMessage(), e);
        }
    }

    /**
     * @param uncertain set when the answer of an attempt does not tell whether the server exists
     */
    private HetznerServerInfo tryLocations(HetznerApi api, CreateServerRequest request,
                                           HetznerServerTemplate template, SshKeyDetail sshKey,
                                           AtomicBoolean uncertain) {
        // A primary IP picked for one location must not stay on the request when the next location is tried.
        final PublicNetRequest publicNetWithoutPrimaryIp = request.getPublicNet();
        final ConnectivityType ct = template.getConnectivity().getType();
        return template.getLocationFallback().run(template.getCandidateLocations(), location -> {
            request.setLocation(location);
            request.setPublicNet(publicNetWithoutPrimaryIp);
            if (ct == ConnectivityType.BOTH || ct == ConnectivityType.PUBLIC_V6 || ct == ConnectivityType.PUBLIC) {
                Optional.of(template.getPrimaryIp()).ifPresent(ip -> ip.apply(api, request));
            }
            try {
                return createInLocation(api, request, sshKey);
            } catch (UncertainServerCreationException e) {
                uncertain.set(true);
                throw e;
            }
        });
    }

    private HetznerServerInfo createInLocation(HetznerApi api, CreateServerRequest request,
                                               SshKeyDetail sshKey) {
        log.debug("Calling API to create server resource : {}", request);
        // built outside the try block: a failure up to here happens before the POST request
        final Call<CreateServerResponse> createServerCall = api.createServer(request);
        createServerCall.timeout().timeout(callTimeout.toMillis(), TimeUnit.MILLISECONDS);
        final Response<CreateServerResponse> createServerResponse;
        try {
            createServerResponse = createServerCall.execute();
        } catch (IOException | RuntimeException e) {
            // the request may have reached the API, or the answer of a successful one is unreadable
            throw new UncertainServerCreationException(e);
        }
        if (!createServerResponse.isSuccessful()) {
            String errorBody = null;
            try {
                if (createServerResponse.errorBody() != null) {
                    errorBody = createServerResponse.errorBody().string();
                }
            } catch (IOException ignored) {
                // best effort
            }
            String errorCode = Helper.parseHetznerErrorCode(errorBody);
            final String message = String.format("Hetzner API error creating server: HTTP %d, code=%s, body=%s",
                    createServerResponse.code(), errorCode, errorBody);
            // OkHttp can send this request again on its own, and the plugin cannot see that. An earlier
            // attempt may then have created the server, although this answer refuses it: a timeout
            // (408), a conflict (409), also in the form of the random name being taken, a rate limit
            // (429) or a server error. Any other 4xx answer is taken as definite. If it follows such a
            // repeat, the server of the first attempt is not counted until a listing shows it.
            final int code = createServerResponse.code();
            if (code >= 500 || code == 408 || code == 409 || code == 429
                    || "uniqueness_error".equals(errorCode)) {
                throw new UncertainServerCreationException(errorCode, message);
            }
            throw new ServerCreationException(errorCode, message);
        }
        final HetznerServerInfo info = new HetznerServerInfo(sshKey);
        final CreateServerResponse body = createServerResponse.body();
        if (body == null || body.getServer() == null) {
            throw new UncertainServerCreationException(String.format("API returned HTTP %s %s",
                    createServerResponse.code(), body == null ? "with null body" : "without a server"));
        }
        info.setServerDetail(assertValidResponse(createServerResponse, CreateServerResponse::getServer));
        info.setCreateAction(body.getAction());
        if (body.getNextActions() != null) {
            info.setNextActions(new ArrayList<>(body.getNextActions()));
        }
        return info;
    }

    public List<ServerDetail> fetchAllServers(String cloudName) throws IOException {
        final String selector = createLabelsForServer(cloudName).entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(","));
        return PagedResourceHelper.getAllServers(proxy(), selector);
    }
}
