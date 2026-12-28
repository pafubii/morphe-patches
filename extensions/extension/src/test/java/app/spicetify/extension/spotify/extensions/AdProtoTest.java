package app.spicetify.extension.spotify.extensions;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** The ads messages' bytes, checked against the field numbers of the public ad_settings, ad_state and ad_slots protos. */
public class AdProtoTest {
    // ---- Constants ----

    @Test
    public void carriesAdBlockeesEndpointAndItsTenMusicSlots() {
        assertEquals("http://127.0.0.1:9/adblockee", AdProto.SLOT_ENDPOINT);
        assertEquals("spotify.ads.esperanto.proto.Settings", AdProto.SETTINGS);
        assertEquals("spotify.ads.esperanto.proto.State", AdProto.STATE);
        assertEquals("ad_enabled", AdProto.AD_ENABLED);
        assertEquals(0, AdProto.STATUS_OK);
        assertEquals(Arrays.asList("stream", "preroll", "hpto", "leaderboard", "sponsored-playlist",
                "embedded-npv", "embedded-playlist", "embedded-playlist-leavebehind", "stream-user-actions",
                "music-see-all"), AdProto.MUSIC_SLOTS);
    }

    // ---- Settings requests ----

    /** GetSlotSettingsRequest{1 slot_id}. */
    @Test
    public void getSlotSettingsRequestNamesTheSlot() {
        assertArrayEquals(new byte[] {0x0A, 0x06, 's', 't', 'r', 'e', 'a', 'm'},
                AdProto.getSlotSettingsRequest("stream"));
    }

    /** UpdateAdServerEndpointRequest{1 slot_ids, 2 url}: one string each, and the url once. */
    @Test
    public void updateAdServerEndpointRequestListsTheSlotsThenTheUrl() {
        Wire.Writer expected = new Wire.Writer();
        expected.string(1, "stream");
        expected.string(2, AdProto.SLOT_ENDPOINT);

        assertArrayEquals(expected.toByteArray(),
                AdProto.updateAdServerEndpointRequest(List.of("stream"), AdProto.SLOT_ENDPOINT));

        Wire.Writer two = new Wire.Writer();
        two.string(1, "stream");
        two.string(1, "preroll");
        two.string(2, AdProto.SLOT_ENDPOINT);
        assertArrayEquals("repeated slot ids stay in order", two.toByteArray(),
                AdProto.updateAdServerEndpointRequest(List.of("stream", "preroll"), AdProto.SLOT_ENDPOINT));
    }

    /** UpdateTimeIntervalRequest{1 slot_id, 2 time_interval}: both interval calls share one shape. */
    @Test
    public void updateTimeIntervalRequestsSendSlotOneAndTheIntervalInTwo() {
        byte[] zero = {0x0A, 0x06, 's', 't', 'r', 'e', 'a', 'm', 0x10, 0x00};
        assertArrayEquals(zero, AdProto.updateStreamTimeIntervalRequest("stream", 0));
        assertArrayEquals(zero, AdProto.updateDisplayTimeIntervalRequest("stream", 0));

        Wire.Writer expected = new Wire.Writer();
        expected.string(1, "stream");
        expected.varint(2, 300_000);
        assertArrayEquals(expected.toByteArray(), AdProto.updateStreamTimeIntervalRequest("stream", 300_000));
        assertArrayEquals(expected.toByteArray(), AdProto.updateDisplayTimeIntervalRequest("stream", 300_000));
    }

    /** UpdateSlotEnabledRequest{1 slot_id, 2 enabled}: field two is a varint 0 or 1, the same on the wire as a uint64. */
    @Test
    public void updateSlotEnabledRequestSendsTheSlotThenTheSwitch() {
        assertArrayEquals(new byte[] {0x0A, 0x06, 's', 't', 'r', 'e', 'a', 'm', 0x10, 0x00},
                AdProto.updateSlotEnabledRequest("stream", false));
        assertArrayEquals(new byte[] {0x0A, 0x06, 's', 't', 'r', 'e', 'a', 'm', 0x10, 0x01},
                AdProto.updateSlotEnabledRequest("stream", true));
    }

    // ---- Settings answers ----

