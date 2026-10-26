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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The part of the Hetzner API that a server creation uses, served on the loopback address.
 */
final class FakeHetznerApi implements AutoCloseable {
    /** Answer of one POST request, {@code null} closes the connection without a response. */
    static final class Answer {
        final int status;
        final String body;

        /** Sent in small pieces for this long, so that no read timeout of the client ends the request. */
        final boolean trickle;

        Answer(int status, String body) {
            this(status, body, false);
        }

        Answer(int status, String body, boolean trickle) {
            this.status = status;
            this.body = body;
            this.trickle = trickle;
        }
    }

    private static final Pattern NAME = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern LOCATION = Pattern.compile("\"location\"\\s*:\\s*\"([^\"]+)\"");

    /** Names of the servers of all POST requests, in the order of their arrival. */
    final List<String> posts = new CopyOnWriteArrayList<>();
    /** Locations of all POST requests, in the order of their arrival. */
    final List<String> locations = new CopyOnWriteArrayList<>();
    /** Request URIs of the server listings. */
    final List<String> listRequests = new CopyOnWriteArrayList<>();
    /** Names of the servers that a listing shows, as running. */
    final List<String> visible = new CopyOnWriteArrayList<>();
    /** Answers of the POST requests in turn, the last one repeats. Empty: close without a response. */
    final List<Answer> answers = new CopyOnWriteArrayList<>();
    /** Close the connection after each lookup, so that the POST request needs a new one. */
    volatile boolean closeAfterLookup;
    /** Answer of the SSH key lookup, which comes before the POST request. */
    volatile Answer sshKeys = new Answer(200, "{\"ssh_keys\":[{\"id\":1,\"name\":\"ssh-private-key\"}],"
            + meta() + "}");

    /** Answer of a request for an action. */
    volatile Answer action;
    /** Answer of a request for a server by ID, {@code null}: the listing. */
    volatile Answer server;

    private final List<HttpServer> servers = new ArrayList<>();
    /** A trickled answer must not keep other requests waiting. */
    private final ExecutorService executor = Executors.newCachedThreadPool();

    FakeHetznerApi(InetAddress... addresses) throws IOException {
        int port = 0;
        for (InetAddress address : addresses) {
            final HttpServer server = HttpServer.create(new InetSocketAddress(address, port), 0);
            port = server.getAddress().getPort();
            server.createContext("/", this::handle);
            server.setExecutor(executor);
            server.start();
            servers.add(server);
        }
    }

    String url(String host) {
        return "http://" + host + ":" + servers.get(0).getAddress().getPort() + "/v1/";
    }

    private void handle(HttpExchange exchange) throws IOException {
        final String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        final String path = exchange.getRequestURI().getPath();
        if ("POST".equals(exchange.getRequestMethod()) && path.endsWith("/servers")) {
            final Matcher name = NAME.matcher(request);
            posts.add(name.find() ? name.group(1) : "");
            final Matcher location = LOCATION.matcher(request);
            locations.add(location.find() ? location.group(1) : "");
            final Answer answer = answers.isEmpty() ? null
                    : answers.get(Math.min(posts.size(), answers.size()) - 1);
            respond(exchange, answer, false);
        } else if (path.contains("/actions/")) {
            respond(exchange, action, closeAfterLookup);
        } else if (path.endsWith("/ssh_keys")) {
            respond(exchange, sshKeys, closeAfterLookup);
        } else if (server != null && path.matches(".*/servers/\\d+")) {
            respond(exchange, server, closeAfterLookup);
        } else {
            if (path.endsWith("/servers")) {
                listRequests.add(exchange.getRequestURI().toString());
            }
            final StringBuilder list = new StringBuilder();
            for (String name : visible) {
                list.append(list.length() == 0 ? "" : ",")
                        .append("{\"id\":1,\"name\":\"").append(name).append("\",\"status\":\"running\"}");
            }
            respond(exchange, new Answer(200, "{\"servers\":[" + list + "]," + meta() + "}"), closeAfterLookup);
        }
    }

    private static String meta() {
        return "\"meta\":{\"pagination\":{\"page\":1,\"per_page\":25,\"last_page\":1,\"total_entries\":1}}";
    }

    private static void respond(HttpExchange exchange, Answer answer, boolean close) throws IOException {
        if (answer != null) {
            final byte[] body = answer.body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if (close) {
                exchange.getResponseHeaders().add("Connection", "close");
            }
            exchange.sendResponseHeaders(answer.status,
                    answer.trickle ? 0 : body.length == 0 ? -1 : body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                if (answer.trickle) {
                    trickle(out);
                }
                out.write(body);
            }
        }
        exchange.close();
    }

    /** Send blanks, which JSON allows before a value, for 30 seconds. */
    private static void trickle(OutputStream out) throws IOException {
        for (int i = 0; i < 100; i++) {
            out.write(' ');
            out.flush();
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                throw new InterruptedIOException();
            }
        }
    }

    @Override
    public void close() {
        servers.forEach(server -> server.stop(0));
        executor.shutdownNow();
    }
}
