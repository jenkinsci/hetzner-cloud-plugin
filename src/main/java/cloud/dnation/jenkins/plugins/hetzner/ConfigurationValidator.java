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

import cloud.dnation.hetznerclient.ClientFactory;

import cloud.dnation.hetznerclient.GetFirewallByIdResponse;
import cloud.dnation.hetznerclient.GetFirewallsBySelectorResponse;
import cloud.dnation.hetznerclient.GetImageByIdResponse;
import cloud.dnation.hetznerclient.GetImagesBySelectorResponse;
import cloud.dnation.hetznerclient.GetLocationsResponse;
import cloud.dnation.hetznerclient.GetNetworkByIdResponse;
import cloud.dnation.hetznerclient.GetNetworksBySelectorResponse;
import cloud.dnation.hetznerclient.GetPlacementGroupByIdResponse;
import cloud.dnation.hetznerclient.GetPlacementGroupsResponse;
import cloud.dnation.hetznerclient.GetServerTypesResponse;
import cloud.dnation.hetznerclient.GetVolumeByIdResponse;
import cloud.dnation.hetznerclient.HetznerApi;
import cloud.dnation.hetznerclient.LocationDetail;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.base.Throwables;
import com.google.common.primitives.Ints;
import hudson.util.FormValidation;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

@Slf4j
public class ConfigurationValidator {
    /**
     * Simple validation of credentialsId. This is implemented by listing all locations.
     *
     * @param credentialsId credentialsId used for client connection
     * @return ValidationResult
     */
    static ValidationResult validateCloudConfig(String credentialsId) {
        return validateWithClient(api -> {
            final GetLocationsResponse result = api.getAllLocations(0, 1).execute().body();
            Preconditions.checkArgument(!result.getLocations().isEmpty(), "Expected some data");
            return ValidationResult.OK;
        }, credentialsId);
    }

    /**
     * Perform given {@link ValidationAction} using {@link HetznerApi} created from <code>credentialsId</code>.
     *
     * @param action        action to perform
     * @param credentialsId credentials for API client
     * @return ValidationResult
     */
    private static ValidationResult validateWithClient(ValidationAction action, String credentialsId) {
        final HetznerApi client = ClientFactory.create(JenkinsSecretTokenProvider.forCredentialsId(credentialsId));
        try {
            return action.validate(client);
        } catch (Exception e) {
            return ValidationResult.fromException(e);
        }
    }

    /**
     * Attempt to validate provided label expression as valid filter for image.
     *
     * @param image         label expression that should resolve to single image.
     * @param credentialsId credentialsId used for client connection
     * @return ValidationResult representing result
     */
    static ValidationResult verifyImage(String image, String credentialsId) {
        if (Strings.isNullOrEmpty(image)) {
            return new ValidationResult(false, "Image label expression is empty");
        }
        return validateWithClient(api -> {
            if (Helper.isLabelExpression(image)) {
                GetImagesBySelectorResponse result = api.getImagesBySelector(image).execute().body();
                Preconditions.checkArgument(result.getImages().size() == 1,
                        "Expected exactly one result, got %s", result.getImages().size());
                return new ValidationResult(true, "Found: " +
                        result.getImages().get(0).getDescription());
            } else if (Helper.isPossiblyLong(image)) {
                final GetImageByIdResponse result = api.getImageById(Long.parseLong(image)).execute().body();
                return new ValidationResult(true, "Found: " +
                        result.getImage().getDescription());
            } else {
                return new ValidationResult(false, "Image expression unsupported : " + image);
            }
        }, credentialsId);
    }

