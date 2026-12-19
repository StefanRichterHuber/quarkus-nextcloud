package io.github.stefanrichterhuber.nextcloudlib.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;

import io.quarkus.devui.tests.DevUIJsonRPCTest;
import io.quarkus.test.QuarkusDevModeTest;

/**
 * Password handling of the Dev UI when replaying an event requires a temporary
 * app password: only a password rejected by Nextcloud is asked for again. Uses
 * a fake Nextcloud to get reproducible errors.
 */
public class NextcloudDevUIReplayPasswordTest extends DevUIJsonRPCTest {
    private static final String USER = "alice";
    private static final String PASSWORD = "correct-password";
    private static final String WEBHOOK_SECRET = "webhook-secret";

    /** HTTP status of the fake Nextcloud for requests with the correct password */
    private static volatile int appPasswordStatus = 200;
    private static final HttpServer NEXTCLOUD = startNextcloud();

    @RegisterExtension
    static final QuarkusDevModeTest devModeTest = new QuarkusDevModeTest()
            .setArchiveProducer(() -> ShrinkWrap.create(JavaArchive.class)
                    .addClass(DevUITestEventHandler.class)
                    .addAsResource(new StringAsset("""
                            quarkus.http.port=8080
                            nextcloud.url=http://localhost:%d
                            nextcloud.user=admin
                            nextcloud.password=admin
                            nextcloud.webhook.secret=%s
                            """.formatted(NEXTCLOUD.getAddress().getPort(), WEBHOOK_SECRET)),
                            "application.properties"));

    public NextcloudDevUIReplayPasswordTest() {
        super("nextcloudlib");
    }

    @AfterAll
    static void stopNextcloud() {
        NEXTCLOUD.stop(0);
    }

    @Test
    public void onlyRejectedPasswordIsAskedForAgain() throws Exception {
        final String id = captureEvent();

        final JsonNode unknown = replay(id, "");
        Assertions.assertTrue(unknown.path("passwordRequired").asBoolean(), unknown.toString());

        // Rejected password: asked for again
        final JsonNode wrong = replay(id, "wrong-password");
        Assertions.assertFalse(wrong.get("success").asBoolean());
        Assertions.assertTrue(wrong.path("passwordRequired").asBoolean(), wrong.toString());
        Assertions.assertEquals(USER, wrong.get("user").asString());
        Assertions.assertTrue(wrong.get("message").asString().contains("rejected the password"), wrong.toString());

        // Server error: reported as such
        appPasswordStatus = 500;
        final JsonNode error = replay(id, PASSWORD);
        Assertions.assertFalse(error.get("success").asBoolean());
        Assertions.assertFalse(error.path("passwordRequired").asBoolean(), error.toString());
        Assertions.assertTrue(error.get("message").asString().contains("HTTP 500"), error.toString());

        // The entered password was kept
        appPasswordStatus = 200;
        final JsonNode success = replay(id, "");
        Assertions.assertTrue(success.get("success").asBoolean(), success.toString());
        Assertions.assertEquals("TEMPORARY", success.get("credentialSource").asString());
    }

    private JsonNode replay(String id, String password) throws Exception {
        return executeJsonRPCMethod("replay",
                Map.of("id", id, "editedJson", "", "confirmed", true, "password", password));
    }

    /**
     * Sends an event without auth token to the application
     *
     * @return id of the captured event
     */
    private String captureEvent() throws Exception {
        final String handlerId = executeJsonRPCMethod("getHandlers").get("handlers").get(0).get("id").asString();
        final HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:8080/webhook/" + handlerId))
                .header("Content-Type", "application/json")
                .header("X-Nextcloud-Webhook-Secret", WEBHOOK_SECRET)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"event": {"class": "OCP\\\\Files\\\\Events\\\\Node\\\\NodeCreatedEvent",
                                   "node": {"id": 1, "path": "/alice/files/test.txt"}},
                         "user": {"uid": "alice", "displayName": "Alice"}, "time": 1700100000}
                        """))
                .build();
        final HttpResponse<String> response = HttpClient.newHttpClient().send(request,
                HttpResponse.BodyHandlers.ofString());
        Assertions.assertEquals(200, response.statusCode(), response.body());
        final JsonNode events = executeJsonRPCMethod("getEvents");
        Assertions.assertEquals(1, events.size(), events.toString());
        return events.get(0).get("id").asString();
    }

    private static HttpServer startNextcloud() {
        try {
            final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", exchange -> respond(exchange, 200, "[]"));
            server.createContext("/ocs/v2.php/core/getapppassword", exchange -> {
                final String expected = "Basic " + Base64.getEncoder()
                        .encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
                if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    respond(exchange, 401, "[]");
                } else if (appPasswordStatus != 200) {
                    respond(exchange, appPasswordStatus, "[]");
                } else {
                    respond(exchange, 200, "{\"apppassword\": \"temporary-app-password\"}");
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void respond(HttpExchange exchange, int status, String data) throws IOException {
        exchange.getRequestBody().readAllBytes();
        // Registration of the webhook
        final String payload = exchange.getRequestMethod().equals("POST") ? "{\"id\": 1}" : data;
        final byte[] body = """
                {"ocs": {"meta": {"status": "%s", "statuscode": %d, "message": ""}, "data": %s}}
                """.formatted(status == 200 ? "ok" : "failure", status, payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
