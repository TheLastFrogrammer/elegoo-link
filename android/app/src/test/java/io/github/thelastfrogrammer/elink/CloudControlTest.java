package io.github.thelastfrogrammer.elink;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

public class CloudControlTest {
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    @After public void stop() { worker.shutdownNow(); }

    /** Fake Agora: records calls and lets the test play the printer's replies. */
    private static final class FakeLink implements CloudControl.Link {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final BlockingQueue<String[]> published = new LinkedBlockingQueue<>();
        /** When each publish happened (System.nanoTime), so spacing is measured at the link, not after the test thread wakes. */
        final java.util.List<Long> publishedAt = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        volatile Events events; volatile boolean failLogin, failPublish, closed;
        volatile String disconnected = "";
        public void login(String appId, String rtmUserId, String token, Events events) throws IOException {
            calls.add("login " + appId + " " + rtmUserId + " " + token);
            if (failLogin) throw new IOException("Could not sign in to cloud control through the cloud (LOGIN_REJECTED).");
            this.events = events;
        }
        boolean dropSubscribe;
        public void subscribe(String channel) throws IOException {
            calls.add("subscribe " + channel);
            if (dropSubscribe) throw new CloudControl.LinkDisconnected();
        }
        public void publish(String channel, String text) throws IOException {
            publishedAt.add(System.nanoTime()); calls.add("publish " + channel);
            if (failPublish) throw new CloudControl.LinkDisconnected();
            published.add(new String[] {channel, text});
        }
        public String disconnectedReason() { return disconnected; }
        public void close() { closed = true; calls.add("close"); }
    }
    private static final class Replies implements CloudControl.Reply {
        final BlockingQueue<String> results = new LinkedBlockingQueue<>();
        public void done(boolean acknowledged, String message) { results.add((acknowledged ? "ok: " : "fail: ") + message); }
        String take() throws InterruptedException { String value = results.poll(5, TimeUnit.SECONDS); assertNotNull("Expected a reply", value); return value; }
    }
    private final List<FakeLink> links = new CopyOnWriteArrayList<>();
    private int credentialRequests;
    private CloudControl control(long timeoutMs, long idleMs) {
        return new CloudControl(() -> { credentialRequests++; return new CloudApi.AgoraCredential("12345", "rtm-user", "rtm-token"); },
            () -> { FakeLink link = new FakeLink(); links.add(link); return link; }, worker, timeoutMs, idleMs);
    }
    private static String[] take(FakeLink link) throws InterruptedException { String[] value = link.published.poll(5, TimeUnit.SECONDS); assertNotNull("Expected a publish", value); return value; }

    @Test public void connectOnlyNeverPublishesAndReusesHealthySession() throws Exception {
        CloudControl c=control(3000,60000);
        BlockingQueue<String> result=new LinkedBlockingQueue<>();
        for (int i=0;i<2;i++) {
            c.connectOnly(result::add);
            assertEquals("",result.poll(5,TimeUnit.SECONDS));
            assertTrue(c.connected());
        }
        assertEquals(1,links.size());
        assertEquals(2,links.get(0).calls.size());
        assertTrue(links.get(0).published.isEmpty());
        assertEquals(0,c.outstanding());
        links.get(0).disconnected=CloudControl.CONTROL_DISCONNECTED;
        c.connectOnly(result::add);
        assertEquals("",result.poll(5,TimeUnit.SECONDS));
        assertTrue(links.get(0).closed);
        assertEquals(2,links.size());
        assertTrue(links.get(1).published.isEmpty());
        assertEquals("",c.endedReason());
    }

