package app.spicetify.extension.spotify.extensions;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Switch;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * AdBlockee through the real bridge and a fake router whose ads services answer on the spot. The
 * services are the port's own requests and answers, so the tests say what Spotify was asked and
 * what the port makes of each kind of answer.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class AdBlockeeTest {
    private static final String SETTINGS_CALLS = "sp://esperanto/" + AdProto.SETTINGS + "/";
    private static final String STATE_CALLS = "sp://esperanto/" + AdProto.STATE + "/";
    private static final String STATE_STREAM =
            "sp://esperanto/" + Esperanto.CONTEXT_PLAYER + "/GetState";

    private final Context context = RuntimeEnvironment.getApplication();
    private final Ads ads = new Ads();
    private final Router router = new Router(ads);
    /** Probe listeners added by {@link #listen()}, removed again in {@link #tearDown()}: a listener left behind keeps the state stream open for every later test in this JVM. */
    private final List<PlayerBridge.StateListener> probes = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        Extensions.setAppContext(context);
        PlayerBridge.attach(router);
        Extensions.preferences(context).edit()
                .putBoolean(AdBlockee.ID, false)
                .putBoolean(AdBlockee.SKIP_ACTIVE, true)
                .commit();
        assertTrue("a check or restore from the last test is still running", await(AdBlockeeTest::idle));
        // The status outlives a test, so no test may pass on the line the last one left.
        Extensions.status(AdBlockee.ID, "not run");
    }

    @After
    public void tearDown() throws Exception {
        Extensions.setOn(context, AdBlockee.ID, false);
        assertTrue("turning AdBlockee off didn't finish its restore", await(AdBlockeeTest::idle));
        for (PlayerBridge.StateListener probe : probes) PlayerBridge.removeStateListener(probe);
        probes.clear();
    }

    // ---- The Marketplace key ----

    @Test
    public void portsLennonAmossDesktopExtensionMatchedInAnyCase() {
        assertEquals(AdBlockee.ID, Extensions.port("LennonAmos/AdBlockee-Spicetify/adblockee.js"));
        assertEquals(AdBlockee.ID, Extensions.port("lennonamos/adblockee-spicetify/ADBLOCKEE.JS"));
        assertNull(Extensions.port("LennonAmos/AdBlockee-Spicetify/other.js"));
        assertTrue(Extensions.hostsPort("LennonAmos/AdBlockee-Spicetify"));
        assertFalse(Extensions.hostsPort("LennonAmos/AdBlockee"));
        assertEquals("AdBlockee", Extensions.title(AdBlockee.ID));
        assertFalse("it's a port of a desktop extension", Extensions.androidOnly().contains(AdBlockee.ID));
    }

    // ---- Turning it on and off ----

    @Test
    public void turningItOnTurnsTheSchedulerOffAndBlocksEveryMusicSlot() throws Exception {
        ads.addAll();

        Extensions.setOn(context, AdBlockee.ID, true);
        awaitStatus("10 ad slots blocked, scheduler off");

        assertEquals("the ad scheduler's gate", "false", ads.gate);
        for (String id : AdProto.MUSIC_SLOTS) {
            AdProto.Slot slot = ads.slots.get(id);
            assertFalse(id + " disabled", slot.enabled);
            assertEquals(id + " stream interval zeroed", 0L, slot.streamTimeInterval);
            assertEquals(id + " display interval zeroed", 0L, slot.displayTimeInterval);
            assertEquals(id + " ad server pointed at the refusing local port", AdProto.SLOT_ENDPOINT, ads.endpoints.get(id));
        }
        assertEquals("the gate is written once", 1, ads.count(AdProto.PUT_STATE));
        assertEquals("and read back afterwards", 2, ads.count(AdProto.GET_STATE));
        assertEquals(10, ads.count("updateAdServerEndpoint"));
        assertEquals(10, ads.count("updateStreamTimeInterval"));
        assertEquals(10, ads.count("updateDisplayTimeInterval"));
        assertEquals(10, ads.count("updateSlotEnabled"));
        assertEquals("one read before blocking and one to verify, per slot", 20, ads.count("getSlotSettings"));
        assertEquals("one state stream for the skip listener", 1, router.stateStreams.size());
    }

    @Test
    public void turningItOffPutsTheSlotSettingsAndTheGateBackAsTheyWere() throws Exception {
        ads.addAll();
        Extensions.setOn(context, AdBlockee.ID, true);
        awaitStatus("10 ad slots blocked, scheduler off");

        Extensions.setOn(context, AdBlockee.ID, false);
        awaitThat("the restore finished", AdBlockeeTest::idle);

        assertEquals("the gate is on again", "true", ads.gate);
        for (String id : AdProto.MUSIC_SLOTS) {
            AdProto.Slot slot = ads.slots.get(id);
            assertTrue(id + " enabled again", slot.enabled);
            assertEquals(id + " stream interval back", 30_000L, slot.streamTimeInterval);
            assertEquals(id + " display interval back", 5_000L, slot.displayTimeInterval);
            assertEquals("the endpoint isn't put back, as on desktop", AdProto.SLOT_ENDPOINT, ads.endpoints.get(id));
        }
        assertEquals("one write to turn the gate off, one to put it back", 2, ads.count(AdProto.PUT_STATE));
        assertEquals("ten slots blocked, ten enabled again", 20, ads.count("updateSlotEnabled"));
        assertEquals(20, ads.count("updateStreamTimeInterval"));
        assertEquals(20, ads.count("updateDisplayTimeInterval"));
        assertEquals("the endpoint was only ever pointed", 10, ads.count("updateAdServerEndpoint"));
        assertTrue("the state stream is released when the listener goes", router.stateStreams.isEmpty());
    }

    @Test
    public void aSlotSpotifyRefusesLeavesTheOtherSlotsBlocked() throws Exception {
        ads.addAll();
        ads.refuse.add("preroll");

        Extensions.setOn(context, AdBlockee.ID, true);
        awaitStatus("9 ad slots blocked, scheduler off");

        assertTrue("the refused slot is as Spotify left it", ads.slots.get("preroll").enabled);
        assertNull("and no endpoint was set for it", ads.endpoints.get("preroll"));
        assertEquals(9, ads.count("updateSlotEnabled"));
        assertFalse(ads.slots.get("stream").enabled);
        assertFalse(ads.slots.get("music-see-all").enabled);
    }

    @Test
    public void aSlotSpotifyDoesNotFullyDisableIsCountedButNotCalledConfirmedOff() throws Exception {
        ads.addAll();
        ads.unretainedEnabled.add("leaderboard");

        Extensions.setOn(context, AdBlockee.ID, true);

        awaitStatus("10 ad slots blocked (9 confirmed off), scheduler off");
    }

    // ---- When Spotify's ads services don't answer as hoped ----

    @Test
    public void aSettingsServiceThatDoesNotAnswerSaysSoOnceInsteadOfAskingTenTimes() throws Exception {
        ads.addAll();
        ads.failMethods.add("getSlotSettings");

        Extensions.setOn(context, AdBlockee.ID, true);

        awaitStatus("Spotify's ad settings didn't answer; trying again");
        assertEquals("the scheduler's gate was still turned off first", "false", ads.gate);
        assertTrue("no slot was changed", ads.slots.get("stream").enabled);
        assertEquals("it stops at the first unanswered read", 1, ads.count("getSlotSettings"));
    }

    @Test
    public void aStateServiceThatDoesNotAnswerStillLetsTheSlotsBeBlocked() throws Exception {
        ads.addAll();
        ads.failMethods.add(AdProto.GET_STATE);

        Extensions.setOn(context, AdBlockee.ID, true);

        awaitStatus("10 ad slots blocked");
        assertFalse(ads.slots.get("stream").enabled);
        assertEquals("no gate write", 0, ads.count(AdProto.PUT_STATE));
    }

    @Test
    public void aGateSpotifyKeepsOnIsNotCalledSuppressed() throws Exception {
        ads.addAll();
        ads.gateKeepsTrue = true;

        Extensions.setOn(context, AdBlockee.ID, true);

        awaitStatus("10 ad slots blocked");
        assertEquals("true", ads.gate);
    }

    // ---- An ad that still reaches the player ----

    @Test
    public void anAdThatStillPlaysIsSkippedOnce() throws Exception {
        ads.addAll();
        Extensions.setOn(context, AdBlockee.ID, true);
        awaitStatus("10 ad slots blocked, scheduler off");
        BlockingQueue<Esperanto.PlayerState> heard = listen();

        byte[] ad = playerState("spotify:ad:1", "ad-uid-1", true);
        router.pushState(ad);
        assertNotNull("the state reached the listeners within " + PlayerBridgeTest.CEILING_SECONDS + " s",
                heard.poll(PlayerBridgeTest.CEILING_SECONDS, TimeUnit.SECONDS));
        awaitStatus("10 ad slots blocked, scheduler off; 1 ad skipped");
        assertEquals("SkipNext sent for the ad", 1, ads.skipCalls.get());

        // The same ad again while it is still the current state: no second SkipNext.
        router.pushState(ad);
        assertNotNull(heard.poll(PlayerBridgeTest.CEILING_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, ads.skipCalls.get());

        // A different ad is skipped too.
        router.pushState(playerState("spotify:ad:2", "ad-uid-2", true));
        assertNotNull(heard.poll(PlayerBridgeTest.CEILING_SECONDS, TimeUnit.SECONDS));
        awaitStatus("10 ad slots blocked, scheduler off; 2 ads skipped");
        assertEquals(2, ads.skipCalls.get());
    }

    @Test
    public void aSongIsNeverSkippedByAdBlockee() throws Exception {
        ads.addAll();
        Extensions.setOn(context, AdBlockee.ID, true);
        awaitStatus("10 ad slots blocked, scheduler off");
        BlockingQueue<Esperanto.PlayerState> heard = listen();

        router.pushState(playerState("spotify:track:x", "trk-uid-1", false));
        assertNotNull(heard.poll(PlayerBridgeTest.CEILING_SECONDS, TimeUnit.SECONDS));

        assertEquals(0, ads.skipCalls.get());
        assertEquals("10 ad slots blocked, scheduler off", Extensions.latestStatus(AdBlockee.ID));
    }

    @Test
    public void aRefusedSkipIsReportedAndNotTriedAgain() throws Exception {
        ads.addAll();
        ads.skipError = Esperanto.FORBIDDEN;
        Extensions.setOn(context, AdBlockee.ID, true);
        awaitStatus("10 ad slots blocked, scheduler off");
        BlockingQueue<Esperanto.PlayerState> heard = listen();

        byte[] ad = playerState("spotify:ad:forbidden", "ad-uid-forbidden", true);
        router.pushState(ad);
        assertNotNull(heard.poll(PlayerBridgeTest.CEILING_SECONDS, TimeUnit.SECONDS));
        awaitStatus("10 ad slots blocked, scheduler off; Spotify refused to skip an ad");

        router.pushState(ad);
        assertNotNull(heard.poll(PlayerBridgeTest.CEILING_SECONDS, TimeUnit.SECONDS));
        assertEquals("no retry for the same ad", 1, ads.skipCalls.get());

        // Once the ad is over the note goes away.
        router.pushState(playerState("spotify:track:next", "trk-uid-next", false));
        assertNotNull(heard.poll(PlayerBridgeTest.CEILING_SECONDS, TimeUnit.SECONDS));
        awaitStatus("10 ad slots blocked, scheduler off");
    }

    @Test
    public void withSkippingTurnedOffAnAdIsLeftAloneButTheSlotsAreStillBlocked() throws Exception {
        ads.addAll();
        Extensions.preferences(context).edit().putBoolean(AdBlockee.SKIP_ACTIVE, false).commit();

        Extensions.setOn(context, AdBlockee.ID, true);
        awaitStatus("10 ad slots blocked, scheduler off");
        assertTrue("no state listener, so no state stream", router.stateStreams.isEmpty());

        BlockingQueue<Esperanto.PlayerState> heard = listen(); // the probe opens the stream
        router.pushState(playerState("spotify:ad:1", "ad-uid-1", true));
        assertNotNull(heard.poll(PlayerBridgeTest.CEILING_SECONDS, TimeUnit.SECONDS));

        assertEquals(0, ads.skipCalls.get());
    }

    // ---- Settings ----

    @Test
    public void itsOneSettingIsTheSkipToggle() {
        LinearLayout rows = new LinearLayout(context);
        LinearLayout whileOn = new LinearLayout(context);

        new AdBlockee().settingsRows(rows, whileOn);

        assertEquals("nothing shown while the port is off", 0, rows.getChildCount());
        assertEquals("one row while it's on", 1, whileOn.getChildCount());
        Switch toggle = findSwitch(whileOn);
        assertNotNull("the row has a switch", toggle);
        assertTrue("skipping ads is on by default", toggle.isChecked());

        toggle.setChecked(false);
        assertFalse(Extensions.preferences(context).getBoolean(AdBlockee.SKIP_ACTIVE, true));
        toggle.setChecked(true);
        assertTrue(Extensions.preferences(context).getBoolean(AdBlockee.SKIP_ACTIVE, true));
    }

    // ---- Helpers ----

    private void awaitStatus(String status) throws InterruptedException {
        awaitThat("status \"" + status + "\" (was \"" + Extensions.latestStatus(AdBlockee.ID) + "\")",
                () -> status.equals(Extensions.latestStatus(AdBlockee.ID)));
    }

    private static boolean await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PlayerBridgeTest.CEILING_SECONDS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(5);
        }
        return condition.getAsBoolean();
    }

    private static void awaitThat(String what, BooleanSupplier condition) throws InterruptedException {
        assertTrue(what + " within " + PlayerBridgeTest.CEILING_SECONDS + " s", await(condition));
    }

    /** No check is in flight, no restore is in flight, and the slot originals are put away or never kept. */
    private static boolean idle() {
        try {
            synchronized (AdBlockee.class) {
                return !BUSY.getBoolean(null) && !RESTORING.getBoolean(null) && ((Map<?, ?>) ORIGINALS.get(null)).isEmpty();
            }
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    private static final Field BUSY = field("busy");
    private static final Field RESTORING = field("restoring");
    private static final Field ORIGINALS = field("ORIGINALS");

    private static Field field(String name) {
        try {
            Field field = AdBlockee.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Adds a probe listener, whose state stream the test then pushes states into. */
    private BlockingQueue<Esperanto.PlayerState> listen() {
        BlockingQueue<Esperanto.PlayerState> heard = new LinkedBlockingQueue<>();
        PlayerBridge.StateListener probe = heard::add;
        probes.add(probe);
        PlayerBridge.addStateListener(probe);
        return heard;
    }

    private static Switch findSwitch(View view) {
        if (view instanceof Switch) return (Switch) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                Switch found = findSwitch(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    /** A {@code ContextPlayerState} of {@code trackUri} as row {@code trackUid}, marked as an ad when {@code advertisement}. */
    private static byte[] playerState(String trackUri, String trackUid, boolean advertisement) {
        Wire.Writer contextTrack = new Wire.Writer();
        contextTrack.string(1, trackUri);
        contextTrack.string(2, trackUid);
        Wire.Writer metadata = new Wire.Writer();
        metadata.string(1, "is_advertisement");
        metadata.string(2, advertisement ? "true" : "false");
        contextTrack.message(3, metadata);
        Wire.Writer providedTrack = new Wire.Writer();
        providedTrack.message(1, contextTrack);
        Wire.Writer state = new Wire.Writer();
        state.message(7, providedTrack);
        return state.toByteArray();
    }

    /**
     * The bridge's router: a SUB opens the state stream the test pushes states into; a POST is one of
     * AdBlockee's ads calls, answered from {@link Ads} before resolve returns, as an in-process
     * service would.
     */
    private static final class Router implements CosmosRouter {
        private final Ads ads;
        final List<Callback> stateStreams = new CopyOnWriteArrayList<>();

        Router(Ads ads) {
            this.ads = ads;
        }

        @Override
        public Cancel resolve(String action, String uri, byte[] body, Callback callback) {
            if ("SUB".equals(action)) {
                if (!STATE_STREAM.equals(uri)) throw new AssertionError("unexpected state stream " + uri);
                stateStreams.add(callback);
                return () -> stateStreams.remove(callback);
            }
            String method;
            Ads.Reply reply;
            if (uri.startsWith(SETTINGS_CALLS)) {
                method = uri.substring(SETTINGS_CALLS.length());
                reply = ads.settings(method, body);
            } else if (uri.startsWith(STATE_CALLS)) {
                method = uri.substring(STATE_CALLS.length());
                reply = ads.state(method, body);
            } else if (uri.endsWith("/" + Esperanto.CONTEXT_PLAYER + "/SkipNext")) {
                method = "SkipNext";
                reply = ads.skip();
            } else {
                throw new AssertionError("unexpected request " + action + " " + uri);
            }
            callback.onResponse(reply.status, reply.body);
            return () -> {};
        }

        @Override
        public boolean destroyed() {
            return false;
        }

        void pushState(byte[] state) {
            assertFalse("no state stream is open", stateStreams.isEmpty());
            for (Callback stream : stateStreams) stream.onResponse(200, state);
        }
    }

    /** A stand-in for Spotify's ads services, with switches for the ways they can refuse or forget a change. */
    private static final class Ads {
        static final class Reply {
            final int status;
            final byte[] body;

            Reply(int status, byte[] body) {
                this.status = status;
                this.body = body;
            }

            static Reply ok(byte[] body) {
                return new Reply(200, body);
            }

            static Reply failure(int status) {
                return new Reply(status, new byte[0]);
            }
        }

        // Set up by the test before the port is switched on; read on the bridge thread afterwards.
        final Map<String, AdProto.Slot> slots = Collections.synchronizedMap(new LinkedHashMap<>());
        final Set<String> refuse = ConcurrentHashMap.newKeySet();
        final Set<String> failMethods = ConcurrentHashMap.newKeySet();
        final Set<String> unretainedEnabled = ConcurrentHashMap.newKeySet();
        volatile String gate = "true";
        volatile boolean gateKeepsTrue;
        volatile int skipError;

        // Written by the fake on the bridge thread; read by the test after the status says so.
        final Map<String, String> endpoints = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
        final AtomicInteger skipCalls = new AtomicInteger();

        static AdProto.Slot slot(String id, boolean enabled, long stream, long display) {
            AdProto.Slot slot = new AdProto.Slot();
            slot.id = id;
            slot.enabled = enabled;
            slot.hasStreamTimeInterval = true;
            slot.streamTimeInterval = stream;
            slot.hasDisplayTimeInterval = true;
            slot.displayTimeInterval = display;
            return slot;
        }

        void addAll() {
            for (String id : AdProto.MUSIC_SLOTS) slots.put(id, slot(id, true, 30_000, 5_000));
        }

        int count(String method) {
            AtomicInteger n = calls.get(method);
            return n == null ? 0 : n.get();
        }

        Reply settings(String method, byte[] body) {
            calls.computeIfAbsent(method, ignored -> new AtomicInteger()).incrementAndGet();
            if (failMethods.contains(method)) return Reply.failure(404);
            try {
                switch (method) {
                    case "getSlotSettings": {
                        AdProto.Slot slot = slots.get(slotId(body));
                        if (slot == null) return Reply.ok(new byte[0]);
                        Wire.Writer settings = new Wire.Writer();
                        settings.string(1, slot.id);
                        settings.bool(2, slot.enabled);
                        if (slot.hasDisplayTimeInterval) settings.varint(3, slot.displayTimeInterval);
                        if (slot.hasStreamTimeInterval) settings.varint(5, slot.streamTimeInterval);
                        Wire.Writer response = new Wire.Writer();
                        response.bytes(1, settings.toByteArray());
                        return Reply.ok(response.toByteArray());
                    }
                    case "updateAdServerEndpoint": {
                        Wire.Reader reader = new Wire.Reader(body);
                        String slot = null;
                        String url = null;
                        while (reader.next()) {
                            if (reader.field() == 1) slot = reader.string();
                            else if (reader.field() == 2) url = reader.string();
                            else reader.skip();
                        }
                        if (slot == null || !slots.containsKey(slot) || refuse.contains(slot)) return Reply.ok(status(1));
                        endpoints.put(slot, url);
                        return Reply.ok(status(AdProto.STATUS_OK));
                    }
                    case "updateStreamTimeInterval":
                    case "updateDisplayTimeInterval":
                    case "updateSlotEnabled": {
                        Wire.Reader reader = new Wire.Reader(body);
                        String slot = null;
                        long value = 0;
                        while (reader.next()) {
                            if (reader.field() == 1) slot = reader.string();
                            else if (reader.field() == 2) value = reader.varint();
                            else reader.skip();
                        }
                        AdProto.Slot found = slot == null ? null : slots.get(slot);
                        if (found == null || refuse.contains(slot)) return Reply.ok(status(1));
                        if (method.equals("updateSlotEnabled")) {
                            // A slot in unretainedEnabled answers OK but keeps its switch, as Spotify can.
                            if (!unretainedEnabled.contains(slot)) found.enabled = value != 0;
                        } else if (method.equals("updateStreamTimeInterval")) {
                            found.hasStreamTimeInterval = true;
                            found.streamTimeInterval = value;
                        } else {
                            found.hasDisplayTimeInterval = true;
                            found.displayTimeInterval = value;
                        }
                        return Reply.ok(status(AdProto.STATUS_OK));
                    }
                    default:
                        return Reply.failure(404);
                }
            } catch (IOException e) {
                return Reply.failure(400);
            }
        }

        Reply state(String method, byte[] body) {
            calls.computeIfAbsent(method, ignored -> new AtomicInteger()).incrementAndGet();
            if (failMethods.contains(method)) return Reply.failure(404);
            try {
                if (method.equals(AdProto.GET_STATE)) {
                    Wire.Writer value = new Wire.Writer();
                    value.string(1, gate);
                    Wire.Writer entry = new Wire.Writer();
                    entry.string(1, AdProto.AD_ENABLED);
                    entry.message(2, value);
                    Wire.Writer response = new Wire.Writer();
                    response.message(1, entry);
                    return Reply.ok(response.toByteArray());
                }
                if (method.equals(AdProto.PUT_STATE)) {
                    String key = null;
                    String value = null;
                    Wire.Reader reader = new Wire.Reader(body);
                    while (reader.next()) {
                        if (reader.field() != 1) {
                            reader.skip();
                            continue;
                        }
                        Wire.Reader entry = reader.message();
                        while (entry.next()) {
                            if (entry.field() == 1) key = entry.string();
                            else if (entry.field() == 2) value = entry.string();
                            else entry.skip();
                        }
                    }
                    if (AdProto.AD_ENABLED.equals(key) && value != null && !gateKeepsTrue) gate = value;
                    return Reply.ok(new byte[0]);
                }
                return Reply.failure(404);
            } catch (IOException e) {
                return Reply.failure(400);
            }
        }

        Reply skip() {
            skipCalls.incrementAndGet();
            if (skipError == 0) return Reply.ok(new byte[0]);
            Wire.Writer error = new Wire.Writer();
            error.varint(1, skipError);
            return Reply.ok(error.toByteArray());
        }

        static byte[] status(int status) {
            Wire.Writer writer = new Wire.Writer();
            writer.varint(1, status);
            return writer.toByteArray();
        }

        static String slotId(byte[] body) throws IOException {
            Wire.Reader reader = new Wire.Reader(body);
            while (reader.next()) {
                if (reader.field() == 1) return reader.string();
                else reader.skip();
            }
            return "";
        }
    }
}