    static ValidationResult verifyNetwork(String network, String credentialsId) {
        if (Strings.isNullOrEmpty(network)) {
            return new ValidationResult(false, "Network label expression is empty");
        }
        return validateWithClient(api -> {
            if (Helper.isLabelExpression(network)) {
                final GetNetworksBySelectorResponse result = api.getNetworkBySelector(network).execute().body();
                Preconditions.checkArgument(result.getNetworks().size() == 1,
                        "Expected exactly one result, got %s", result.getNetworks().size());
                return new ValidationResult(true, "Found: " +
                        result.getNetworks().get(0).getName() + " " +
                        result.getNetworks().get(0).getIpRange());
            } else if (Helper.isPossiblyLong(network)) {
                final GetNetworkByIdResponse result = api.getNetworkById(Long.parseLong(network)).execute().body();
                return new ValidationResult(true, "Found: " +
                        result.getNetwork().getName() + " " + result.getNetwork().getIpRange());
            } else {
                return new ValidationResult(false, "Network expression unsupported : " + network);
            }
        }, credentialsId);
    }

    static ValidationResult verifyFirewall(String firewall, String credentialsId) {
        if (Strings.isNullOrEmpty(firewall)) {
            return new ValidationResult(false, "Firewall label expression is empty");
        }
        return validateWithClient(api -> {
            if (Helper.isLabelExpression(firewall)) {
                final GetFirewallsBySelectorResponse result = api.getFirewallsBySelector(firewall).execute().body();
                Preconditions.checkArgument(result.getFirewalls().size() == 1,
                        "Expected exactly one result, got %s", result.getFirewalls().size());
                return new ValidationResult(true, "Found: " + result.getFirewalls().get(0).getName());
            } else if (Helper.isPossiblyLong(firewall)) {
                final GetFirewallByIdResponse result = api.getFirewallById(Long.parseLong(firewall)).execute().body();
                return new ValidationResult(true, "Found: " + result.getFirewall().getName());
            } else {
                return new ValidationResult(false, "Firewall expression unsupported : " + firewall);
            }
        }, credentialsId);
    }

    static ValidationResult verifyPlacementGroup(String placementGroup, String credentialsId) {
        if (Strings.isNullOrEmpty(placementGroup)) {
            return new ValidationResult(false, "Placement group expression is empty");
        }
        return validateWithClient(api -> {
            if (Helper.isLabelExpression(placementGroup)) {
                final GetPlacementGroupsResponse result = api.getPlacementGroups(placementGroup).execute().body();
                Preconditions.checkArgument(result.getPlacementGroups().size() == 1,
                        "Expected exactly one result, got %s", result.getPlacementGroups().size());
                return new ValidationResult(true, "Found: " +
                        result.getPlacementGroups().get(0).getName() + " " +
                        result.getPlacementGroups().get(0).getId());
            } else if (Helper.isPossiblyLong(placementGroup)) {
                final GetPlacementGroupByIdResponse result = api.getPlacementGroupById(Long.parseLong(placementGroup)).execute().body();
                return new ValidationResult(true, "Found: " +
                        result.getPlacementGroup().getName() + " " + result.getPlacementGroup().getId());
            } else {
                return new ValidationResult(false, "Placement group expression unsupported : " + placementGroup);
            }
        }, credentialsId);
    }

    /**
     * Attempt to validate given server type name.
     *
     * @param serverType    server type name
     * @param credentialsId credentialsId used for client connection
     * @return ValidationResult representing result
     */
    static ValidationResult verifyServerType(String serverType, String credentialsId) {
        if (Strings.isNullOrEmpty(serverType)) {
            return new ValidationResult(false, "Server type is empty");
        }
        return validateWithClient(api -> {
            final GetServerTypesResponse result = api.getAllServerTypesWithName(serverType).execute().body();
            Preconditions.checkArgument(result.getServerTypes().size() == 1,
                    "Expected exactly one result, got %s", result.getServerTypes().size());
            return new ValidationResult(true, "Found: " +
                    result.getServerTypes().get(0).getDescription());

        }, credentialsId);
    }

