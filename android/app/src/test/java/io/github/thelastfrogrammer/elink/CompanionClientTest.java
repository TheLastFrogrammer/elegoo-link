package io.github.thelastfrogrammer.elink;

import android.content.Context;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=34)
public class CompanionClientTest {
    private static final String PASSWORD = "test only 123456!";
    private static String sample() throws Exception {
        return new JSONObject().put("version",1).put("simulated",true)
            .put("thermal",new JSONObject().put("state","live").put("frame",1).put("age_ms",100)
                .put("center_c",22.2).put("maximum_c",72.4))
            .put("printer",new JSONObject().put("state","live").put("age_ms",200)
                .put("status",new JSONObject().put("machine_status",new JSONObject().put("status",2))))
            .toString();
    }
    @Test public void literalHostsOnly() throws Exception {
        assertEquals("http://192.168.1.8:8765",CompanionClient.normalize(" 192.168.1.8/ "));
        assertEquals("https://100.127.255.3:9538",CompanionClient.normalize("HTTPS://100.127.255.3:9538/"));
        assertEquals("http://172.16.0.1:8765",CompanionClient.normalize("172.16.0.1"));
        for (String invalid : new String[]{"8.8.8.8","0.0.0.0","172.32.1.1","100.128.1.1","192.168.01.5",
                "10.0.1.1:65536","10.0.1.1:0","10.0.0.1:","10.1.256.1","10.1.2.3?key=test",
                "http://user@10.0.0.2","192.168.0.1/v1/status","127.1","pi.local","ftp://10.1.2.3"}) {
            assertThrows(invalid,IOException.class,()->CompanionClient.normalize(invalid));
        }
    }
    @Test public void credentialsAreEncryptedAndIndependentOfPrinter() throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        CredentialStore.testKey=new SecretKeySpec(new byte[32],"AES");
        try {
            CredentialStore store=new CredentialStore(context);
            store.saveSecret("camera-password:existing","other");
            assertTrue(CompanionClient.save(context,"10.0.0.8",PASSWORD));
            assertFalse(CompanionClient.save(context,"10.0.0.9","too short"));
            assertFalse(CompanionClient.save(context,"10.0.0.9",PASSWORD+"\n"));
            assertEquals("http://10.0.0.8:8765",CompanionClient.savedBase(context));
            assertEquals(PASSWORD,CompanionClient.savedPassword(context));
            String prefs=context.getSharedPreferences("printer-profile",0).getAll().toString();
            assertFalse(prefs.contains(PASSWORD));
            assertFalse(prefs.contains("10.0.0.8"));
            CompanionClient.forget(context);
            assertEquals("",CompanionClient.savedBase(context));
            assertEquals("",CompanionClient.savedPassword(context));
            assertEquals("other",store.load("camera-password:existing"));
        } finally { CredentialStore.testKey=null; }
    }
    @Test public void freshnessIsIndependentAndIncludesTransportDelay() throws Exception {
        JSONObject data=CompanionClient.parse(sample(),4900);
        assertEquals("stale",data.getJSONObject("thermal").getString("state"));
        assertTrue(data.getJSONObject("thermal").isNull("center_c"));
        assertEquals("live",data.getJSONObject("printer").getString("state"));
        JSONObject changed = new JSONObject(sample());
        changed.getJSONObject("printer").put("age_ms",45000);
        data=CompanionClient.parse(changed.toString(),0);
        assertEquals("stale",data.getJSONObject("printer").getString("state"));
        assertEquals(0,data.getJSONObject("printer").getJSONObject("status").length());
        assertEquals(22.2,data.getJSONObject("thermal").getDouble("center_c"),0.0001);
        changed.getJSONObject("thermal").put("age_ms",JSONObject.NULL);
        assertEquals("stale",CompanionClient.parse(changed.toString(),0).getJSONObject("thermal").getString("state"));
    }
    @Test public void malformedResponsesFailWithoutEchoingTheirContent() throws Exception {
        for (String bad : new String[]{sample()+PASSWORD,sample().replace("22.2","2001.0"),
                sample().replace("true","1"),sample().replace("live","other"),"{}", "[1,2]"}) {
            IOException e=assertThrows(IOException.class,()->CompanionClient.parse(bad,0));
            assertFalse(e.getMessage().contains(PASSWORD));
        }
    }

    /** A loopback fixture checks the request line and authentication and returns a controlled response. */
    private JSONObject exchange(boolean history, String response) throws Exception {
        try (ServerSocket server=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            Thread thread = new Thread(()->{
                try (Socket socket=server.accept()) {
                    socket.setSoTimeout(3000);
                    BufferedReader in=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
                    String request=in.readLine();
                    String auth="Authorization: Basic "+Base64.getEncoder().encodeToString(("workshop:"+PASSWORD).getBytes(StandardCharsets.US_ASCII));
                    boolean found=false;
                    for (String h; (h=in.readLine())!=null && !h.isEmpty();) if (h.equalsIgnoreCase(auth)) found=true;
                    if (!found || !request.startsWith("GET /v1/"+(history?"history":"status")+" ")) return;
                    socket.getOutputStream().write(("HTTP/1.0 "+response).getBytes(StandardCharsets.US_ASCII));
                } catch (IOException ignored) { }
            });
            thread.setDaemon(true); thread.start();
            String base="127.0.0.1:"+server.getLocalPort();
            return history ? CompanionClient.readHistory(base,PASSWORD) : CompanionClient.read(base,PASSWORD);
        }
    }
    @Test public void sendsAuthenticatedGetAndLimitsBothBodies() throws Exception {
        assertTrue(exchange(false,"200 OK\r\n\r\n"+sample()).getBoolean("simulated"));
        assertEquals(1,exchange(true,"200 OK\r\n\r\n{\"count\":1}").getInt("count"));
        assertTrue(assertThrows(IOException.class,()->exchange(false,"200 OK\r\nContent-Length: 131073\r\n\r\n")).getMessage().contains("too large"));
        assertTrue(assertThrows(IOException.class,()->exchange(true,"200 OK\r\nContent-Length: 524289\r\n\r\n")).getMessage().contains("too large"));
    }
    @Test public void refusesRedirectsAndPrivateServerErrors() {
        assertTrue(assertThrows(IOException.class,()->exchange(false,"302 Found\r\nLocation: http://127.0.0.1:1/\r\n\r\n")).getMessage().contains("Redirect"));
        IOException e=assertThrows(IOException.class,()->exchange(false,"401 Unauthorized\r\n\r\n"+PASSWORD));
        assertTrue(e.getMessage().contains("password"));
        assertFalse(e.getMessage().contains(PASSWORD));
    }
}
