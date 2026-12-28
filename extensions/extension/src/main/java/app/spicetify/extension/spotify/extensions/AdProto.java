package app.spicetify.extension.spotify.extensions;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The ads esperanto messages the AdBlockee port sends and reads, after AdBlockee's desktop
 * {@code src/native-prevention.js} and {@code src/slots.js}. They are the messages of the
 * {@code spotify.ads.esperanto.proto} services Settings and State, which the Cosmos router serves
 * as {@code sp://esperanto/<service>/<method>}, the same way as the player service:
 * <pre>
 * service Settings {
 *   rpc getSlotSettings (GetSlotSettingsRequest) returns (GetSlotSettingsResponse);
 *   rpc updateAdServerEndpoint (UpdateAdServerEndpointRequest) returns (UpdateSlotResponse);
 *   rpc updateDisplayTimeInterval (UpdateTimeIntervalRequest) returns (UpdateSlotResponse);
 *   rpc updateStreamTimeInterval (UpdateTimeIntervalRequest) returns (UpdateSlotResponse);
 *   rpc updateSlotEnabled (UpdateSlotEnabledRequest) returns (UpdateSlotResponse);
 * }
 * service State {
 *   rpc GetState (StateRequest) returns (StateResponse);
 *   rpc PutState (PutStateRequest) returns (PutStateResponse);
 * }
 * </pre>
 * Like {@link Esperanto}, nothing here knows whether Spotify will accept a message: the port
 * reads every answer's status and reports what Spotify answered.
 */
final class AdProto {
    static final String SETTINGS = "spotify.ads.esperanto.proto.Settings";
    static final String STATE = "spotify.ads.esperanto.proto.State";
    /** The State service's rpcs are capitalised in its proto, unlike the Settings service's: GetState and PutState. */
    static final String GET_STATE = "GetState";
    static final String PUT_STATE = "PutState";
    /** The State key of the ad scheduler's gate, "true" or "false". */
    static final String AD_ENABLED = "ad_enabled";
    /** Where AdBlockee points ad slots: port 9 on localhost refuses connections, so no request leaves the phone. */
    static final String SLOT_ENDPOINT = "http://127.0.0.1:9/adblockee";
    /** {@code UpdateSlotResponse.Status.OK}. */
    static final int STATUS_OK = 0;
    /** The music slots AdBlockee blocks, in its order. */
    static final List<String> MUSIC_SLOTS = Collections.unmodifiableList(Arrays.asList(
            "stream", "preroll", "hpto", "leaderboard", "sponsored-playlist",
            "embedded-npv", "embedded-playlist", "embedded-playlist-leavebehind", "stream-user-actions", "music-see-all"));

    private AdProto() {}

    /** One slot's settings, from {@code SlotSettings{1 id, 2 enabled, 3 display_time_interval, 5 stream_time_interval}}; 4 is the expiry interval. */
    static final class Slot {
        String id;
        boolean enabled;
        boolean hasDisplayTimeInterval;
        long displayTimeInterval;
        boolean hasStreamTimeInterval;
        long streamTimeInterval;
    }

    // ---- Settings requests ----

    /** {@code GetSlotSettingsRequest{1 slot_id}}. */
    static byte[] getSlotSettingsRequest(String slotId) {
        Wire.Writer request = new Wire.Writer();
        request.string(1, slotId);
        return request.toByteArray();
    }

    /** {@code UpdateAdServerEndpointRequest{1 slot_ids, 2 url}}. */
    static byte[] updateAdServerEndpointRequest(List<String> slotIds, String url) {
        Wire.Writer request = new Wire.Writer();
        for (String slotId : slotIds) request.string(1, slotId);
        request.string(2, url);
        return request.toByteArray();
    }

    /** {@code UpdateTimeIntervalRequest{1 slot_id, 2 time_interval}} for {@code updateStreamTimeInterval}. */
    static byte[] updateStreamTimeIntervalRequest(String slotId, long timeInterval) {
        return updateTimeIntervalRequest(slotId, timeInterval);
    }

    /** As {@link #updateStreamTimeIntervalRequest}, for {@code updateDisplayTimeInterval}. */
    static byte[] updateDisplayTimeIntervalRequest(String slotId, long timeInterval) {
        return updateTimeIntervalRequest(slotId, timeInterval);
    }

    private static byte[] updateTimeIntervalRequest(String slotId, long timeInterval) {
        Wire.Writer request = new Wire.Writer();
        request.string(1, slotId);
        request.varint(2, timeInterval);
        return request.toByteArray();
    }

    /** {@code UpdateSlotEnabledRequest{1 slot_id, 2 enabled}}; {@code enableSlot} is never sent. */
    static byte[] updateSlotEnabledRequest(String slotId, boolean enabled) {
        Wire.Writer request = new Wire.Writer();
        request.string(1, slotId);
        request.bool(2, enabled);
        return request.toByteArray();
    }

    // ---- Settings answers ----

    /**
     * {@code GetSlotSettingsResponse{1 slot_settings*}: SlotSettings}, keyed by each slot's id, in
     * answer order. A slot the answer doesn't name isn't in the map: its native slot may not have
     * been created yet.
     */
    static Map<String, Slot> parseSlotSettings(byte[] response) throws IOException {
        Map<String, Slot> slots = new LinkedHashMap<>();
        Wire.Reader reader = new Wire.Reader(response);
        while (reader.next()) {
            if (reader.field() == 1) {
                Slot slot = readSlot(reader.message());
                if (!slot.id.isEmpty()) slots.put(slot.id, slot);
            } else {
                reader.skip();
            }
        }
        return slots;
    }

    /** {@code SlotSettings}: the three intervals are proto3 {@code optional uint64}, plain varints that may be absent. */
    private static Slot readSlot(Wire.Reader reader) throws IOException {
        Slot slot = new Slot();
        while (reader.next()) {
            switch (reader.field()) {
                case 1:
                    slot.id = reader.string();
                    break;
                case 2:
                    slot.enabled = reader.varint() != 0;
                    break;
                case 3:
                    slot.hasDisplayTimeInterval = true;
                    slot.displayTimeInterval = reader.varint();
                    break;
                case 4: // expiry_time_interval
                    reader.varint();
                    break;
                case 5:
                    slot.hasStreamTimeInterval = true;
                    slot.streamTimeInterval = reader.varint();
                    break;
                default:
                    reader.skip();
            }
        }
        return slot;
    }

    /**
     * {@code UpdateSlotResponse{1 status}}: {@link #STATUS_OK}, or Spotify's refusal: 1 for an
     * unknown slot, 2 for a bad request. An empty answer is OK, as proto3's default status is.
     */
    static int parseUpdateStatus(byte[] response) throws IOException {
        int status = STATUS_OK;
        Wire.Reader reader = new Wire.Reader(response);
        while (reader.next()) {
            if (reader.field() == 1) status = (int) reader.varint();
            else reader.skip();
        }
        return status;
    }

    // ---- State (the ad scheduler's gate) ----

    /** {@code StateRequest} with no fields. */
    static byte[] getStateRequest() {
        return new byte[0];
    }

    /** {@code PutStateRequest{1 state*{1 key, 2 value}}. */
    static byte[] putStateRequest(String key, String value) {
        Wire.Writer entry = new Wire.Writer();
        entry.string(1, key);
        entry.string(2, value);
        Wire.Writer request = new Wire.Writer();
        request.message(1, entry);
        return request.toByteArray();
    }

    /** {@code StateResponse{1 state*{1 key, 2 value{1 value, 2 changed}}}}, keyed by key. */
    static Map<String, String> parseState(byte[] response) throws IOException {
        Map<String, String> state = new LinkedHashMap<>();
        Wire.Reader reader = new Wire.Reader(response);
        while (reader.next()) {
            if (reader.field() != 1) {
                reader.skip();
                continue;
            }
            String key = null;
            String value = null;
            Wire.Reader entry = reader.message();
            while (entry.next()) {
                if (entry.field() == 1) {
                    key = entry.string();
                } else if (entry.field() == 2) {
                    value = readStateValue(entry.message());
                } else {
                    entry.skip();
                }
            }
            if (key != null) state.put(key, value);
        }
        return state;
    }

    /** {@code AdStateValue{1 value, 2 changed}}, or null when the value has no string. */
    private static String readStateValue(Wire.Reader reader) throws IOException {
        String value = null;
        while (reader.next()) {
            if (reader.field() == 1) value = reader.string();
            else reader.skip();
        }
        return value;
    }

    /** The ad scheduler's gate from a {@code GetState} answer: "true", "false", or null when the answer doesn't say. */
    static String adEnabled(byte[] response) throws IOException {
        return parseState(response).get(AD_ENABLED);
    }
}