    /** GetSlotSettingsResponse{1 slot_settings*}: SlotSettings{1 id, 2 enabled, 3 display, 4 expiry, 5 stream}. */
    @Test
    public void parseSlotSettingsReadsEachListedSlotInOrderAndLeavesOutNamelessOnes() throws Exception {
        Wire.Writer answer = new Wire.Writer();
        answer.bytes(1, slot("stream", true, 0L, null, 30_000L));
        answer.bytes(1, slot("preroll", false, 250L, 123L, 400L));
        answer.bytes(1, slot("", true, 0L, null, 0L));
        answer.bytes(1, slot("stream", false, 0L, null, 0L)); // a later entry for the same id wins

        Map<String, AdProto.Slot> slots = AdProto.parseSlotSettings(answer.toByteArray());

        assertEquals(2, slots.size());
        assertEquals(Arrays.asList("stream", "preroll"), List.copyOf(slots.keySet()));
        AdProto.Slot stream = slots.get("stream");
        assertEquals("stream", stream.id);
        assertFalse("the later entry wins", stream.enabled);
        assertTrue(stream.hasStreamTimeInterval);
        assertEquals(0L, stream.streamTimeInterval);
        AdProto.Slot preroll = slots.get("preroll");
        assertFalse(preroll.enabled);
        assertEquals("the expiry interval (field 4) is read past, not mistaken for another field", 250L, preroll.displayTimeInterval);
        assertEquals(400L, preroll.streamTimeInterval);
    }

    @Test
    public void absentIntervalsAreReportedAsAbsentWithAValueOfZero() throws Exception {
        AdProto.Slot preroll = AdProto.parseSlotSettings(only(slot("preroll", true, null, 123L, null))).get("preroll");

        assertFalse(preroll.hasDisplayTimeInterval);
        assertFalse(preroll.hasStreamTimeInterval);
        assertEquals(0L, preroll.displayTimeInterval);
        assertEquals(0L, preroll.streamTimeInterval);
    }

    @Test
    public void anEmptyAnswerListsNoSlots() throws Exception {
        assertTrue(AdProto.parseSlotSettings(new byte[0]).isEmpty());
    }

    @Test
    public void unknownFieldsInAnAnswerAreSkipped() throws Exception {
        Wire.Writer raw = new Wire.Writer();
        raw.bytes(2, new byte[] {0x0D, 1, 2, 3, 4}); // fixed32 where only field 1 is a slot
        raw.bytes(1, slot("hpto", true, null, null, 5L));

        AdProto.Slot hpto = AdProto.parseSlotSettings(raw.toByteArray()).get("hpto");

        assertTrue(hpto != null && hpto.hasStreamTimeInterval && hpto.streamTimeInterval == 5L);
    }

    /** UpdateSlotResponse{1 status}: OK is 0, INVALID_SLOT 1, BAD_REQUEST 2; an empty answer is proto3's default 0. */
    @Test
    public void parseUpdateStatusReadsTheStatus() throws Exception {
        assertEquals(AdProto.STATUS_OK, AdProto.parseUpdateStatus(new byte[0]));
        assertEquals(0, AdProto.parseUpdateStatus(new byte[] {0x08, 0x00}));
        assertEquals(1, AdProto.parseUpdateStatus(new byte[] {0x08, 0x01}));
        assertEquals(2, AdProto.parseUpdateStatus(new byte[] {0x08, 0x02}));

        Wire.Writer withUnknown = new Wire.Writer();
        withUnknown.bytes(5, new byte[] {0x08, 0x01});
        withUnknown.varint(1, 2);
        assertEquals("only the outer field 1 is the status", 2, AdProto.parseUpdateStatus(withUnknown.toByteArray()));
    }

    @Test
    public void aTruncatedSettingsAnswerIsAnErrorNotASilentEmptyList() {
        try {
            AdProto.parseSlotSettings(new byte[] {0x0A, 0x10, 0x0A, 0x06, 's'});
            fail("a truncated SlotSettings should throw");
        } catch (IOException expected) {
            // AdBlockee treats an unreadable answer like an unanswered one.
        }
    }

    // ---- State ----

    @Test
    public void getStateRequestIsEmpty() {
        assertEquals(0, AdProto.getStateRequest().length);
    }

