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

import cloud.dnation.hetznerclient.CreateServerRequest;
import cloud.dnation.hetznerclient.CreateServerResponse;
import cloud.dnation.hetznerclient.GetAllPrimaryIpsResponse;
import cloud.dnation.hetznerclient.HetznerApi;
import cloud.dnation.hetznerclient.LocationDetail;
import cloud.dnation.hetznerclient.Meta;
import cloud.dnation.hetznerclient.Pagination;
import cloud.dnation.hetznerclient.PrimaryIpDetail;
import cloud.dnation.hetznerclient.PublicNetRequest;
import cloud.dnation.hetznerclient.ServerDetail;
import cloud.dnation.hetznerclient.SshKeyDetail;
import cloud.dnation.jenkins.plugins.hetzner.connect.Both;
import cloud.dnation.jenkins.plugins.hetzner.primaryip.ByLabelSelectorFailing;
import cloud.dnation.jenkins.plugins.hetzner.primaryip.ByLabelSelectorIgnoring;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import okio.Timeout;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import retrofit2.Call;
import retrofit2.Response;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@WithJenkins
class HetznerCloudResourceManagerFallbackTest {
    private static final MediaType JSON = MediaType.get("application/json");
    private final HetznerApi api = mock(HetznerApi.class);
    private final HetznerCloudResourceManager manager = HetznerCloudResourceManager.create("hcloud-api-token");
    private final SshKeyDetail sshKey = new SshKeyDetail();
    private final List<String> locationsSeen = new ArrayList<>();
    private final List<Long> primaryIpsSeen = new ArrayList<>();

    @BeforeEach
    void setUp(JenkinsRule rule) {
        sshKey.setName("jenkins-key");
    }

    private static HetznerServerTemplate template(String location) {
        return new HetznerServerTemplate("tmpl", "lbl", "img", location, "cpx62");
    }

    private static CreateServerRequest request() {
        final CreateServerRequest request = new CreateServerRequest();
        final PublicNetRequest publicNet = new PublicNetRequest();
        publicNet.setEnableIpv4(true);
        request.setPublicNet(publicNet);
        return request;
    }

    private static Response<CreateServerResponse> error(int status, String code) {
        return Response.error(status, ResponseBody.create(
                "{\"error\":{\"code\":\"" + code + "\",\"message\":\"error during placement\"}}", JSON));
    }

    private static Response<CreateServerResponse> created() {
        final ServerDetail server = new ServerDetail();
        server.setId(42L);
        server.setName("hcloud-agent");
        final CreateServerResponse body = new CreateServerResponse();
        body.setServer(server);
        return Response.success(body);
    }

    @SafeVarargs
    @SuppressWarnings("unchecked")
    private void createServerResponds(Response<CreateServerResponse>... responses) throws Exception {
        final List<Call<CreateServerResponse>> calls = new ArrayList<>();
        for (Response<CreateServerResponse> response : responses) {
            final Call<CreateServerResponse> call = mock(Call.class);
            when(call.execute()).thenReturn(response);
            calls.add(call);
        }
        createServerCalls(calls);
    }

    private void createServerCalls(List<Call<CreateServerResponse>> calls) {
        calls.forEach(call -> when(call.timeout()).thenReturn(new Timeout()));
        final Iterator<Call<CreateServerResponse>> next = calls.iterator();
        when(api.createServer(any())).thenAnswer(invocation -> {
            final CreateServerRequest request = invocation.getArgument(0);
            locationsSeen.add(request.getLocation());
            primaryIpsSeen.add(request.getPublicNet().getIpv4());
            return next.next();
        });
    }

    @SuppressWarnings("unchecked")
    private void freePrimaryIpIn(String location, long id) throws Exception {
        final PrimaryIpDetail ip = new PrimaryIpDetail();
        ip.setId(id);
        ip.setLocation(new LocationDetail().name(location));
        final Pagination pagination = new Pagination();
        pagination.setPage("1");
        pagination.setLastPage("1");
        final Meta meta = new Meta();
        meta.setPagination(pagination);
        final GetAllPrimaryIpsResponse body = new GetAllPrimaryIpsResponse();
        body.setPrimaryIps(List.of(ip));
        body.setMeta(meta);
        final Call<GetAllPrimaryIpsResponse> call = mock(Call.class);
        when(call.execute()).thenReturn(Response.success(body));
        when(api.getPrimaryIpsBySelector(anyString(), anyInt(), anyInt())).thenReturn(call);
    }