    @Test public void connectOnlyAfterUnconfirmedPauseDoesNotReplay() throws Exception {
        CloudControl c=control(5000,60000);
        BlockingQueue<String> result=new LinkedBlockingQueue<>();
        c.connectOnly(result::add);
        assertEquals("",result.poll(5,TimeUnit.SECONDS));
        FakeLink failed=links.get(0);
        failed.failPublish=true;
        Replies reply=new Replies();
        c.send("SN818",Cc2Codec.request(0,Cc2Codec.PAUSE),reply);
        assertTrue(reply.take().contains(CloudControl.OUTCOME_UNKNOWN));
        c.connectOnly(result::add);
        assertEquals("",result.poll(5,TimeUnit.SECONDS));
        assertEquals(1,failed.publishedAt.size());
        assertTrue(links.get(1).publishedAt.isEmpty());
        assertEquals(0,c.outstanding());
    }

    @Test public void connectOnlyReportsLoginFailureAndClosesLink() throws Exception {
        FakeLink refused=new FakeLink(); refused.failLogin=true;
        CloudControl c=new CloudControl(()->new CloudApi.AgoraCredential("id","rtm","token"),()->refused,worker);
        BlockingQueue<String> result=new LinkedBlockingQueue<>();
        c.connectOnly(result::add);
        assertTrue(result.poll(5,TimeUnit.SECONDS).contains("LOGIN_REJECTED"));
        assertTrue(refused.closed);
        assertFalse(c.connected());
        assertTrue(refused.publishedAt.isEmpty());
    }