    /** PutStateRequest{1 state*{1 key, 2 value}}. */
    @Test
    public void putStateRequestSendsOneEntryWithKeyOneAndValueTwo() throws Exception {
        byte[] request = AdProto.putStateRequest("ad_enabled", "false");
        assertArrayEquals(new byte[] {0x0A, 0x13, 0x0A, 0x0A, 'a', 'd', '_', 'e', 'n', 'a', 'b', 'l', 'e', 'd',
                0x12, 0x05, 'f', 'a', 'l', 's', 'e'}, request);

        Wire.Reader reader = new Wire.Reader(request);
        assertTrue(reader.next());
        assertEquals(1, reader.field());
        Wire.Reader entry = reader.message();
        assertTrue(entry.next());
        assertEquals(1, entry.field());
        assertEquals("ad_enabled", entry.string());
        assertTrue(entry.next());
        assertEquals(2, entry.field());
        assertEquals("false", entry.string());
        assertFalse(entry.next());
        assertFalse(reader.next());
    }

    /** StateResponse{1 state*{1 key, 2 value{1 value, 2 changed}}}. */
    @Test
    public void adEnabledReadsTheGatesValueFromStateResponse() throws Exception {
        assertEquals("true", AdProto.adEnabled(stateAnswer("true", 1_700_000_000L)));
        assertEquals("false", AdProto.adEnabled(stateAnswer("false", null)));
    }

    @Test
    public void adEnabledIsNullWhenTheAnswerDoesNotSay() throws Exception {
        assertNull("an empty StateResponse", AdProto.adEnabled(new byte[0]));

        Wire.Writer keyOnly = new Wire.Writer();
        keyOnly.string(1, AdProto.AD_ENABLED);
        Wire.Writer entryWithoutValue = new Wire.Writer();
        entryWithoutValue.message(1, keyOnly);
        assertNull("an entry with no value", AdProto.adEnabled(entryWithoutValue.toByteArray()));

        Wire.Writer entryWithEmptyValue = new Wire.Writer();
        entryWithEmptyValue.string(1, AdProto.AD_ENABLED);
        entryWithEmptyValue.message(2, new Wire.Writer());
        Wire.Writer emptyValue = new Wire.Writer();
        emptyValue.message(1, entryWithEmptyValue);
        assertNull("a value message without its string", AdProto.adEnabled(emptyValue.toByteArray()));

        Wire.Writer wrongKey = new Wire.Writer();
        wrongKey.string(1, "other");
        wrongKey.bytes(2, stringValue(AdProto.AD_ENABLED));
        Wire.Writer other = new Wire.Writer();
        other.message(1, wrongKey);
        assertNull("only the ad_enabled key counts", AdProto.adEnabled(other.toByteArray()));
    }

    @Test
    public void parseStateKeepsEveryEntryAndTheValueIsNullWhereTheAnswerHasNone() throws Exception {
        Wire.Writer answer = new Wire.Writer();
        answer.bytes(1, stateEntry("ad_enabled", stringValue("false")));
        answer.bytes(1, stateEntry("other", stringValue("x")));
        answer.bytes(1, stateEntry("blank", null));

        Map<String, String> state = AdProto.parseState(answer.toByteArray());

        assertEquals(3, state.size());
        assertEquals("false", state.get("ad_enabled"));
        assertEquals("x", state.get("other"));
        assertTrue(state.containsKey("blank"));
        assertNull(state.get("blank"));
    }

    // ---- Helpers ----

    private static byte[] slot(String id, boolean enabled, Long display, Long expiry, Long stream) {
        Wire.Writer slot = new Wire.Writer();
        slot.string(1, id);
        slot.bool(2, enabled);
        if (display != null) slot.varint(3, display);
        if (expiry != null) slot.varint(4, expiry);
        if (stream != null) slot.varint(5, stream);
        return slot.toByteArray();
    }

    private static byte[] only(byte[] settings) {
        Wire.Writer answer = new Wire.Writer();
        answer.bytes(1, settings);
        return answer.toByteArray();
    }

    private static byte[] stringValue(String value) {
        Wire.Writer writer = new Wire.Writer();
        writer.string(1, value);
        return writer.toByteArray();
    }

    private static byte[] stateEntry(String key, byte[] value) {
        Wire.Writer entry = new Wire.Writer();
        entry.string(1, key);
        if (value != null) entry.bytes(2, value);
        return entry.toByteArray();
    }

    private static byte[] stateAnswer(String gate, Long changedAt) {
        Wire.Writer value = new Wire.Writer();
        value.string(1, gate);
        if (changedAt != null) value.varint(2, changedAt);
        Wire.Writer entry = new Wire.Writer();
        entry.string(1, AdProto.AD_ENABLED);
        entry.message(2, value);
        Wire.Writer answer = new Wire.Writer();
        answer.message(1, entry);
        return answer.toByteArray();
    }
}