    @Test
    void fallsBackToNextLocationOnNoCapacity() throws Exception {
        createServerResponds(error(503, "resource_unavailable"), created());
        final HetznerServerInfo info = manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey);
        assertEquals(42L, info.getServerDetail().getId());
        assertEquals(List.of("fsn1", "nbg1"), locationsSeen);
    }

    @Test
    void singleLocationCallsCreateOnce() throws Exception {
        createServerResponds(error(503, "resource_unavailable"));
        final ServerCreationException e = assertThrows(ServerCreationException.class,
                () -> manager.createInLocations(api, request(), template("fsn1"), sshKey));
        assertTrue(e.getMessage().startsWith(
                "Hetzner API error creating server: HTTP 503, code=resource_unavailable"), e.getMessage());
        verify(api, times(1)).createServer(any());
    }

    @Test
    void otherErrorDoesNotFallBack() throws Exception {
        createServerResponds(error(422, "invalid_input"));
        assertThrows(ServerCreationException.class,
                () -> manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey));
        assertEquals(List.of("fsn1"), locationsSeen);
    }

    @Test
    @SuppressWarnings("unchecked")
    void lostResponseDoesNotFallBack() throws Exception {
        final IOException lost = new IOException("connection reset");
        final Call<CreateServerResponse> call = mock(Call.class);
        when(call.execute()).thenThrow(lost);
        createServerCalls(List.of(call));

        final UncertainServerCreationException e = assertThrows(UncertainServerCreationException.class,
                () -> manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey));

        assertEquals(lost, e.getCause());
        verify(api, times(1)).createServer(any());
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"500,server_error", "503,unavailable"})
    void serverErrorWithoutCapacityCodeDoesNotFallBack(int status, String code) throws Exception {
        createServerResponds(error(status, code), created());
        assertThrows(UncertainServerCreationException.class,
                () -> manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey));
        verify(api, times(1)).createServer(any());
    }

    @ParameterizedTest(name = "HTTP {0}")
    @CsvSource({"409", "429", "500"})
    void noCapacityFallsBackWhateverTheStatus(int status) throws Exception {
        createServerResponds(error(status, "resource_unavailable"), created());
        manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey);
        assertEquals(List.of("fsn1", "nbg1"), locationsSeen);
    }

    @ParameterizedTest(name = "HTTP {0}")
    @CsvSource({"409", "429", "500", "503"})
    void noCapacityAnywhereIsUncertainAfterAnUncertainStatus(int status) throws Exception {
        createServerResponds(error(status, "resource_unavailable"), error(412, "placement_error"));
        final UncertainServerCreationException e = assertThrows(UncertainServerCreationException.class,
                () -> manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey));
        assertEquals("placement_error", e.getErrorCode());
        assertTrue(e.getMessage().startsWith("No capacity in any of locations [fsn1, nbg1]"), e.getMessage());
        assertEquals(ServerCreationException.class, e.getCause().getClass());
        assertEquals(e.getCause().getMessage(), e.getMessage());
    }

    @Test
    void noCapacityAnywhereWithADefiniteStatusIsDefinite() throws Exception {
        createServerResponds(error(412, "placement_error"), error(412, "placement_error"));
        final ServerCreationException e = assertThrows(ServerCreationException.class,
                () -> manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey));
        assertEquals(ServerCreationException.class, e.getClass());
        assertEquals("placement_error", e.getErrorCode());
    }

    @Test
    void definiteRefusalAfterAnUncertainOneIsUncertain() throws Exception {
        createServerResponds(error(503, "resource_unavailable"), error(422, "invalid_input"));
        final UncertainServerCreationException e = assertThrows(UncertainServerCreationException.class,
                () -> manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey));
        assertEquals("invalid_input", e.getErrorCode());
        assertEquals(ServerCreationException.class, e.getCause().getClass());
        assertEquals(e.getCause().getMessage(), e.getMessage());
        assertTrue(e.getMessage().contains("HTTP 422, code=invalid_input"), e.getMessage());
    }

    @Test
    void failedPrimaryIpLookupAfterAnUncertainRefusalIsUncertain() throws Exception {
        final HetznerServerTemplate template = template("fsn1, nbg1");
        template.setConnectivity(new Both());
        template.setPrimaryIp(new ByLabelSelectorFailing("pool=jenkins"));
        freePrimaryIpIn("fsn1", 7L);
        createServerResponds(error(503, "resource_unavailable"));

        final UncertainServerCreationException e = assertThrows(UncertainServerCreationException.class,
                () -> manager.createInLocations(api, request(), template, sshKey));

        assertNull(e.getErrorCode());
        assertEquals(RuntimeException.class, e.getCause().getClass());
        assertEquals(e.getCause().getMessage(), e.getMessage());
        assertEquals(List.of("fsn1"), locationsSeen);
    }

    @Test
    void failedPrimaryIpLookupAfterADefiniteRefusalIsPassedOn() throws Exception {
        final HetznerServerTemplate template = template("fsn1, nbg1");
        template.setConnectivity(new Both());
        template.setPrimaryIp(new ByLabelSelectorFailing("pool=jenkins"));
        freePrimaryIpIn("fsn1", 7L);
        createServerResponds(error(412, "placement_error"));

        final RuntimeException e = assertThrows(RuntimeException.class,
                () -> manager.createInLocations(api, request(), template, sshKey));

        assertEquals(RuntimeException.class, e.getClass());
        assertEquals(List.of("fsn1"), locationsSeen);
    }

    @Test
    void refusalWithoutErrorCodeIsDefinite() throws Exception {
        createServerResponds(Response.error(422, ResponseBody.create("{}", JSON)));
        final ServerCreationException e = assertThrows(ServerCreationException.class,
                () -> manager.createInLocations(api, request(), template("fsn1, nbg1"), sshKey));
        assertEquals(ServerCreationException.class, e.getClass());
        assertNull(e.getErrorCode());
        assertEquals(List.of("fsn1"), locationsSeen);
    }

    @Test
    void primaryIpFromFailedLocationIsNotReused() throws Exception {
        final HetznerServerTemplate template = template("fsn1, nbg1");
        template.setConnectivity(new Both());
        template.setPrimaryIp(new ByLabelSelectorIgnoring("pool=jenkins"));
        freePrimaryIpIn("fsn1", 7L);
        createServerResponds(error(503, "resource_unavailable"), created());
        manager.createInLocations(api, request(), template, sshKey);
        assertEquals(Arrays.asList(7L, null), primaryIpsSeen);
    }
}
