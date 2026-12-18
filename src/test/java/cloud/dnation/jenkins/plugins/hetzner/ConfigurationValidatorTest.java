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

import cloud.dnation.hetznerclient.ClientFactory;
import cloud.dnation.hetznerclient.GetLocationsResponse;
import cloud.dnation.hetznerclient.HetznerApi;
import cloud.dnation.hetznerclient.LocationDetail;
import cloud.dnation.jenkins.plugins.hetzner.ConfigurationValidator.ValidationResult;
import hudson.util.FormValidation;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import retrofit2.Call;
import retrofit2.Response;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigurationValidatorTest {
    private final HetznerApi api = mock(HetznerApi.class);
    private MockedStatic<ClientFactory> clientFactory;

    @BeforeEach
    void setUp() {
        clientFactory = mockStatic(ClientFactory.class);
        clientFactory.when(() -> ClientFactory.create(any(Supplier.class))).thenReturn(api);
    }

    @AfterEach
    void tearDown() {
        clientFactory.close();
    }

    @SuppressWarnings("unchecked")
    private void locationLookup(String name, Response<GetLocationsResponse> response) throws Exception {
        final Call<GetLocationsResponse> call = mock(Call.class);
        when(call.execute()).thenReturn(response);
        when(api.getAllLocationsWithName(name)).thenReturn(call);
    }

    private static Response<GetLocationsResponse> found(LocationDetail... locations) {
        final GetLocationsResponse body = new GetLocationsResponse();
        body.setLocations(List.of(locations));
        return Response.success(body);
    }

    private static LocationDetail location(String name, String description, String networkZone) {
        return new LocationDetail().name(name).description(description).networkZone(networkZone);
    }

    @Test
    void verifiesEachLocation() throws Exception {
        locationLookup("fsn1", found(location("fsn1", "Falkenstein DC Park 1", "eu-central")));
        locationLookup("nbg1", found(location("nbg1", "Nuremberg DC Park 1", "eu-central")));
        final ValidationResult result = ConfigurationValidator.verifyLocation("fsn1, nbg1", "token", "");
        assertTrue(result.isSuccess());
        assertFalse(result.isWarning());
        assertEquals("Found: Falkenstein DC Park 1, Nuremberg DC Park 1", result.getMessage());
        verify(api, times(2)).getAllLocationsWithName(any());
    }

    @Test
    void unknownLocationFails() throws Exception {
        locationLookup("fsn1", found(location("fsn1", "Falkenstein DC Park 1", "eu-central")));
        locationLookup("xyz1", found());
        final ValidationResult result = ConfigurationValidator.verifyLocation("fsn1, xyz1", "token", "");
        assertFalse(result.isSuccess());
    }

    @Test
    void warnsWhenZonesDifferWithNetwork() throws Exception {
        locationLookup("fsn1", found(location("fsn1", "Falkenstein DC Park 1", "eu-central")));
        locationLookup("ash", found(location("ash", "Ashburn, VA", "us-east")));
        final ValidationResult withNetwork = ConfigurationValidator.verifyLocation("fsn1, ash", "token", "subsystem=cd");
        assertEquals(FormValidation.Kind.WARNING, withNetwork.toFormValidation().kind);
        assertEquals("Locations span network zones [eu-central, us-east]; a private network covers only one zone",
                withNetwork.getMessage());
        final ValidationResult withoutNetwork = ConfigurationValidator.verifyLocation("fsn1, ash", "token", "");
        assertEquals(FormValidation.Kind.OK, withoutNetwork.toFormValidation().kind);
    }

    @Test
    void rateLimitedLookupShowsStatus() throws Exception {
        locationLookup("fsn1", Response.error(429, ResponseBody.create(
                "{\"error\":{\"code\":\"rate_limit_exceeded\"}}", MediaType.get("application/json"))));
        final ValidationResult result = ConfigurationValidator.verifyLocation("fsn1", "token", "");
        assertFalse(result.isSuccess());
        assertEquals("Invalid API response: HTTP 429", result.getMessage());
    }
}