    /**
     * Attempt to validate location names.
     *
     * @param location      comma-separated names of locations to validate
     * @param credentialsId credentialsId used for client connection
     * @param network       network ID or label expression of the template, may be empty
     * @return ValidationResult representing result
     */
    static ValidationResult verifyLocation(String location, String credentialsId, String network) {
        final List<String> names = Helper.nameList(location);
        if (names.isEmpty()) {
            return new ValidationResult(false, "Location is empty");
        }
        return validateWithClient(api -> {
            final List<LocationDetail> found = new ArrayList<>();
            for (String name : names) {
                final List<LocationDetail> matches = Helper.assertValidResponse(
                        api.getAllLocationsWithName(name).execute(), GetLocationsResponse::getLocations);
                Preconditions.checkArgument(matches.size() == 1,
                        "Expected exactly one result for %s, got %s", name, matches.size());
                found.add(matches.get(0));
            }
            final Set<String> zones = found.stream().map(LocationDetail::getNetworkZone)
                    .collect(Collectors.toCollection(TreeSet::new));
            if (!Strings.isNullOrEmpty(network) && zones.size() > 1) {
                return ValidationResult.warning("Locations span network zones " + zones
                        + "; a private network covers only one zone");
            }
            return new ValidationResult(true, "Found: " + found.stream().map(LocationDetail::getDescription)
                    .collect(Collectors.joining(", ")));
        }, credentialsId);
    }

    static ValidationResult verifyVolume(String volume, String credentialsId) {
        return validateWithClient(api -> {
            if (!Helper.isPossiblyLong(volume)) {
                return new ValidationResult(false, String.format("not a valid volume ID: %s", volume));
            }
            final GetVolumeByIdResponse result = api.getVolumeById(Long.parseLong(volume)).execute().body();
            if (result == null) {
                return new ValidationResult(false, String.format("Volume %s not found", volume));
            }else {
                return new ValidationResult(true, String.format("%s: %s",
                        result.getVolume().getName(), result.getVolume().getFormat()));
            }
        }, credentialsId);
    }

    static ValidationResult verifyVolumes(String volumeIds, String credentialId) {
        log.info("volumeIds: {}", volumeIds);
        return Arrays.stream(volumeIds.split(",")).map(volId -> verifyVolume(volId, credentialId))
                .filter(res -> !res.isSuccess()).findFirst().orElse(ValidationResult.OK);
    }

    public static FormValidation doCheckPositiveInt(String value, String name) {
        if (Ints.tryParse(value) == null) {
            return FormValidation.error(name + " must be positive integer : " + value);
        }
        return FormValidation.ok();
    }

    public static FormValidation doCheckNonEmpty(String value, String name) {
        if (Strings.isNullOrEmpty(value)) {
            return FormValidation.error(name + " must be specified");
        }
        return FormValidation.ok();
    }

    public static FormValidation verifyPrefix(String prefix) {
        if(HetznerServerTemplate.checkPrefixValue(prefix)) {
            return FormValidation.ok();
        }
        return FormValidation.error("Invalid prefix: " + prefix);
    }

    // can't use java.util.Function due to declared checked exception
    private interface ValidationAction {
        ValidationResult validate(HetznerApi client) throws Exception;
    }

    @Data
    static class ValidationResult {
        static final ValidationResult OK = new ValidationResult(true, "OK");
        private final boolean success;
        private final String message;
        private final boolean warning;

        ValidationResult(boolean success, String message) {
            this(success, message, false);
        }

        private ValidationResult(boolean success, String message, boolean warning) {
            this.success = success;
            this.message = message;
            this.warning = warning;
        }

        static ValidationResult warning(String message) {
            return new ValidationResult(true, message, true);
        }

        static ValidationResult fromException(Throwable e) {
            log.warn("API invocation failed", e);
            return new ValidationResult(false, Throwables.getRootCause(e).getMessage());
        }

        /**
         * Convert this instance to {@link FormValidation}.
         *
         * @return FormValidation
         */
        FormValidation toFormValidation() {
            if (warning) {
                return FormValidation.warning(message);
            }
            if (success) {
                return FormValidation.ok(message);
            } else {
                return FormValidation.error(message);
            }
        }
    }
}