    @Test public void pauseGoesToTheUserChannelAndTheMatchingReplyAcknowledges() throws Exception {
        CloudControl control = control(5000, 60000); Replies replies = new Replies();
        control.send("SN818", Cc2Codec.request(99, Cc2Codec.PAUSE), replies);
        String[] sent = take(waitForLink());
        FakeLink link = links.get(0);
        assertEquals(Arrays.asList("login " + CloudControl.AGORA_APP_ID + " rtm-user rtm-token", "subscribe 12345", "publish 12345SN818"), link.calls);
        assertEquals("12345SN818", sent[0]);
        JSONObject request = new JSONObject(sent[1]);
        assertEquals(Cc2Codec.PAUSE, request.getInt("method")); assertNotEquals(99, request.getInt("id"));
        // Replies from another publisher or with another id are ignored.
        link.events.message("12345OTHER", new JSONObject().put("id", request.getInt("id")).put("result", new JSONObject().put("error_code", 0)).toString());
        link.events.message("12345SN818", new JSONObject().put("id", request.getInt("id") + 1).put("result", new JSONObject().put("error_code", 0)).toString());
        link.events.message("12345SN818", "not json");
        link.events.message("12345SN818", new JSONObject().put("id", request.getInt("id")).put("method", Cc2Codec.PAUSE).put("result", new JSONObject().put("error_code", 0)).toString());
        assertTrue(replies.take().startsWith("ok: Printer acknowledged through the cloud"));
        // A second command reuses the session.
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.RESUME), new Replies());
        take(link); assertEquals(1, links.size()); assertEquals(1, credentialRequests);
    }

    @Test public void consecutiveCommandsGoOutAtLeastTheSpacingApart() throws Exception {
        CloudControl control = control(5000, 60000).spacing(600);
        Replies first = new Replies(), second = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.STATUS), first);
        JSONObject sent = new JSONObject(take(waitForLink())[1]);
        links.get(0).events.message("12345SN818", new JSONObject().put("id", sent.getInt("id")).put("method", Cc2Codec.STATUS).put("result", new JSONObject().put("error_code", 0)).toString());
        first.take();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.STATUS), second);
        take(links.get(0)); java.util.List<Long> at = links.get(0).publishedAt; long gapMs = (at.get(at.size() - 1) - at.get(at.size() - 2)) / 1_000_000;
        assertTrue("second command waited for the spacing: " + gapMs + " ms", gapMs >= 590);
    }

    @Test public void queryResultsAreDelivered() throws Exception {
        CloudControl control = control(5000, 60000);
        BlockingQueue<JSONObject> results = new LinkedBlockingQueue<>();
        control.send("SN818", Cc2Codec.filesRequest(1, "local", 0), new CloudControl.Reply() {
            public void done(boolean acknowledged, String message) { }
            public void done(boolean acknowledged, String message, JSONObject result) { if (acknowledged) results.add(result); }
        });
        JSONObject request = new JSONObject(take(waitForLink())[1]);
        assertEquals("local", request.getJSONObject("params").getString("storage_media"));
        links.get(0).events.message("12345SN818", new JSONObject().put("id", request.getInt("id")).put("method", Cc2Codec.FILES)
            .put("result", new JSONObject().put("file_list", new org.json.JSONArray().put(new JSONObject().put("filename", "a.gcode")))).toString());
        JSONObject result = results.poll(5, TimeUnit.SECONDS);
        assertNotNull(result); assertEquals("a.gcode", result.getJSONArray("file_list").getJSONObject(0).getString("filename"));
    }

    @Test public void printerErrorCodeIsReported() throws Exception {
        CloudControl control = control(5000, 60000); Replies replies = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.STOP), replies);
        JSONObject request = new JSONObject(take(waitForLink())[1]);
        links.get(0).events.message("12345SN818", new JSONObject().put("id", request.getInt("id")).put("method", Cc2Codec.STOP).put("result", new JSONObject().put("error_code", 1010)).toString());
        assertEquals("fail: " + PrinterErrors.code(1010), replies.take());
    }

    @Test public void silenceTimesOutWithoutRepeatingAndAllowsTheNextCommand() throws Exception {
        CloudControl control = control(200, 60000); Replies replies = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.PAUSE), replies);
        take(waitForLink());
        assertTrue(replies.take().startsWith("fail: No reply through the cloud"));
        Thread.sleep(300);
        assertTrue("The command must not be repeated", links.get(0).published.isEmpty());
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.RESUME), new Replies());
        take(links.get(0));
    }

    @Test public void oneCommandAtATimeTheSecondWaitsUnsentAndNothingIsSentTwice() throws Exception {
        CloudControl control = control(5000, 60000); Replies first = new Replies(), second = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.PAUSE), first);
        String[] pause = take(waitForLink());
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.STOP), second);
        Thread.sleep(300);
        assertNull("the second command is not sent while the first is pending", links.get(0).published.poll());
        assertEquals(2, control.outstanding());
        FakeLink link = links.get(0);
        link.events.message("12345SN818", new JSONObject().put("id", new JSONObject(pause[1]).getInt("id")).put("method", Cc2Codec.PAUSE).put("result", new JSONObject().put("error_code", 0)).toString());
        assertTrue(first.take().startsWith("ok:"));
        String[] stop = take(link);
        assertEquals(Cc2Codec.STOP, new JSONObject(stop[1]).getInt("method"));
        assertNull("the first command was not sent again", link.published.poll(300, TimeUnit.MILLISECONDS));
    }

    @Test public void aWaitingCommandThatNeverGetsItsTurnIsReportedAsNotSent() throws Exception {
        CloudControl control = control(60000, 120000); Replies first = new Replies(), second = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.PAUSE), first);
        take(waitForLink());
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.STOP), second);
        control.close();
        String text = second.take();
        assertTrue(text, text.startsWith("fail:") && text.contains("not sent"));
    }

    @Test public void sessionTakenOverElsewhereFailsThePendingCommandAndReconnectsOnlyOnTheNextCommand() throws Exception {
        CloudControl control = control(5000, 60000); Replies replies = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.PAUSE), replies);
        take(waitForLink());
        links.get(0).events.ended("Another Elegoo app signed in");
        assertEquals("fail: Another Elegoo app signed in " + CloudControl.OUTCOME_UNKNOWN, replies.take());
        waitFor(() -> links.get(0).closed);
        assertFalse(control.connected()); assertEquals("Another Elegoo app signed in", control.endedReason());
        Thread.sleep(200); assertEquals(1, links.size());
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.RESUME), new Replies());
        waitFor(() -> links.size() == 2); assertEquals("", control.endedReason());
    }

    @Test public void staleConnectionIsReplacedBeforePublishingTheNextAction() throws Exception {
        CloudControl control = control(5000, 60000);
        BlockingQueue<String> listening = new LinkedBlockingQueue<>();
        control.listen(1000, listening::add);
        assertEquals("", listening.poll(5, TimeUnit.SECONDS));
        FakeLink stale = links.get(0);
        stale.disconnected = CloudControl.CONTROL_DISCONNECTED;

        control.send("SN818", Cc2Codec.request(0, Cc2Codec.PAUSE), new Replies());
        waitFor(() -> links.size() == 2);
        assertEquals(Cc2Codec.PAUSE, new JSONObject(take(links.get(1))[1]).getInt("method"));
        assertTrue(stale.closed);
        assertTrue(stale.published.isEmpty());
    }

    @Test public void subscriptionLossGetsOneNewSessionBeforeAnyPublish() throws Exception {
        for (boolean repeated : new boolean[]{false, true}) {
            List<FakeLink> attempts = new CopyOnWriteArrayList<>();
            CloudControl control = new CloudControl(() -> new CloudApi.AgoraCredential("12345", "user", "token"),
                () -> {
                    FakeLink link = new FakeLink();
                    link.dropSubscribe = attempts.isEmpty() || repeated;
                    attempts.add(link);
                    return link;
                }, worker, 5000, 60000);
            Replies replies = new Replies();
            control.send("SN818", Cc2Codec.request(0, Cc2Codec.PAUSE), replies);
            if (repeated) assertTrue(replies.take().contains("not sent"));
            else { waitFor(() -> attempts.size() == 2); take(attempts.get(1)); }
            assertEquals(2, attempts.size());
            assertTrue(attempts.get(0).closed);
            assertTrue(attempts.get(0).publishedAt.isEmpty());
            assertEquals(repeated ? 0 : 1, attempts.get(1).publishedAt.size());
            control.close();
        }
    }

    @Test public void publishDisconnectDoesNotReplayAnAttemptedCommand() throws Exception {
        CloudControl control = control(5000, 60000);
        BlockingQueue<String> listening = new LinkedBlockingQueue<>();
        control.listen(1000, listening::add);
        assertEquals("", listening.poll(5, TimeUnit.SECONDS));
        FakeLink failed = links.get(0);
        failed.failPublish = true;

        Replies replies = new Replies();
        control.send("SN818", Cc2Codec.request(0, Cc2Codec.PAUSE), replies);
        String message = replies.take();
        assertTrue(message, message.contains(CloudControl.CONTROL_DISCONNECTED));
        assertTrue(message, message.contains(CloudControl.OUTCOME_UNKNOWN));
        waitFor(() -> failed.closed);
        assertEquals(1, links.size());

        control.send("SN818", Cc2Codec.request(0, Cc2Codec.RESUME), new Replies());
        waitFor(() -> links.size() == 2);
        assertEquals(Cc2Codec.RESUME, new JSONObject(take(links.get(1))[1]).getInt("method"));
    }

    @Test public void unsupportedCommandsAndBadSerialsNeverConnect() throws Exception {
        CloudControl control = control(5000, 60000); Replies replies = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.CAMERA), replies);
        assertEquals("fail: This command is not available through the cloud.", replies.take());
        control.send("SN 818\";", Cc2Codec.request(1, Cc2Codec.PAUSE), replies);
        assertEquals("fail: Unknown printer serial.", replies.take());
        assertTrue(links.isEmpty()); assertEquals(0, credentialRequests);
    }

    @Test public void failedLoginIsReportedAndClosed() throws Exception {
        CloudControl control = new CloudControl(() -> new CloudApi.AgoraCredential("12345", "rtm-user", "rtm-token"),
            () -> { FakeLink link = new FakeLink(); link.failLogin = true; links.add(link); return link; }, worker, 5000, 60000);
        Replies replies = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.PAUSE), replies);
        assertEquals("fail: Could not sign in to cloud control through the cloud (LOGIN_REJECTED). This command was not sent.", replies.take());
        waitFor(() -> links.get(0).closed); assertFalse(control.connected());
    }

    @Test public void idleSessionCloses() throws Exception {
        CloudControl control = control(5000, 150); Replies replies = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.PAUSE), replies);
        JSONObject request = new JSONObject(take(waitForLink())[1]);
        links.get(0).events.message("12345SN818", new JSONObject().put("id", request.getInt("id")).put("method", Cc2Codec.PAUSE).put("result", new JSONObject().put("error_code", 0)).toString());
        replies.take();
        waitFor(() -> links.get(0).closed); assertFalse(control.connected());
    }

    private FakeLink waitForLink() throws InterruptedException { waitFor(() -> !links.isEmpty()); return links.get(0); }
    private interface Condition { boolean met(); }
    private static void waitFor(Condition condition) throws InterruptedException {
        for (int i = 0; i < 100 && !condition.met(); i++) Thread.sleep(50);
        assertTrue("Condition not met in time", condition.met());
    }
    @Test public void theCameraQuestionGoesOnlyThroughItsOwnButton() throws Exception {
        assertFalse("1042 stays off the general cloud route", CloudControl.allowed(Cc2Codec.CAMERA));
        CloudControl control = control(5000, 60000);
        Replies refused = new Replies();
        control.send("SN818", Cc2Codec.request(1, Cc2Codec.CAMERA), refused);
        assertTrue(refused.take().contains("not available through the cloud"));
        Replies asked = new Replies();
        control.askCamera("SN818", asked);
        JSONObject sent = new JSONObject(take(waitForLink())[1]);
        assertEquals(Cc2Codec.CAMERA, sent.getInt("method"));
    }
    @Test public void theCameraAnswerIsDescribedWithoutTheAddress() throws Exception {
        String text = CloudControl.describeCameraAnswer(true, "", new JSONObject().put("error_code", 0).put("url", "http://192.168.1.50:8080/?action=stream"));
        assertTrue(text, text.contains("http on a private address, port 8080")); assertFalse(text, text.contains("192.168"));
        assertTrue(CloudControl.describeCameraAnswer(false, "No reply from the printer through the cloud.", new JSONObject()).startsWith("no answer"));
        assertTrue(CloudControl.describeCameraAnswer(true, "", new JSONObject().put("error_code", 0)).contains("fields error_code"));
    }
    @Test public void aDoubleJoinIsExplained() {
        assertTrue(CloudCameraActivity.explain("Disconnected from the camera service (UID_BANNED).").contains("twice at once"));
    }

    @Test public void listeningKeepsWhatThePrinterNamesAndSendsNothing() throws Exception {
        CloudControl control = control(5000, 200);
        BlockingQueue<String> result = new LinkedBlockingQueue<>();
        control.listen(60_000, result::add);
        assertEquals("", result.poll(5, TimeUnit.SECONDS));
        FakeLink link = waitForLink();
        // A message from the printer that nobody asked for, naming the file it fetches (nested, as a JSON string).
        String params = new JSONObject().put("taskID", "t1").put("file", new JSONObject().put("objectName", "gcode/user/abc/Benchy_PLA.gcode")).toString();
        link.events.message("12345SN818", new JSONObject().put("method", 6006).put("params", params).toString());
        link.events.message("12345SN818", new JSONObject().put("method", 6006).put("result", new JSONObject().put("url", "https://evil.example/Benchy_PLA.gcode")).toString());
        for (int i = 0; i < 50 && CloudFileRoute.heardFor("SN818", "Benchy_PLA.gcode") == null; i++) Thread.sleep(20);
        CloudApi.Reference heard = CloudFileRoute.heardFor("SN818", "/local/Benchy_PLA.gcode");
        assertNotNull(heard); assertEquals("gcode/user/abc/Benchy_PLA.gcode", heard.objectName);
        assertNull("only a reference ending with the file's name counts", CloudFileRoute.heardFor("SN818", "Other.gcode"));
        assertEquals("a link off Elegoo's domains is not kept", 1, CloudFileRoute.heardCount("SN818"));
        Thread.sleep(500);
        assertFalse("still connected while listening", link.closed);
        assertFalse("nothing was published", link.calls.stream().anyMatch(c -> c.startsWith("publish")));
    }
}
