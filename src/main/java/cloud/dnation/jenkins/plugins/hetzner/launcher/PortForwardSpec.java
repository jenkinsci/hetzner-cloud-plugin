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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One remote port forward requested over the agent's SSH connection.
 * <p>
 * The agent VM listens on {@code bindAddress:bindPort}; every connection to it is tunnelled back to the
 * Jenkins controller, which opens a connection to {@code targetHost:targetPort}. This lets agents that are
 * outside the internal network reach selected internal services without any VPN.
 * <p>
 * Text format, one entry per line ({@code #} starts a comment):
 * <pre>
 *   [bindAddress:]bindPort=targetHost:targetPort
 *   127.0.0.2:5000=registry.example.com:5000
 * </pre>
 * If {@code bindAddress} is omitted, {@code 127.0.0.1} is used.
 */
public final class PortForwardSpec {
    public static final String DEFAULT_BIND_ADDRESS = "127.0.0.1";

    /**
     * sshd drop-in file written by {@link #buildGatewayPortsScript(List)}.
     */
    public static final String GATEWAY_PORTS_CONFIG_FILE = "/etc/ssh/sshd_config.d/50-jenkins-tunnel.conf";

    /**
     * Exit status of the {@link #buildGatewayPortsScript(List) GatewayPorts script} when it changed the sshd
     * configuration, i.e. the agent connection has to be re-established to pick up the new setting.
     */
    public static final int GATEWAY_PORTS_CHANGED = 10;

    /**
     * Bind addresses that sshd honours with its default {@code GatewayPorts no}.
     */
    private static final Set<String> LOOPBACK_BIND_ADDRESSES = Set.of("127.0.0.1", "localhost");

    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    private static final Pattern LINE = Pattern.compile(
            "^(?:(?<bindAddr>[0-9A-Za-z.\\-]+):)?(?<bindPort>\\d{1,5})\\s*=\\s*(?<host>[0-9A-Za-z.\\-]+):(?<port>\\d{1,5})$");

    private final String bindAddress;
    private final int bindPort;
    private final String targetHost;
    private final int targetPort;

    public PortForwardSpec(String bindAddress, int bindPort, String targetHost, int targetPort) {
        this.bindAddress = Objects.requireNonNull(bindAddress, "bindAddress");
        this.bindPort = checkPort(bindPort);
        this.targetHost = Objects.requireNonNull(targetHost, "targetHost");
        this.targetPort = checkPort(targetPort);
    }

    private static int checkPort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port out of range: " + port);
        }
        return port;
    }

    public String getBindAddress() {
        return bindAddress;
    }

    public int getBindPort() {
        return bindPort;
    }

    public String getTargetHost() {
        return targetHost;
    }

    public int getTargetPort() {
        return targetPort;
    }

    /**
     * Line to add to {@code /etc/hosts} on the agent so that the original host name resolves to the
     * tunnel endpoint, or {@code null} when the target is an IP address (nothing to map).
     */
    public String getHostsEntry() {
        if (targetHost.matches("[0-9.]+") || targetHost.contains(":")) {
            return null;
        }
        return bindAddress + " " + targetHost;
    }

    /**
     * Builds the shell snippet that adds the {@link #getHostsEntry() hosts entries} of the given specs to
     * {@code /etc/hosts} (idempotent) and then reloads dnsmasq if it is running, because dnsmasq reads
     * {@code /etc/hosts} only on start or reload. If dnsmasq is not running, the reload part does nothing and
     * exits with status 0. The snippet contains no single quotes, so it can be wrapped in {@code sh -c '...'}.
     *
     * @return the snippet, or {@code null} if no spec has a host name target
     */
    public static String buildHostsUpdateScript(List<PortForwardSpec> specs) {
        final StringBuilder script = new StringBuilder();
        for (PortForwardSpec spec : specs) {
            final String entry = spec.getHostsEntry();
            if (entry == null) {
                continue;
            }
            if (script.length() > 0) {
                script.append(" && ");
            }
            script.append("{ grep -qxF \"").append(entry).append("\" /etc/hosts || echo \"")
                    .append(entry).append("\" >> /etc/hosts; }");
        }
        if (script.length() == 0) {
            return null;
        }
        script.append(" && { if command -v systemctl >/dev/null 2>&1")
                .append(" && systemctl is-active --quiet dnsmasq 2>/dev/null;")
                .append(" then systemctl reload dnsmasq; fi; }");
        return script.toString();
    }

    /**
     * Whether sshd needs {@code GatewayPorts clientspecified} to bind this forward to its bind address.
     * With the default {@code GatewayPorts no}, sshd silently binds remote forwards to the loopback interface,
     * so e.g. Docker containers on the agent could not reach a forward bound to the Docker bridge address.
     */
    public boolean needsGatewayPorts() {
        return !LOOPBACK_BIND_ADDRESSES.contains(bindAddress.toLowerCase(Locale.ROOT));
    }

    /**
     * Builds the shell snippet that makes sshd accept the bind addresses requested by the given specs: if
     * {@code sshd -T} does not report {@code GatewayPorts clientspecified}, it writes
     * {@link #GATEWAY_PORTS_CONFIG_FILE}, checks that sshd now reports the setting and reloads sshd.
     * <p>
     * Exit status: 0 if the setting was already active (nothing changed), {@link #GATEWAY_PORTS_CHANGED} if it
     * was written and sshd reloaded, anything else on error (message on stderr): 1 file not writable, 2 sshd
     * ignores the file, 3 reload failed, 4 {@code sshd -T} itself failed (e.g. broken sshd configuration).
     * sshd applies the new setting only to new connections, so after {@link #GATEWAY_PORTS_CHANGED} the caller
     * has to reconnect before requesting the forwards. The snippet contains no single quotes, so it can be
     * wrapped in {@code sh -c '...'}.
     *
     * @return the snippet, or {@code null} if all specs bind to the loopback interface
     */
    public static String buildGatewayPortsScript(List<PortForwardSpec> specs) {
        if (specs.stream().noneMatch(PortForwardSpec::needsGatewayPorts)) {
            return null;
        }
        final String readConfig = "cfg=$(sshd -T 2>&1) || { printf \"sshd -T failed: %s\\n\" \"$cfg\" >&2; exit 4; }; ";
        final String isSet = "printf \"%s\\n\" \"$cfg\" | grep -qix \"gatewayports clientspecified\"";
        return "PATH=\"$PATH:/usr/sbin:/sbin\"; "
                + readConfig
                + "if " + isSet + "; then exit 0; fi; "
                + "echo \"GatewayPorts clientspecified\" > " + GATEWAY_PORTS_CONFIG_FILE
                + " || { echo \"Cannot write " + GATEWAY_PORTS_CONFIG_FILE + "\" >&2; exit 1; }; "
                + readConfig
                + isSet + " || { echo \"sshd ignores " + GATEWAY_PORTS_CONFIG_FILE
                + " (missing Include of sshd_config.d or GatewayPorts set earlier in sshd_config)\" >&2; exit 2; }; "
                + "{ systemctl reload ssh || systemctl reload sshd; } >/dev/null 2>&1"
                + " || { echo \"Reloading sshd failed\" >&2; exit 3; }; "
                + "exit " + GATEWAY_PORTS_CHANGED;
    }

    /**
     * Builds the shell snippet that checks with {@code ss} that sshd really listens on the requested bind address
     * of every spec that {@link #needsGatewayPorts() needs GatewayPorts}. sshd does not report an error if it binds
     * a forward to the loopback interface instead, e.g. because {@code GatewayPorts} is still {@code no} for the
     * connection, so this is the only way to notice.
     * <p>
     * Exit status: 0 if all checked forwards listen on their bind address (or {@code ss} is not available, which
     * is reported on stderr), 5 otherwise, with the expected and the actual listening addresses on stderr. Only
     * IPv4 bind addresses are checked. The snippet contains no single quotes, so it can be wrapped in
     * {@code sh -c '...'}.
     *
     * @return the snippet, or {@code null} if there is nothing to check
     */
    public static String buildBindCheckScript(List<PortForwardSpec> specs) {
        final StringBuilder script = new StringBuilder();
        for (PortForwardSpec spec : specs) {
            if (!spec.needsGatewayPorts() || !IPV4.matcher(spec.getBindAddress()).matches()) {
                continue;
            }
            final String expected = spec.getBindAddress() + ":" + spec.getBindPort();
            final String listening = "ss -Hltn \"sport = :" + spec.getBindPort() + "\"";
            script.append("if ! ").append(listening).append(" | grep -qF \" ").append(expected).append(" \"; then ")
                    .append("found=$(").append(listening)
                    .append(" | tr -s \" \" | cut -d \" \" -f4 | tr \"\\n\" \" \"); ")
                    .append("echo \"Port forward not listening on ").append(expected)
                    .append(", found: ${found:-nothing} (GatewayPorts not active for this connection?)\" >&2; ")
                    .append("rc=5; fi; ");
        }
        if (script.length() == 0) {
            return null;
        }
        return "if ! command -v ss >/dev/null 2>&1; then echo \"ss not found, cannot verify port forwards\" >&2;"
                + " exit 0; fi; rc=0; " + script + "exit $rc";
    }

    /**
     * Parses the multi-line text from the server template configuration.
     *
     * @throws IllegalArgumentException with the offending line number if a line is invalid
     */
    public static List<PortForwardSpec> parse(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptyList();
        }
        final List<PortForwardSpec> result = new ArrayList<>();
        final String[] lines = text.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            final int comment = line.indexOf('#');
            if (comment >= 0) {
                line = line.substring(0, comment);
            }
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            final Matcher m = LINE.matcher(line);
            if (!m.matches()) {
                throw new IllegalArgumentException("Line " + (i + 1) + ": expected "
                        + "'[bindAddress:]bindPort=targetHost:targetPort', got '" + line + "'");
            }
            final String bindAddr = m.group("bindAddr") != null ? m.group("bindAddr") : DEFAULT_BIND_ADDRESS;
            try {
                result.add(new PortForwardSpec(bindAddr, Integer.parseInt(m.group("bindPort")),
                        m.group("host"), Integer.parseInt(m.group("port"))));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Line " + (i + 1) + ": " + e.getMessage(), e);
            }
        }
        return result;
    }

    @Override
    public String toString() {
        return bindAddress + ":" + bindPort + " -> " + targetHost + ":" + targetPort;
    }
}
