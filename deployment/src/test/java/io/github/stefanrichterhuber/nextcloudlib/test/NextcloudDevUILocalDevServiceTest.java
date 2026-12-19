package io.github.stefanrichterhuber.nextcloudlib.test;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Predicate;

import org.jboss.logging.Logger;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.quarkus.devui.tests.DevUIJsonRPCTest;
import io.quarkus.test.QuarkusDevModeTest;

/**
 * Dev UI against the Nextcloud dev service: credentials are exposed, occ
 * commands work, webhook events are captured, replayed and survive hot reload.
 * Requires Docker.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class NextcloudDevUILocalDevServiceTest extends DevUIJsonRPCTest {

    @RegisterExtension
    static final QuarkusDevModeTest devModeTest = new QuarkusDevModeTest()
            .setArchiveProducer(() -> ShrinkWrap.create(JavaArchive.class)
                    .addClass(DevUITestEventHandler.class)
                    // Delete the ephemeral tokens immediately to test the admin fallback on replay
                    .addAsResource(new StringAsset("""
                            quarkus.http.port=8080
                            nextcloud.webhook.cleanup-auth-tokens=true
                            """), "application.properties"));

    private static final Logger LOG = Logger.getLogger(NextcloudDevUILocalDevServiceTest.class);
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String OTHER_USER = "devui-user";
    private static final String OTHER_PASSWORD = "Dev-UI-Test-Passw0rd-2026";
    private static final int MAX_REPLAY_RETRIES = 4;

    /** App passwords created by requests answered with an error */
    private final Set<Integer> orphanedAppPasswords = new HashSet<>();

    public NextcloudDevUILocalDevServiceTest() {
        super("nextcloudlib");
    }

    /*
     * Note: QuarkusDevModeTest restarts the application (and the dev service) for
     * every test method, so related checks are grouped into few methods.
     */

    @Test
    @Order(1)
    public void instanceToolsAndHandlers() throws Exception {
        final JsonNode info = executeJsonRPCMethod("getInstanceInfo");
        Assertions.assertEquals("LOCAL_DEV_SERVICE", info.get("mode").asString());
        Assertions.assertTrue(info.get("localDevService").asBoolean());
        Assertions.assertFalse(info.get("password").asString().isEmpty());
        Assertions.assertTrue(info.get("containerId").isString());
        Assertions.assertEquals("Local dev service", executeJsonRPCMethod("getModeText").asString());
        Assertions.assertTrue(executeJsonRPCMethod("getContainerStatus").get("available").asBoolean());

        // occ console
        final JsonNode result = executeJsonRPCMethod("runOcc", Map.of("command", "occ app:list --output=json"));
        Assertions.assertTrue(result.get("available").asBoolean());
        Assertions.assertEquals(0, result.get("exitCode").asInt());
        Assertions.assertTrue(result.get("stdout").asString().contains("webhook_listeners"));

        // Handlers and their registered webhooks
        final JsonNode handlers = executeJsonRPCMethod("getHandlers");
        Assertions.assertTrue(handlers.get("eventsEnabled").asBoolean());
        Assertions.assertEquals(1, handlers.get("handlers").size());
        final JsonNode handler = handlers.get("handlers").get(0);
        Assertions.assertTrue(handler.get("requestAuthToken").asBoolean());
        Assertions.assertEquals(1, handler.get("registeredWebhooks").size());
    }

    @Test
    @Order(2)
    public void eventsAreCapturedReplayedAndSurviveHotReload() throws Exception {
        // The webhook background worker of the dev service delivers the events
        upload("devui-ok.txt");
        upload("devui-fail.txt");

        final JsonNode ok = awaitEvent(e -> e.get("json").asString().contains("devui-ok.txt")
                && !e.get("status").asString().equals("PENDING"));
        Assertions.assertEquals("OK", ok.get("status").asString());
        Assertions.assertEquals("ORIGINAL", ok.get("credentialSource").asString());
        // Ephemeral tokens are masked
        Assertions.assertTrue(ok.get("json").asString().contains("\"token\" : \"********\""),
                "token must be masked: " + ok.get("json").asString());

        final JsonNode failed = awaitEvent(e -> e.get("json").asString().contains("devui-fail.txt")
                && !e.get("status").asString().equals("PENDING"));
        Assertions.assertEquals("FAILED", failed.get("status").asString());
        Assertions.assertTrue(failed.get("error").asString().contains("Handler failure"));

        // Token was deleted after processing (cleanup-auth-tokens=true) -> temporary
        // app password of the original user (admin, password from the config), deleted
        // again after the replay
        final String okId = ok.get("id").asString();
        awaitEvent(e -> e.get("id").asString().equals(okId) && e.get("tokenRevoked").asBoolean());
        final JsonNode replay = retryReplay("admin", () -> replay(okId, "", ""));
        Assertions.assertTrue(replay.get("success").asBoolean(), replay.toString());
        Assertions.assertEquals("TEMPORARY", replay.get("credentialSource").asString());
        final String replayId = replay.get("id").asString();
        final JsonNode replayed = awaitEvent(e -> e.get("id").asString().equals(replayId)
                && !e.get("status").asString().equals("PENDING"));
        Assertions.assertEquals("OK", replayed.get("status").asString());
        Assertions.assertEquals(okId, replayed.get("replayOf").asString());
        Assertions.assertEquals("admin", replayed.get("triggerUser").asString());
        awaitEvent(e -> e.get("id").asString().equals(replayId) && e.get("tokenRevoked").asBoolean());
        assertNoReplayAppPasswordLeft("admin");

        // Event of a user without configured password: the password must be entered
        createUser(OTHER_USER, OTHER_PASSWORD);
        upload(OTHER_USER, OTHER_PASSWORD, "devui-other.txt");
        final JsonNode other = awaitEvent(e -> e.get("json").asString().contains("devui-other.txt")
                && e.get("tokenRevoked").asBoolean());
        Assertions.assertEquals(OTHER_USER, other.get("triggerUser").asString());
        final String otherId = other.get("id").asString();

        final JsonNode noPassword = replay(otherId, "", "");
        Assertions.assertFalse(noPassword.get("success").asBoolean());
        Assertions.assertTrue(noPassword.get("passwordRequired").asBoolean(), noPassword.toString());
        Assertions.assertEquals(OTHER_USER, noPassword.get("user").asString());

        final JsonNode wrongPassword = replay(otherId, "", "wrong-password");
        Assertions.assertFalse(wrongPassword.get("success").asBoolean());
        Assertions.assertTrue(wrongPassword.get("passwordRequired").asBoolean(), wrongPassword.toString());

        final JsonNode withPassword = retryReplay(OTHER_USER, () -> replay(otherId, "", OTHER_PASSWORD));
        Assertions.assertTrue(withPassword.get("success").asBoolean(), withPassword.toString());
        Assertions.assertEquals("TEMPORARY", withPassword.get("credentialSource").asString());
        final String otherReplayId = withPassword.get("id").asString();
        final JsonNode otherReplayed = awaitEvent(e -> e.get("id").asString().equals(otherReplayId)
                && !e.get("status").asString().equals("PENDING") && e.get("tokenRevoked").asBoolean());
        Assertions.assertEquals("OK", otherReplayed.get("status").asString());
        Assertions.assertEquals(OTHER_USER, otherReplayed.get("triggerUser").asString());
        assertNoReplayAppPasswordLeft(OTHER_USER);

        // The entered password is kept for further replays
        final JsonNode remembered = retryReplay(OTHER_USER, () -> {
            final JsonNode result = replay(otherId, "", "");
            if (isAppPasswordFailure(result)) {
                // The password was forgotten: enter it again for the next attempt
                retryReplay(OTHER_USER, () -> replay(otherId, "", OTHER_PASSWORD));
            }
            return result;
        });
        Assertions.assertTrue(remembered.get("success").asBoolean(), remembered.toString());

        // Edit & replay: the edited event makes the handler fail
        final String edited = ok.get("json").asString().replace("devui-ok.txt", "devui-fail-edited.txt");
        final JsonNode editedReplay = retryReplay("admin", () -> replay(okId, edited, ""));
        Assertions.assertTrue(editedReplay.get("success").asBoolean(), editedReplay.toString());
        final String editedId = editedReplay.get("id").asString();
        final JsonNode editedEvent = awaitEvent(e -> e.get("id").asString().equals(editedId)
                && !e.get("status").asString().equals("PENDING"));
        Assertions.assertEquals("FAILED", editedEvent.get("status").asString());
        Assertions.assertTrue(editedEvent.get("error").asString().contains("devui-fail-edited.txt"));

        // Invalid JSON is rejected
        final JsonNode invalid = replay(okId, "{ not json", "");
        Assertions.assertFalse(invalid.get("success").asBoolean());

        // Events survive a hot reload
        final int before = executeJsonRPCMethod("getEvents").size();
        Assertions.assertTrue(before > 0);
        devModeTest.modifySourceFile(DevUITestEventHandler.class, s -> s.replace("Handler failure", "Failure"));
        // Any request triggers the reload
        HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:8080/")).build(),
                HttpResponse.BodyHandlers.discarding());
        Assertions.assertEquals(before, executeJsonRPCMethod("getEvents").size());
    }

    private JsonNode replay(String id, String editedJson, String password) throws Exception {
        return executeJsonRPCMethod("replay",
                Map.of("id", id, "editedJson", editedJson, "confirmed", false, "password", password));
    }

    /**
     * Repeats a replay expected to succeed if no temporary app password could be
     * created: the Nextcloud dev service (SQLite) sporadically answers with HTTP
     * 500 under load. It might have created the app password nevertheless. Nobody
     * knows its secret, so it cannot be deleted and is ignored by
     * {@link #assertNoReplayAppPasswordLeft(String)}.
     */
    private JsonNode retryReplay(String user, Callable<JsonNode> replay) throws Exception {
        JsonNode result = replay.call();
        for (int retry = 1; retry <= MAX_REPLAY_RETRIES && isAppPasswordFailure(result); retry++) {
            orphanedAppPasswords.addAll(replayAppPasswords(user));
            Thread.sleep(1000L * retry);
            result = replay.call();
        }
        return result;
    }

    private static boolean isAppPasswordFailure(JsonNode result) {
        return !result.get("success").asBoolean()
                && result.get("message").asString().startsWith("Could not create a temporary app password");
    }

    private void upload(String name) throws Exception {
        final JsonNode info = executeJsonRPCMethod("getInstanceInfo");
        upload(info.get("user").asString(), info.get("password").asString(), name);
    }

    private void upload(String user, String password, String name) throws Exception {
        final HttpRequest request = HttpRequest.newBuilder(
                URI.create(nextcloudUrl() + "/remote.php/dav/files/" + user + "/" + name))
                .header("Authorization", basicAuth(user, password))
                .PUT(HttpRequest.BodyPublishers.ofString("Dev UI test"))
                .build();
        final HttpResponse<String> response = sendToNextcloud(request);
        Assertions.assertTrue(response.statusCode() < 300,
                "Upload failed with HTTP " + response.statusCode() + ": " + response.body());
    }

    /**
     * Sends a request to the Nextcloud dev service and repeats it on server errors
     * (HTTP 5xx), which occur sporadically shortly after its start and under load.
     * The errors are logged, since only the body tells the reason.
     */
    private static HttpResponse<String> sendToNextcloud(HttpRequest request) throws Exception {
        final long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (true) {
            final HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 500 || System.nanoTime() > deadline) {
                return response;
            }
            LOG.warnf("%s %s failed with HTTP %d, trying again: %s", request.method(), request.uri(),
                    response.statusCode(), response.body());
            Thread.sleep(1000);
        }
    }

    /**
     * Creates a Nextcloud user with the provisioning API
     */
    private void createUser(String user, String password) throws Exception {
        final JsonNode info = executeJsonRPCMethod("getInstanceInfo");
        final String body = "userid=" + URLEncoder.encode(user, StandardCharsets.UTF_8) + "&password="
                + URLEncoder.encode(password, StandardCharsets.UTF_8);
        final HttpRequest request = HttpRequest.newBuilder(URI.create(nextcloudUrl() + "/ocs/v1.php/cloud/users"))
                .header("Authorization", basicAuth(info.get("user").asString(), info.get("password").asString()))
                .header("OCS-APIRequest", "true")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        final HttpResponse<String> response = sendToNextcloud(request);
        // 102: user already exists, i.e. was created by a request answered with an error
        Assertions.assertTrue(response.statusCode() < 300 && (response.body().contains("<statuscode>100</statuscode>")
                || response.body().contains("<statuscode>102</statuscode>")),
                "Creating user failed: " + response.body());
    }

    private void assertNoReplayAppPasswordLeft(String user) throws Exception {
        final Set<Integer> left = replayAppPasswords(user);
        left.removeAll(orphanedAppPasswords);
        Assertions.assertEquals(Set.of(), left, "App passwords of replays not deleted");
    }

    /**
     * @return ids of the app passwords of the user created for replays
     */
    private Set<Integer> replayAppPasswords(String user) throws Exception {
        final JsonNode tokens = executeJsonRPCMethod("runOcc",
                Map.of("command", "user:auth-tokens:list " + user + " --output=json"));
        Assertions.assertEquals(0, tokens.get("exitCode").asInt(), tokens.toString());
        final Set<Integer> ids = new HashSet<>();
        for (JsonNode token : JsonMapper.shared().readTree(tokens.get("stdout").asString())) {
            if (token.get("name").asString().equals("Quarkus Dev UI event replay")) {
                ids.add(token.get("id").asInt());
            }
        }
        return ids;
    }

    private String nextcloudUrl() throws Exception {
        return executeJsonRPCMethod("getInstanceInfo").get("url").asString();
    }

    private static String basicAuth(String user, String password) {
        return "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode awaitEvent(Predicate<JsonNode> condition) throws Exception {
        final long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            for (JsonNode e : executeJsonRPCMethod("getEvents")) {
                if (condition.test(e)) {
                    return e;
                }
            }
            Thread.sleep(1000);
        }
        Assertions.fail("Event not received in time: " + executeJsonRPCMethod("getEvents"));
        return null;
    }
}
