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
package cloud.dnation.jenkins.plugins.hetzner.launcher;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortForwardSpecTest {

    @Test
    void parsesEntriesCommentsAndDefaults() {
        final List<PortForwardSpec> specs = PortForwardSpec.parse(
                "# internal services\n"
                        + "127.0.0.2:5000=registry.example.com:5000\r\n"
                        + "\n"
                        + "  8081 = repo.example.com:8081   # default bind address\n");
        assertEquals(2, specs.size());

        assertEquals("127.0.0.2", specs.get(0).getBindAddress());
        assertEquals(5000, specs.get(0).getBindPort());
        assertEquals("registry.example.com", specs.get(0).getTargetHost());
        assertEquals(5000, specs.get(0).getTargetPort());
        assertEquals("127.0.0.2 registry.example.com", specs.get(0).getHostsEntry());

        assertEquals(PortForwardSpec.DEFAULT_BIND_ADDRESS, specs.get(1).getBindAddress());
        assertEquals(8081, specs.get(1).getBindPort());
    }

    @Test
    void emptyInputYieldsNoEntries() {
        assertTrue(PortForwardSpec.parse(null).isEmpty());
        assertTrue(PortForwardSpec.parse("  \n # only a comment\n").isEmpty());
    }

    @Test
    void ipTargetHasNoHostsEntry() {
        assertNull(PortForwardSpec.parse("127.0.0.5:22=192.168.1.5:22").get(0).getHostsEntry());
    }

    @Test
    void rejectsInvalidLinesWithLineNumber() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PortForwardSpec.parse("5000=registry.example.com:5000\nnot-valid"));
        assertTrue(e.getMessage().startsWith("Line 2:"), e.getMessage());

        assertThrows(IllegalArgumentException.class, () -> PortForwardSpec.parse("70000=host:80"));
        assertThrows(IllegalArgumentException.class, () -> PortForwardSpec.parse("80=host:0"));
    }

    @Test
    void hostsUpdateScriptAddsEntriesAndReloadsDnsmasq() {
        final String script = PortForwardSpec.buildHostsUpdateScript(PortForwardSpec.parse(
                "127.0.0.2:5000=registry.example.com:5000\n"
                        + "127.0.0.5:22=192.168.1.5:22\n"));
        assertTrue(script.contains("grep -qxF \"127.0.0.2 registry.example.com\" /etc/hosts"), script);
        assertTrue(script.contains("echo \"127.0.0.2 registry.example.com\" >> /etc/hosts"), script);
        assertFalse(script.contains("192.168.1.5"), script);

        final int reload = script.indexOf("systemctl reload dnsmasq");
        assertTrue(reload > 0, script);
        assertTrue(reload > script.lastIndexOf("/etc/hosts"), script);
        assertTrue(script.contains("systemctl is-active --quiet dnsmasq"), script);

        assertFalse(script.contains("'"), script);
    }

    @Test
    void onlyNonLoopbackBindAddressesNeedGatewayPorts() {
        final List<PortForwardSpec> specs = PortForwardSpec.parse(
                "5000=registry.example.com:5000\n"
                        + "localhost:5001=registry.example.com:5001\n"
                        + "LOCALHOST:5002=registry.example.com:5002\n"
                        + "172.17.0.1:8081=repo.example.com:8081\n"
                        + "127.0.0.2:8082=repo.example.com:8082\n");
        assertFalse(specs.get(0).needsGatewayPorts());
        assertFalse(specs.get(1).needsGatewayPorts());
        assertFalse(specs.get(2).needsGatewayPorts());
        assertTrue(specs.get(3).needsGatewayPorts());
        // sshd binds to localhost only with GatewayPorts no, other loopback addresses need it as well
        assertTrue(specs.get(4).needsGatewayPorts());
    }

    @Test
    void gatewayPortsScriptIsNullForLoopbackOnly() {
        assertNull(PortForwardSpec.buildGatewayPortsScript(PortForwardSpec.parse(
                "5000=registry.example.com:5000\nlocalhost:8081=repo.example.com:8081")));
        assertNull(PortForwardSpec.buildGatewayPortsScript(List.of()));
    }

    @Test
    void gatewayPortsScriptChecksWritesVerifiesAndReloads() {
        final String script = PortForwardSpec.buildGatewayPortsScript(PortForwardSpec.parse(
                "5000=registry.example.com:5000\n172.17.0.1:8081=repo.example.com:8081"));
        final String readConfig = "cfg=$(sshd -T 2>&1) || {";
        final String isSet = "grep -qix \"gatewayports clientspecified\"";

        final int firstRead = script.indexOf(readConfig);
        final int firstCheck = script.indexOf("if printf");
        final int write = script.indexOf("echo \"GatewayPorts clientspecified\" > "
                + PortForwardSpec.GATEWAY_PORTS_CONFIG_FILE);
        final int secondRead = script.indexOf(readConfig, write);
        final int verify = script.indexOf(isSet, secondRead);
        final int reload = script.indexOf("systemctl reload ssh || systemctl reload sshd");
        final int changed = script.indexOf("exit " + PortForwardSpec.GATEWAY_PORTS_CHANGED);

        assertTrue(firstRead >= 0, script);
        assertTrue(firstCheck > firstRead, script);
        assertTrue(script.indexOf(isSet, firstCheck) > firstCheck, script);
        assertTrue(write > firstCheck, script);
        assertTrue(secondRead > write, script);
        assertTrue(verify > secondRead, script);
        assertTrue(reload > verify, script);
        assertTrue(changed > reload, script);
        assertTrue(script.endsWith("exit " + PortForwardSpec.GATEWAY_PORTS_CHANGED), script);
        assertTrue(script.contains("sshd -T failed"), script);
        assertTrue(script.contains("exit 4"), script);
        assertTrue(script.contains("/usr/sbin"), script);

        assertFalse(script.contains("'"), script);
    }

    @Test
    void bindCheckScriptChecksOnlyNonLoopbackIpv4Forwards() {
        final String script = PortForwardSpec.buildBindCheckScript(PortForwardSpec.parse(
                "5000=registry.example.com:5000\n"
                        + "172.17.0.1:8081=repo.example.com:8081\n"
                        + "agent.example.com:8082=repo.example.com:8082\n"));
        assertTrue(script.startsWith("if ! command -v ss"), script);
        assertTrue(script.contains("ss -Hltn \"sport = :8081\" | grep -qF \" 172.17.0.1:8081 \""), script);
        assertTrue(script.contains("Port forward not listening on 172.17.0.1:8081"), script);
        assertFalse(script.contains(":5000"), script);
        assertFalse(script.contains(":8082"), script);
        assertTrue(script.endsWith("exit $rc"), script);

        assertFalse(script.contains("'"), script);
    }

    @Test
    void bindCheckScriptIsNullWithoutCheckableForwards() {
        assertNull(PortForwardSpec.buildBindCheckScript(PortForwardSpec.parse(
                "5000=registry.example.com:5000\nlocalhost:8081=repo.example.com:8081")));
        assertNull(PortForwardSpec.buildBindCheckScript(List.of()));
    }

    @Test
    void hostsUpdateScriptIsNullForIpTargetsOnly() {
        assertNull(PortForwardSpec.buildHostsUpdateScript(PortForwardSpec.parse("127.0.0.5:22=192.168.1.5:22")));
    }
}
