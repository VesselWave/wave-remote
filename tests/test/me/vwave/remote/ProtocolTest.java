package me.vwave.remote;

import android.content.Context;
import org.json.JSONObject;

import java.util.concurrent.*;

/** Drives the app's real Tv/WebSocket/Prefs classes against scripts/mock_tv.py. */
public final class ProtocolTest {
    static final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    static int failures;

    public static void main(String[] a) throws Exception {
        String host = a.length > 0 ? a[0] : "127.0.0.1";
        Context ctx = new Context();
        Prefs prefs = new Prefs(ctx);
        Tv[] self = new Tv[1];
        Tv tv = self[0] = new Tv(prefs, new Tv.Listener() {
            public void onState(Tv.State s, String d) { events.add("state:" + s + (d != null ? ":" + d : "")); }
            public void onVolume(int v, boolean m) { events.add("volume:" + v + ":" + m); }
            public void onName(String n) { events.add("name:" + n); }
            public void onPlayback() { events.add("playback:" + self[0].playback()); }
            public void onAwake() { events.add("awake"); }
        });
        java.nio.file.Path log = java.nio.file.Paths.get(a.length > 1 ? a[1] : "../mock_tv.log");
        long logStart = java.nio.file.Files.size(log);
        prefs.setTv(host, "Mock");

        // 1. First pairing: prompt, then registered with a client-key; cert pinned.
        main(tv::connect);
        expect("state:CONNECTING");
        expect("state:PAIRING:PROMPT");
        expect("state:READY");
        expect("volume:12:false");
        Thread.sleep(300);
        check("client-key stored", "mock-client-key-0001".equals(prefs.clientKey()));
        check("cert pinned", prefs.certPin() != null && prefs.certPin().length() == 64);
        check("MACs stored", prefs.macs().size() == 2);
        expect("name:Mock LG TV");
        check("TV name stored without [LG] prefix", "Mock LG TV".equals(prefs.name()));
        check("BLE wake registered", prefs.wakeRegistered());
        check("wake address is a locally administered unicast MAC",
                prefs.wakeAddress().matches("[0-9a-f][26ae](:[0-9a-f]{2}){5}") && prefs.wakeAddress().equals(prefs.wakeAddress()));

        // 2. Requests with callbacks + subscription updates.
        main(() -> tv.request("ssap://audio/volumeUp"));
        expect("volume:13:false");
        CompletableFuture<JSONObject> inputs = new CompletableFuture<>();
        main(() -> tv.request("ssap://tv/getExternalInputList", null, (p, e) -> inputs.complete(p)));
        check("input list", inputs.get(3, TimeUnit.SECONDS).getJSONArray("devices").length() == 3);

        // 2a. One button follows the TV's player, including changes made with the TV's own remote.
        playState(tv, "paused");
        expect("playback:PAUSED");
        check("paused: the button plays", "play".equals(playPause(tv, log)));
        expect("playback:PLAYING");
        playState(tv, "buffering");
        check("playing: the button pauses, also while buffering", "pause".equals(playPause(tv, log)));
        expect("playback:PAUSED");
        // An input reports no player: carry on from the last known state, then alternate.
        playState(tv, "");
        expect("playback:UNKNOWN");
        check("unknown playback alternates", "play".equals(playPause(tv, log)) && "pause".equals(playPause(tv, log))
                && "play".equals(playPause(tv, log)));
        check("any playing entry wins, and buffering keeps the current state",
                Tv.playback(new org.json.JSONArray("[{playState:paused},{playState:playing}]"), Tv.Playback.UNKNOWN) == Tv.Playback.PLAYING
                && Tv.playback(new org.json.JSONArray("[{playState:buffering}]"), Tv.Playback.PAUSED) == Tv.Playback.PAUSED
                && Tv.playback(new org.json.JSONArray("[{playState:loaded}]"), Tv.Playback.PLAYING) == Tv.Playback.PAUSED
                && Tv.playback(null, Tv.Playback.PLAYING) == Tv.Playback.UNKNOWN);

        // 2b. App icons come from the TV's self-signed resource server, trusted through the pin only.
        String icon = "https://" + host + ":3001/resources/0123456789abcdef/netflix.png";
        byte[] png = Tv.fetchResource(icon, host, prefs.certPin());
        check("icon fetched through the pinned certificate", png.length > 8 && (png[0] & 0xff) == 0x89 && png[1] == 'P');
        check("icon refused under another pin", refusesResource(icon, host, "00".repeat(32)));
        check("icon refused for an unpinned TV", refusesResource(icon, host, null));
        check("icon refused from another host", refusesResource("https://127.0.0.9:3001/resources/0/x.png", host, prefs.certPin()));
        check("icon refused outside /resources", refusesResource("https://" + host + ":3001/secret.png", host, prefs.certPin()));
        check("icon refused on another port", refusesResource("https://" + host + ":1990/resources/0/x.png", host, prefs.certPin()));
        check("icon refused over plain http", refusesResource("http://" + host + ":3001/resources/0/x.png", host, prefs.certPin()));
        check("missing icon is an error", refusesResource("https://" + host + ":3001/resources/0/missing.png", host, prefs.certPin()));
        CompletableFuture<JSONObject> points = new CompletableFuture<>();
        main(() -> tv.request("ssap://com.webos.applicationManager/listLaunchPoints", null, (p, e) -> points.complete(p)));
        check("launch points carry resource icons", points.get(3, TimeUnit.SECONDS).getJSONArray("launchPoints")
                .getJSONObject(0).optString("icon").startsWith("https://" + host + ":3001/resources/"));

        // 3. Pointer socket: first button queues until the socket opens, later ones go direct.
        main(() -> { tv.button("UP"); tv.button("ENTER"); });
        Thread.sleep(1500);
        main(() -> tv.button("BACK"));
        main(() -> { tv.move(40, -25); tv.click(); tv.scroll(0, 12); });
        Thread.sleep(800);
        String mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) logStart);
        for (String f : new String[] {"type:button\\nname:UP", "type:button\\nname:ENTER", "type:button\\nname:BACK",
                "type:click", "type:scroll\\ndx:0\\ndy:12"}) {
            check("pointer frame " + f.replace("\\n", " "), mock.contains(f));
        }
        check("movement arrives in full before the click", moved(mock.substring(0, mock.indexOf("type:click")), "dx") == 40
                && moved(mock.substring(0, mock.indexOf("type:click")), "dy") == -25);
        check("registerDevice sent {type:ThinQ, address}", mock.contains("asc/registerDevice")
                && mock.contains("\"address\": \"" + prefs.wakeAddress() + "\"") && mock.contains("\"type\": \"ThinQ\""));

        // Power-state messages recorded from a webOS 24 TV during turnOff.
        check("power off detected early", Tv.isPoweringOff("Active", "Request Power Off")
                && Tv.isPoweringOff("Active", "Request Power Off Logo") && Tv.isPoweringOff("Suspend", "")
                && !Tv.isPoweringOff("Active", "") && !Tv.isPoweringOff("Screen Off", ""));
        // Recorded from a webOS 26 TV: in use, in its screen saver, and during turnOff.
        check("in use or showing the screen saver counts as on", Tv.isOn("Active", "") && Tv.isOn("Screen Saver", "")
                && Tv.isOn("Active", "Screen Saver Ready") && Tv.isOn("Screen Off", ""));
        check("standby, shutting down and unknown states don't", !Tv.isOn("Active", "Request Power Off")
                && !Tv.isOn("Screen Saver", "Request Power Off Logo") && !Tv.isOn("Suspend", "")
                && !Tv.isOn("Active Standby", "") && !Tv.isOn("Active", "Prepare Something") && !Tv.isOn("", ""));

        // 4. Power off closes the socket.
        main(tv::powerOff);
        expect("state:DISCONNECTED:TV is off");

        // 5. Reconnect with stored key: no prompt this time. The TV confirms at once that it is on.
        main(tv::connect);
        expect("state:CONNECTING");
        expect("state:READY");
        expect("awake");

        // 5a. A TV that never offers a pointer socket doesn't strand presses: the request is
        // abandoned, its queued press dropped, and the next press asks again.
        CompletableFuture<JSONObject> ignore = new CompletableFuture<>();
        main(() -> tv.request("ssap://mock/pointerSocket", new JSONObject().put("mode", "ignore"), (p, e) -> ignore.complete(p)));
        ignore.get(3, TimeUnit.SECONDS);
        long mark = java.nio.file.Files.size(log);
        main(() -> tv.button("EXIT"));
        Thread.sleep(Tv.POINTER_REQUEST_MS + 500);
        CompletableFuture<JSONObject> answer = new CompletableFuture<>();
        main(() -> tv.request("ssap://mock/pointerSocket", new JSONObject().put("mode", "answer"), (p, e) -> answer.complete(p)));
        answer.get(3, TimeUnit.SECONDS);
        main(() -> tv.button("HOME"));
        Thread.sleep(1500);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("press after an unanswered pointer request goes through", mock.contains("type:button\\nname:HOME"));
        check("press queued for the unanswered request is dropped", !mock.contains("type:button\\nname:EXIT"));

        // Returning to the app checks the existing session instead of registering again.
        mark = java.nio.file.Files.size(log);
        main(tv::checkConnection);
        CompletableFuture<JSONObject> resumed = new CompletableFuture<>();
        main(() -> tv.request("ssap://audio/getVolume", null, (p, e) -> resumed.complete(p)));
        check("existing connection works after resume", resumed.get(3, TimeUnit.SECONDS) != null);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("resume does not register again", !mock.contains("register"));

        // Leaving the app gives the TV's cursor back to other remotes but keeps the control session.
        mark = java.nio.file.Files.size(log);
        main(tv::closePointer);
        Thread.sleep(500);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("releasing the pointer closes its socket", mock.contains("\"close\""));
        check("releasing the pointer keeps the TV connected", tv.isReady()
                && events.stream().noneMatch(e -> e.startsWith("state:")));
        main(() -> tv.button("INFO"));
        Thread.sleep(1500);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("the next press opens a new pointer socket", mock.contains("netinput.pointer.sock")
                && mock.contains("type:button\\nname:INFO") && !mock.contains("register"));

        // Opening the app connects the pointer before the first touch, which then must not wait for it.
        main(tv::closePointer);
        Thread.sleep(500);
        mark = java.nio.file.Files.size(log);
        main(() -> { tv.preparePointer(); tv.preparePointer(); });
        Thread.sleep(1500);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("preparing the pointer opens one socket and sends nothing",
                mock.split("getPointerInputSocket", -1).length == 2
                && mock.contains("netinput.pointer.sock") && !mock.contains("type:"));
        mark = java.nio.file.Files.size(log);
        main(() -> tv.button("INFO"));
        Thread.sleep(500);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("the first press uses the prepared socket", mock.contains("type:button\\nname:INFO")
                && !mock.contains("getPointerInputSocket"));

        // Two phones with the app on screen: the other one has the cursor until a finger lands here.
        Tv other = new Tv(prefs, new Tv.Listener() {
            public void onState(Tv.State s, String d) { }
            public void onVolume(int v, boolean m) { }
            public void onName(String n) { }
            public void onPlayback() { }
            public void onAwake() { }
        });
        main(other::connect);
        Thread.sleep(1000);
        main(other::preparePointer);
        Thread.sleep(Tv.POINTER_CLAIM_MS);
        check("the newest remote has the cursor", moveLog(tv, log).contains("\"owner\": false")
                && moveLog(other, log).contains("\"owner\": true"));
        mark = java.nio.file.Files.size(log);
        main(() -> { tv.claimPointer(); tv.claimPointer(); });
        Thread.sleep(700);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("a touch takes the cursor back", moveLog(tv, log).contains("\"owner\": true"));
        check("taking it opens one socket, then closes the old one", mock.split("\"cursor\"", -1).length == 2
                && mock.indexOf("\"cursor\"") < mock.indexOf("\"close\"") && !mock.contains("register"));
        main(other::claimPointer);
        Thread.sleep(700);
        check("the other remote can take it again", moveLog(other, log).contains("\"owner\": true")
                && moveLog(tv, log).contains("\"owner\": false"));
        main(other::disconnect);
        Thread.sleep(Tv.POINTER_CLAIM_MS);
        mark = java.nio.file.Files.size(log);
        main(tv::claimPointer);
        Thread.sleep(700);
        main(tv::claimPointer);
        Thread.sleep(300);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("a lone remote's touch doesn't centre the cursor, and the next one keeps the socket",
                mock.contains("\"centred\": false") && mock.split("\"cursor\"", -1).length == 2);

        // On webOS 24 every remote's socket moves the cursor, so touches there keep the one they have.
        release(tv, "9.1.1");

        // The OS or peer can still close a retained connection. Fail pending work and reconnect
        // with the saved pairing, rather than pretending commands reached the old socket.
        CompletableFuture<String> closed = new CompletableFuture<>();
        main(() -> tv.request("ssap://mock/disconnect", null, (p, e) -> closed.complete(e)));
        check("peer closure fails the pending request", "Disconnected".equals(closed.get(3, TimeUnit.SECONDS)));
        expect("state:DISCONNECTED:Connection closed by TV");
        main(tv::checkConnection); // Must not resurrect a closed socket.
        main(tv::connect);
        expect("state:CONNECTING");
        expect("state:READY");
        CompletableFuture<JSONObject> recovered = new CompletableFuture<>();
        main(() -> tv.request("ssap://audio/getVolume", null, (p, e) -> recovered.complete(p)));
        check("commands work after reconnecting the retained session", recovered.get(3, TimeUnit.SECONDS) != null);
        mark = java.nio.file.Files.size(log);
        main(tv::claimPointer);
        Thread.sleep(Tv.POINTER_CLAIM_MS + 700);
        main(tv::claimPointer);
        Thread.sleep(500);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("on webOS 24 a touch opens a missing socket but doesn't replace one",
                mock.split("\"cursor\"", -1).length == 2);
        release(tv, "11.2.0");

        // 5b. A pointer socket that opens late doesn't deliver a press made seconds earlier.
        main(tv::disconnect);
        expect("state:DISCONNECTED");
        main(tv::connect);
        expect("state:READY");
        CompletableFuture<JSONObject> slow = new CompletableFuture<>();
        main(() -> tv.request("ssap://mock/pointerSocket", new JSONObject().put("mode", 3), (p, e) -> slow.complete(p)));
        slow.get(3, TimeUnit.SECONDS);
        mark = java.nio.file.Files.size(log);
        main(() -> tv.button("RED"));
        Thread.sleep(4500);
        main(() -> tv.button("GREEN"));
        Thread.sleep(800);
        mock = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        check("press after a late pointer socket goes through", mock.contains("type:button\\nname:GREEN"));
        check("stale press is not replayed when the socket opens late", !mock.contains("type:button\\nname:RED"));
        CompletableFuture<JSONObject> reset = new CompletableFuture<>();
        main(() -> tv.request("ssap://mock/pointerSocket", new JSONObject().put("mode", "answer"), (p, e) -> reset.complete(p)));
        reset.get(3, TimeUnit.SECONDS);
        answerSsdp(tv, false);
        main(tv::disconnect);
        expect("state:DISCONNECTED");

        // Identity probes authenticate a candidate without sending any SSAP credentials.
        long beforeProbe = java.nio.file.Files.size(log);
        check("identity probe accepts saved pin", Tv.matchesPin(host, prefs.certPin(), 1500));
        check("identity probe rejects a different TV", !Tv.matchesPin(host, "00".repeat(32), 1500));
        check("identity probe requires a saved pin", !Tv.matchesPin(host, null, 1500));
        Thread.sleep(200);
        String probes = new String(java.nio.file.Files.readAllBytes(log)).substring((int) beforeProbe);
        check("identity probes send no client key", !probes.contains("client-key") && !probes.contains("register"));

        check("hello names the TV", "mock-tv".equals(Tv.helloUuid(host, prefs.certPin(), 1500)));
        check("hello refuses another certificate", Tv.helloUuid(host, "00".repeat(32), 1500) == null);
        check("cached IP resolves by its identity alone", host.equals(Net.findPaired(new Context(),
                host, prefs.certPin(), "uuid:mock-tv", null, "Mock LG TV", 1500)));
        String cached = new String(java.nio.file.Files.readAllBytes(log)).substring((int) beforeProbe);
        check("cached IP needs no search and no client key", !cached.contains("\"ssdp\"")
                && !cached.contains("client-key") && !cached.contains("register"));

        check("cached address with another identity is rejected, even unseen by the search", Net.findPaired(new Context(),
                host, prefs.certPin(), "uuid:another-tv", null, "Mock LG TV", 1500) == null);

        main(tv::connect);
        expect("state:READY");
        answerSsdp(tv, true);
        main(tv::disconnect);
        expect("state:DISCONNECTED");

        // Two real TV endpoints can share LG's factory certificate. A stale address must not
        // win just because its TLS handshake succeeds. Both aliases below serve the same pin.
        java.util.Map<String, Net.Found> candidates = new java.util.LinkedHashMap<>();
        candidates.put("localhost", new Net.Found("Other TV", "00:11:22:33:44:55", "uuid:other"));
        candidates.put(host, new Net.Found("Mock LG TV", "aa:bb:cc:dd:ee:ff", "uuid:ours"));
        check("shared certificate: migrate by unique saved TV name", host.equals(Net.findPaired(
                "localhost", prefs.certPin(), null, null, "Mock LG TV", 1500, candidates)));
        check("shared certificate: stable UUID survives a changed TV name", host.equals(Net.findPaired(
                "localhost", prefs.certPin(), "uuid:ours", null, "Old name", 1500, candidates)));
        check("older installs recover by Bluetooth identity", host.equals(Net.findPaired(
                "localhost", prefs.certPin(), null, "AA:BB:CC:DD:EE:FF", "Old name", 1500, candidates)));
        check("identity match still requires saved certificate", Net.findPaired(
                "localhost", "00".repeat(32), "uuid:ours", null, "Mock LG TV", 1500, candidates) == null);
        check("do not fall back to another TV with the same certificate", Net.findPaired(
                "localhost", prefs.certPin(), "uuid:missing", null, "Other TV", 1500, candidates) == null);
        candidates.put("localhost", new Net.Found("Mock LG TV", null, "uuid:other"));
        check("ambiguous names do not move credentials", Net.findPaired(
                "localhost", prefs.certPin(), null, null, "Mock LG TV", 1500, candidates) == null);

        // 6. Wrong pinned certificate must be refused.
        prefs.setCertPin("00".repeat(32));
        main(tv::connect);
        expect("state:CONNECTING");
        String ev = events.poll(5, TimeUnit.SECONDS);
        check("pin mismatch refused (" + ev + ")", ev != null && ev.startsWith("state:DISCONNECTED") && ev.contains("certificate"));

        // 7. The reconnect probe sees the mock's TLS port and a closed one.
        check("probe finds a listening TV", Net.reachable(host, Tv.SECURE_PORT, 1500));
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void main(Runnable r) { new android.os.Handler(null).post(r); }

    static void playState(Tv tv, String state) throws Exception {
        CompletableFuture<JSONObject> done = new CompletableFuture<>();
        main(() -> tv.request("ssap://mock/playState", new JSONObject().put("playState", state), (p, e) -> done.complete(p)));
        done.get(3, TimeUnit.SECONDS);
        Thread.sleep(200);
    }

    /** Presses play/pause and returns the command that reached the TV. */
    static String playPause(Tv tv, java.nio.file.Path log) throws Exception {
        long mark = java.nio.file.Files.size(log);
        CompletableFuture<JSONObject> done = new CompletableFuture<>();
        main(() -> tv.playPause((p, e) -> done.complete(p)));
        done.get(3, TimeUnit.SECONDS);
        Thread.sleep(200);
        String sent = new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
        return sent.contains("media.controls/pause") ? "pause" : sent.contains("media.controls/play") ? "play" : "nothing";
    }

    /** Moves the pointer one unit and returns what the TV logged. */
    static String moveLog(Tv tv, java.nio.file.Path log) throws Exception {
        long mark = java.nio.file.Files.size(log);
        main(() -> tv.move(1, 0));
        Thread.sleep(200);
        return new String(java.nio.file.Files.readAllBytes(log)).substring((int) mark);
    }

    /** Sets the webOS release version the mock reports from the next connection on. */
    static void release(Tv tv, String version) throws Exception {
        CompletableFuture<JSONObject> done = new CompletableFuture<>();
        main(() -> tv.request("ssap://mock/release", new JSONObject().put("version", version), (p, e) -> done.complete(p)));
        done.get(3, TimeUnit.SECONDS);
    }

    static void answerSsdp(Tv tv, boolean answer) throws Exception {
        CompletableFuture<JSONObject> done = new CompletableFuture<>();
        main(() -> tv.request("ssap://mock/ssdp", new JSONObject().put("answer", answer), (p, e) -> done.complete(p)));
        done.get(3, TimeUnit.SECONDS);
    }

    /** Total of one axis over all pointer moves in the mock's log. */
    static int moved(String mock, String axis) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("type:move[^\"]*" + axis + ":(-?\\d+)").matcher(mock);
        int sum = 0;
        while (m.find()) sum += Integer.parseInt(m.group(1));
        return sum;
    }

    static boolean refusesResource(String url, String host, String pin) {
        try { Tv.fetchResource(url, host, pin); return false; } catch (java.io.IOException e) { return true; }
    }

    static void expect(String want) throws InterruptedException {
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end) {
            String ev = events.poll(end - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            if (ev == null) break;
            if (ev.equals(want)) { System.out.println("ok   " + want); return; }
            System.out.println("     (saw " + ev + ")");
        }
        check("event " + want, false);
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) failures++;
    }
}
