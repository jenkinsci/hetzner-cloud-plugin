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

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The periodic cleanup of a test cloud must not reach the real API, see the surefire setting in pom.xml.
 */
class ApiEndpointIsolationTest {
    @Test
    void apiEndpointPointsAtLoopback() throws Exception {
        final String endpoint = System.getProperty("cloud.dnation.hetznerclient.apiendpoint");
        assertNotNull(endpoint);
        assertTrue(InetAddress.getByName(URI.create(endpoint).getHost()).isLoopbackAddress(), endpoint);
    }
}
