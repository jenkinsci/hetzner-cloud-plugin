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

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import okhttp3.MediaType;
import okhttp3.ResponseBody;
import retrofit2.Response;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HelperTest {

    @Test
    void testExtractPublicKeyRSA() throws Exception {
        final String pubKeyStr = TestHelper.resourceAsString("id_rsa.pub");
        final String privKeyStr = TestHelper.resourceAsString("id_rsa");
        assertEquals(pubKeyStr, Helper.getSSHPublicKeyFromPrivate(privKeyStr, null));
    }

    @Test
    void testExtractPublicKeyED25519() throws Exception {
        final String pubKeyStr = TestHelper.resourceAsString("id_ed25519.pub");
        final String privKeyStr = TestHelper.resourceAsString("id_ed25519");
        assertEquals(pubKeyStr, Helper.getSSHPublicKeyFromPrivate(privKeyStr, null));
    }

    private static LocalDateTime time(String str) {
        return LocalDateTime.from(DateTimeFormatter.ISO_DATE_TIME.parse(str + "+02:00"));
    }

    @Test
    void testCanShutdownServer() {
        //server started at 10:41 UTC, so it can be shutdown in minutes 36-40
        String str = "2022-05-21T10:41:19+00:00";
        assertFalse(Helper.canShutdownServer(str, time("2022-05-21T10:50:11")));
        assertTrue(Helper.canShutdownServer(str, time("2022-05-21T11:36:19")));
        assertTrue(Helper.canShutdownServer(str, time("2022-05-21T11:40:13")));
        assertFalse(Helper.canShutdownServer(str, time("2022-05-21T10:41:14")));
        //server started at 10:01, so it can be shutdown in minutes 56-00
        str = "2022-05-21T10:01:19+00:00";
        assertFalse(Helper.canShutdownServer(str, time("2022-05-21T10:55:15")));
        assertTrue(Helper.canShutdownServer(str, time("2022-05-21T10:56:19")));
        assertTrue(Helper.canShutdownServer(str, time("2022-05-21T10:59:17")));
        assertFalse(Helper.canShutdownServer(str, time("2022-05-21T10:00:18")));
        assertTrue(Helper.canShutdownServer(str, time("2022-05-21T11:00:18")));
        assertFalse(Helper.canShutdownServer(str, time("2022-05-21T10:01:19")));
        assertFalse(Helper.canShutdownServer(str, time("2022-05-21T10:32:20")));
        str = "2022-08-08T11:03:55+00:00";
        assertFalse(Helper.canShutdownServer(str, time("2022-08-08T11:03:02")));
        assertTrue(Helper.canShutdownServer(str, time("2022-08-08T11:59:02")));
    }

    @Test
    void testIsPossiblyLong() {
        assertTrue(Helper.isPossiblyLong("1"));
        assertFalse(Helper.isPossiblyLong("0"));
        assertFalse(Helper.isPossiblyLong("not-a-number"));
    }

    @Test
    void testAssertValidResponseRejectsNullBody() {
        // Simulate a successful HTTP response with null body
        Response<String> response = Response.success(null);
        assertThrows(IllegalStateException.class,
                () -> Helper.assertValidResponse(response, s -> s));
    }

    @Test
    void testAssertValidResponseRejectsFailedResponse() {
        Response<String> response = Response.error(500,
                ResponseBody.create("error", MediaType.get("text/plain")));
        assertThrows(IllegalStateException.class,
                () -> Helper.assertValidResponse(response, s -> s));
    }

    @Test
    void testAssertValidResponsePassesOnSuccess() {
        Response<String> response = Response.success("ok");
        assertEquals("ok", Helper.assertValidResponse(response, s -> s));
    }

    @Test
    void testParseHetznerErrorCode_valid() {
        String body = "{\"error\":{\"code\":\"resource_unavailable\",\"message\":\"no resources\"}}";
        assertEquals("resource_unavailable", Helper.parseHetznerErrorCode(body));
    }

    @Test
    void testParseHetznerErrorCode_null() {
        assertNull(Helper.parseHetznerErrorCode(null));
        assertNull(Helper.parseHetznerErrorCode(""));
    }

    @Test
    void testParseHetznerErrorCode_malformed() {
        assertNull(Helper.parseHetznerErrorCode("not json at all"));
        assertNull(Helper.parseHetznerErrorCode("{\"other\":\"field\"}"));
    }

    @Test
    void testIsValidLabelValue() {
        assertFalse(Helper.isValidLabelValue(""));
        assertFalse(Helper.isValidLabelValue(null));
        assertTrue(Helper.isValidLabelValue("cloud-01"));
        assertTrue(Helper.isValidLabelValue("cloud_01"));
        assertFalse(Helper.isValidLabelValue("cloud 01"));
    }

    @Test
    void testNameList() {
        assertEquals(List.of("fsn1", "nbg1", "hel1"), Helper.nameList(" fsn1, nbg1 ,hel1"));
        assertEquals(List.of(), Helper.nameList(null));
        assertEquals(List.of(), Helper.nameList(" , "));
    }
}
