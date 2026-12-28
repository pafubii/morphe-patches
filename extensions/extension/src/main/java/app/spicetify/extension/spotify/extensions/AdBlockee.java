package app.spicetify.extension.spotify.extensions;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.widget.LinearLayout;
import app.spicetify.extension.spotify.settings.SpotifyStyle;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AdBlockee, after LennonAmos's desktop extension of the same name: stops Spotify's ads as far as
 * the Android app lets an extension reach them.
 * <p>
 * The desktop extension does more than an Android extension can: it hides cards and labels in the
 * page, wraps {@code fetch} for the Recent ads leavebehinds, and reads ad slots as they arrive.
 * On Android, home and Browse brand ads, player ad cards and the Premium tab are the Brand ads,
 * Player ad cards and Premium tab patches' work. This port asks the app's own ads services, through
 * the player bridge, for what the desktop extension asks its native clients:
 * <ul>
 *   <li>it turns the ad scheduler's gate off ({@code State/PutState} {@code ad_enabled=false}) and
 *       reads it back;
 *   <li>for each of AdBlockee's music slots it points the ad server at a refusing local port,
 *       zeroes the stream and display intervals and disables the slot, then reads the slot back to
 *       say whether Spotify kept the timings and the disabled state;
 *   <li>while an ad still reaches the player (the state's {@code advertisement} flag), it skips it
 *       once with ContextPlayer's {@code SkipNext}.
 * </ul>
 * The checks run when the port is turned on and again every {@link #RECHECK_MILLIS}, because the
 * app or its server can enable slots again. As on desktop, the slot settings first seen are put
 * back when the port is turned off, and so is the scheduler's gate. What this port can't do is
 * silence an ad that Spotify refuses to skip, as desktop does by setting the player's volume:
 * there is no verified volume call for the player on Android.
 * <p>
 * Threading: switches arrive on the UI thread or the bridge thread, so the first step of each
 * posts to the bridge thread, where the calls' answers and the player states arrive too. The
 * static fields below are guarded by AdBlockee.class.
 */
final class AdBlockee extends Port {
    static final String ID = "adblockee";
    /** The desktop extension's Marketplace key: owner/repo/main, as its manifest names main. */
    static final String SOURCE = "LennonAmos/AdBlockee-Spicetify/adblockee.js";
    /** The preference that lets an ad the player still receives be skipped; on unless turned off. */
    static final String SKIP_ACTIVE = ID + ":skip_active";
    /** The wait before trying again when the ads services didn't answer, as the native slots can take a moment to exist. */
    static final long RETRY_MILLIS = 10_000;
    /** The wait before checking the scheduler and the slots again, as the native ad breaks patch re-sends its updates. */
    static final long RECHECK_MILLIS = 120_000;
    /** An ad starting within this long of a check doesn't ask for another one. */
    private static final long REAPPLY_AFTER_MILLIS = 15_000;
    private static final int REMEMBERED_ADS = 32;

    private static final PlayerBridge.StateListener LISTENER = AdBlockee::onState;

    // Guarded by AdBlockee.class.
    /** Bumped by every switch; a check from an older epoch stops at its next answer. */
    private static int epoch;
    private static boolean busy; // a check is in flight on the bridge thread
    private static boolean again; // a check was asked for while one was in flight
    private static boolean restoring; // a switch-off's restore is being sent on the bridge thread
    private static long lastCheckAt; // System.currentTimeMillis() when the last check began
    /** Each slot's settings the first time this port read them, to put back when it's turned off. */
    private static final Map<String, AdProto.Slot> ORIGINALS = new LinkedHashMap<>();
    /** The ad scheduler's gate before this port first changed it; null while it holds nothing. */
    private static String originalGate;
    /** The last ads SkipNext was sent for, oldest first, so a state that repeats sends no second skip. */
    private static final ArrayDeque<String> HANDLED_ADS = new ArrayDeque<>();
    // The latest check's account, for the status line.
    private static boolean settingsUnavailable;
    private static int blocked; // slots configured: endpoint, timings and disabled all answered OK
    private static int verifiedDisabled; // of those, slots whose read-back says enabled=false
    private static int waiting; // slots the ads service didn't list yet
    private static String scheduler = "waiting"; // "suppressed", "unavailable" or "waiting"
    // SkipNext's account.
    private static boolean skipping; // a SkipNext is waiting for its answer
    private static int skippedAds; // skip answers that weren't refusals
    private static String adProblem; // the latest refusal or failure, cleared when a later skip is sent or the ad ends

    AdBlockee() {
        super(ID, SOURCE, "AdBlockee",
                "Block Spotify's ads: turn off the ad scheduler, point and disable the music ad slots, and skip an ad that still plays.");
    }

    // ---- Switching ----

    @Override
    void onSwitch(Context context, boolean on) {
        int mine;
        synchronized (AdBlockee.class) {
            epoch++;
            mine = epoch;
            again = false;
            restoring = !on;
            HANDLED_ADS.clear();
            skippedAds = 0;
            adProblem = null;
        }
        if (!on) {
            PlayerBridge.removeStateListener(LISTENER);
            int off = mine;
            PlayerBridge.post(() -> restore(off));
            return;
        }
        if (!Extensions.isOn(context, ID)) return; // lost a race with a switch off
        if (skipActive(context)) {
            PlayerBridge.addStateListener(LISTENER);
            listenToPlayingAd();
        }
        PlayerBridge.post(AdBlockee::applyNow);
    }

    private static boolean skipActive(Context context) {
        return Extensions.preferences(context).getBoolean(SKIP_ACTIVE, true);
    }

    // ---- The check ----

    /** On the bridge thread: starts a check now, or has one follow the check in flight. */
    private static void applyNow() {
        int mine;
        synchronized (AdBlockee.class) {
            if (!enabledLocked()) return;
            if (busy) {
                again = true;
                return;
            }
            busy = true;
            again = false;
            lastCheckAt = System.currentTimeMillis();
            mine = epoch;
        }
        new Run(mine).start();
    }

    /** On the bridge thread, when a check has ended or stopped because the port was switched off. */
    private static void runEnded(int mine, boolean completed, long nextDelayMillis) {
        boolean follow;
        synchronized (AdBlockee.class) {
            busy = false;
            follow = again && enabledLocked();
            if (follow) {
                again = false;
            } else if (!completed || mine != epoch || !enabledLocked()) {
                return;
            }
        }
        if (follow) applyNow();
        else schedule(nextDelayMillis);
    }

    /** On the bridge thread: has a check start after {@code delayMillis}, unless one is busy, which schedules its own. */
    private static void schedule(long delayMillis) {
        final int mine;
        final long armedAt = System.currentTimeMillis();
        synchronized (AdBlockee.class) {
            if (!enabledLocked()) return;
            mine = epoch;
        }
        PlayerBridge.postDelayed(() -> {
            synchronized (AdBlockee.class) {
                // A check that began after this one was armed (an ad arrived, say) stands in for it.
                if (mine != epoch || busy || !enabledLocked() || lastCheckAt > armedAt) return;
            }
            applyNow();
        }, delayMillis);
    }

    private static boolean enabledLocked() {
        Context context = Extensions.appContext();
        return context != null && Extensions.isOn(context, ID);
    }

    /**
     * One check, on the bridge thread: the scheduler's gate, then each music slot, one answer at a
     * time. A slot the service doesn't list yet is left for a later check, as desktop leaves a
     * surface whose native slot isn't created yet.
     */
    private static final class Run {
        private final int mine;
        private int index; // the next slot of AdProto.MUSIC_SLOTS to ask about
        private int configured;
        private int confirmed;
        private int missing;

        Run(int mine) {
            this.mine = mine;
        }

        void start() {
            PlayerBridge.call(AdProto.STATE, AdProto.GET_STATE, AdProto.getStateRequest(), new GateAnswer(false));
        }

        /** True while the port is still on and this run is the current one. */
        private boolean alive() {
            synchronized (AdBlockee.class) {
                return mine == epoch && enabledLocked();
            }
        }

        /** The run can't go on: it belongs to a switch that has since been turned off or on again. */
        private void stop() {
            runEnded(mine, false, 0);
        }

        /**
         * A slot call's answer. When the port was switched off meanwhile the run stops; when the
         * Settings service couldn't be reached ({@code failed} or a garbled answer) the whole check
         * ends as unavailable instead of asking nine more times.
         */
        private abstract class SlotAnswer implements PlayerBridge.Result {
            abstract void answered(byte[] body) throws IOException;

            @Override
            public final void done(byte[] body) {
                if (!alive()) {
                    stop();
                    return;
                }
                try {
                    answered(body);
                } catch (IOException | RuntimeException e) {
                    Log.w("Spicetify", "AdBlockee couldn't read an ads answer", e);
                    unavailable();
                }
            }

            @Override
            public final void failed(String reason) {
                if (!alive()) {
                    stop();
                    return;
                }
                unavailable();
            }
        }

        // ---- The scheduler's gate: State/GetState, then State/PutState ad_enabled=false, then State/GetState again ----

        private final class GateAnswer implements PlayerBridge.Result {
            private final boolean readBack;

            GateAnswer(boolean readBack) {
                this.readBack = readBack;
            }

            @Override
            public void done(byte[] body) {
                if (!alive()) {
                    stop();
                    return;
                }
                String value;
                try {
                    value = AdProto.adEnabled(body);
                } catch (IOException e) {
                    value = null;
                }
                if (!readBack) {
                    if ("true".equals(value) || "false".equals(value)) {
                        rememberGate(value);
                        if ("false".equals(value)) {
                            setScheduler("suppressed");
                            nextSlot();
                        } else {
                            PlayerBridge.call(AdProto.STATE, AdProto.PUT_STATE,
                                    AdProto.putStateRequest(AdProto.AD_ENABLED, "false"), new GateWrite());
                        }
                    } else {
                        // The State service isn't there, or doesn't know the gate: the slots still count.
                        setScheduler("unavailable");
                        nextSlot();
                    }
                    return;
                }
                // Read back after putting it: desktop treats a gate Spotify didn't keep as unavailable.
                setScheduler("false".equals(value) ? "suppressed" : "unavailable");
                nextSlot();
            }

            @Override
            public void failed(String reason) {
                if (!alive()) {
                    stop();
                    return;
                }
                setScheduler("unavailable");
                nextSlot();
            }
        }

        /** The answer to {@code PutState}: its empty reply says nothing about what Spotify kept, so read the gate again. */
        private final class GateWrite implements PlayerBridge.Result {
            @Override
            public void done(byte[] body) {
                if (!alive()) {
                    stop();
                    return;
                }
                PlayerBridge.call(AdProto.STATE, AdProto.GET_STATE, AdProto.getStateRequest(), new GateAnswer(true));
            }

            @Override
            public void failed(String reason) {
                if (!alive()) {
                    stop();
                    return;
                }
                setScheduler("unavailable");
                nextSlot();
            }
        }

        private void setScheduler(String state) {
            synchronized (AdBlockee.class) {
                scheduler = state;
            }
        }

        // ---- The slots ----

        private void nextSlot() {
            if (!alive()) {
                stop();
                return;
            }
            if (index >= AdProto.MUSIC_SLOTS.size()) {
                finish();
                return;
            }
            final String slot = AdProto.MUSIC_SLOTS.get(index);
            PlayerBridge.call(AdProto.SETTINGS, "getSlotSettings", AdProto.getSlotSettingsRequest(slot), new SlotAnswer() {
                @Override
                void answered(byte[] body) throws IOException {
                    AdProto.Slot before = AdProto.parseSlotSettings(body).get(slot);
                    if (before == null) {
                        // Its native slot isn't created yet: leave it for a later check.
                        missing++;
                        index++;
                        nextSlot();
                        return;
                    }
                    rememberOriginal(slot, before);
                    new PointEndpoint(slot).run();
                }
            });
        }

        /** updateAdServerEndpoint, then the intervals, then the slot's switch, each waiting for the last one's OK. */
        private final class PointEndpoint implements PlayerBridge.Result {
            private final String slot;
            private int sent; // which update's answer this is: 0 endpoint, 1 stream interval, 2 display interval, 3 enabled

            PointEndpoint(String slot) {
                this.slot = slot;
            }

            void run() {
                send("updateAdServerEndpoint", AdProto.updateAdServerEndpointRequest(List.of(slot), AdProto.SLOT_ENDPOINT));
            }

            private void send(String method, byte[] request) {
                PlayerBridge.call(AdProto.SETTINGS, method, request, this);
            }

            @Override
            public void done(byte[] body) {
                if (!alive()) {
                    stop();
                    return;
                }
                try {
                    int status = AdProto.parseUpdateStatus(body);
                    if (status != AdProto.STATUS_OK) {
                        slotFailed(slot, "Spotify answered status " + status);
                        return;
                    }
                } catch (IOException e) {
                    unavailable();
                    return;
                }
                // The order is desktop's: endpoint, stream interval, display interval, then the switch.
                switch (sent++) {
                    case 0:
                        send("updateStreamTimeInterval", AdProto.updateStreamTimeIntervalRequest(slot, 0));
                        break;
                    case 1:
                        send("updateDisplayTimeInterval", AdProto.updateDisplayTimeIntervalRequest(slot, 0));
                        break;
                    case 2:
                        send("updateSlotEnabled", AdProto.updateSlotEnabledRequest(slot, false));
                        break;
                    default:
                        verify(slot);
                }
            }

            @Override
            public void failed(String reason) {
                if (!alive()) {
                    stop();
                    return;
                }
                // The service is there, since it answered the earlier steps, so only this slot is given up.
                slotFailed(slot, reason);
            }
        }

        /** Reads the slot back: desktop counts it configured only when Spotify kept both timings at zero. */
        private void verify(String slot) {
            PlayerBridge.call(AdProto.SETTINGS, "getSlotSettings", AdProto.getSlotSettingsRequest(slot), new SlotAnswer() {
                @Override
                void answered(byte[] body) throws IOException {
                    AdProto.Slot after = AdProto.parseSlotSettings(body).get(slot);
                    if (after != null && after.hasStreamTimeInterval && after.streamTimeInterval == 0
                            && after.hasDisplayTimeInterval && after.displayTimeInterval == 0) {
                        configured++;
                        if (!after.enabled) confirmed++;
                    } else {
                        Log.w("Spicetify", "AdBlockee: Spotify didn't keep slot " + slot + "'s timings");
                    }
                    index++;
                    nextSlot();
                }
            });
        }

        /** One slot couldn't be configured; the others still are, and the slot is retried at the next check. */
        private void slotFailed(String slot, String reason) {
            Log.w("Spicetify", "AdBlockee couldn't configure slot " + slot + ": " + reason);
            index++;
            nextSlot();
        }

        /** The Settings service didn't answer: the rest of the check would only fail the same way. */
        private void unavailable() {
            synchronized (AdBlockee.class) {
                settingsUnavailable = true;
                blocked = 0;
                verifiedDisabled = 0;
                waiting = 0;
                publishStatusLocked();
            }
            runEnded(mine, true, RETRY_MILLIS);
        }

        private void finish() {
            synchronized (AdBlockee.class) {
                settingsUnavailable = false;
                blocked = configured;
                verifiedDisabled = confirmed;
                waiting = missing;
                publishStatusLocked();
            }
            // A slot Spotify hasn't created yet usually appears within moments of the first playback.
            runEnded(mine, true, missing > 0 ? RETRY_MILLIS : RECHECK_MILLIS);
        }
    }

    // ---- Originals and restoring them ----

    private static void rememberGate(String value) {
        synchronized (AdBlockee.class) {
            if (originalGate == null) originalGate = value;
        }
    }

    /** Keeps a copy of {@code before}, the first time this port reads the slot. */
    private static void rememberOriginal(String slot, AdProto.Slot before) {
        synchronized (AdBlockee.class) {
            if (ORIGINALS.containsKey(slot)) return;
            AdProto.Slot copy = new AdProto.Slot();
            copy.id = before.id;
            copy.enabled = before.enabled;
            copy.hasDisplayTimeInterval = before.hasDisplayTimeInterval;
            copy.displayTimeInterval = before.displayTimeInterval;
            copy.hasStreamTimeInterval = before.hasStreamTimeInterval;
            copy.streamTimeInterval = before.streamTimeInterval;
            ORIGINALS.put(slot, copy);
        }
    }

    /**
     * After the switch that made epoch {@code mine} turned the port off: puts back each slot's
     * intervals and switch, then the scheduler's gate if this port was the one that turned it off.
     * The endpoint isn't put back, as desktop doesn't put it back either. A failure moves on to the
     * next call. If the port is turned on again before the restore finishes, it stops where it is
     * and keeps the originals, so the next switch-off still knows what to put back; the new check
     * blocks the slots again after whatever this restore already sent.
     */
    private static void restore(int mine) {
        new Restore(mine).start();
    }

    private static final class Restore {
        private final int mine;
        private final ArrayDeque<Runnable> steps = new ArrayDeque<>();

        Restore(int mine) {
            this.mine = mine;
        }

        void start() {
            Map<String, AdProto.Slot> originals;
            String gate;
            synchronized (AdBlockee.class) {
                if (mine != epoch) return; // turned on again already: nothing was put back, and the originals stay
                originals = new LinkedHashMap<>(ORIGINALS);
                gate = originalGate;
            }
            for (AdProto.Slot before : originals.values()) {
                String slot = before.id;
                if (before.hasStreamTimeInterval) {
                    steps.add(() -> send("updateStreamTimeInterval",
                            AdProto.updateStreamTimeIntervalRequest(slot, before.streamTimeInterval)));
                }
                steps.add(() -> send("updateDisplayTimeInterval",
                        AdProto.updateDisplayTimeIntervalRequest(slot, before.hasDisplayTimeInterval ? before.displayTimeInterval : 0)));
                steps.add(() -> send("updateSlotEnabled", AdProto.updateSlotEnabledRequest(slot, before.enabled)));
            }
            if ("true".equals(gate)) steps.add(this::restoreGate);
            next();
        }

        private void send(String method, byte[] request) {
            synchronized (AdBlockee.class) {
                if (mine != epoch) return;
            }
            PlayerBridge.call(AdProto.SETTINGS, method, request, quietThen());
        }

        private void restoreGate() {
            synchronized (AdBlockee.class) {
                if (mine != epoch) return;
            }
            PlayerBridge.call(AdProto.STATE, AdProto.GET_STATE, AdProto.getStateRequest(), new PlayerBridge.Result() {
                @Override
                public void done(byte[] body) {
                    synchronized (AdBlockee.class) {
                        if (mine != epoch) return;
                    }
                    String current;
                    try {
                        current = AdProto.adEnabled(body);
                    } catch (IOException e) {
                        current = null;
                    }
                    // Only if this port's override still holds: a gate already back on isn't this port's to write.
                    if ("false".equals(current)) {
                        PlayerBridge.call(AdProto.STATE, AdProto.PUT_STATE, AdProto.putStateRequest(AdProto.AD_ENABLED, "true"),
                                quietThen());
                    } else {
                        next();
                    }
                }

                @Override
                public void failed(String reason) {
                    next();
                }
            });
        }

        private PlayerBridge.Result quietThen() {
            return new PlayerBridge.Result() {
                @Override
                public void done(byte[] body) {
                    next();
                }

                @Override
                public void failed(String reason) {
                    next();
                }
            };
        }

        /** Sends the next step; with none left, and no switch since, forgets the originals now they're back. */
        private void next() {
            Runnable step;
            synchronized (AdBlockee.class) {
                if (mine != epoch) return; // a later switch already set restoring for itself
                step = steps.poll();
                if (step == null) {
                    ORIGINALS.clear();
                    originalGate = null;
                    restoring = false;
                    return;
                }
            }
            step.run();
        }
    }

    // ---- An ad that still reaches the player ----

    /** On the bridge thread while the port is on: hears each player state. */
    private static void onState(Esperanto.PlayerState state) {
        Context context = Extensions.appContext();
        if (context == null || !Extensions.isOn(context, ID)) return;
        if (!state.advertisement) {
            synchronized (AdBlockee.class) {
                if (adProblem == null) return;
                if (!skipping) adProblem = null;
                publishStatusLocked();
            }
            return;
        }
        if (!skipActive(context)) return;
        String id = String.valueOf(state.trackUri) + " " + String.valueOf(state.trackUid);
        boolean recheck;
        synchronized (AdBlockee.class) {
            if (skipping || HANDLED_ADS.contains(id)) return;
            HANDLED_ADS.addLast(id);
            if (HANDLED_ADS.size() > REMEMBERED_ADS) HANDLED_ADS.removeFirst();
            skipping = true;
            adProblem = null;
            // Spotify may have enabled its slots again since the last check: have a check follow, at most every so often.
            recheck = System.currentTimeMillis() - lastCheckAt >= REAPPLY_AFTER_MILLIS;
        }
        if (recheck) applyNow();
        Plays.skipNext(state, new PlayerBridge.Result() {
            @Override
            public void done(byte[] body) {
                String problem;
                try {
                    int error = Esperanto.parseResult(body);
                    if (error == Esperanto.FORBIDDEN) problem = "Spotify refused to skip an ad";
                    else if (error == Esperanto.OK) problem = null;
                    else problem = "Couldn't skip an ad: Spotify answered error " + error;
                } catch (IOException e) {
                    problem = "Couldn't skip an ad: unreadable answer";
                }
                skipEnded(problem);
            }

            @Override
            public void failed(String reason) {
                skipEnded("Couldn't skip an ad: " + reason);
            }
        });
    }

    /** On the bridge thread when SkipNext has answered, or couldn't be sent. */
    private static void skipEnded(String problem) {
        synchronized (AdBlockee.class) {
            skipping = false;
            if (problem == null) skippedAds++;
            adProblem = problem;
            publishStatusLocked();
        }
    }

    /** Posted to the bridge thread after the state listener is added, in case an ad is already playing. */
    private static void listenToPlayingAd() {
        PlayerBridge.post(() -> {
            Esperanto.PlayerState state = PlayerBridge.lastState();
            if (state != null) onState(state);
        });
    }

    // ---- Status ----

    /** Keeps the extension's status line current; called with AdBlockee.class held. */
    private static void publishStatusLocked() {
        String line;
        if (settingsUnavailable) {
            line = blocked == 0 && skippedAds == 0 ? "Spotify's ad settings didn't answer; trying again"
                    : "Spotify's ad settings didn't answer; retrying";
        } else if (blocked == 0) {
            line = waiting > 0 ? "Waiting for Spotify's ad slots" : "No ad slots blocked yet";
        } else {
            StringBuilder text = new StringBuilder();
            text.append(blocked).append(blocked == 1 ? " ad slot blocked" : " ad slots blocked");
            if (verifiedDisabled < blocked) text.append(" (").append(verifiedDisabled).append(" confirmed off)");
            if ("suppressed".equals(scheduler)) text.append(", scheduler off");
            line = text.toString();
        }
        if (adProblem != null) line += "; " + adProblem;
        else if (skippedAds > 0) line += "; " + skippedAds + (skippedAds == 1 ? " ad skipped" : " ads skipped");
        Extensions.status(ID, line);
    }

    // ---- Settings ----

    @Override
    void settingsRows(LinearLayout rows, LinearLayout whileOn) {
        Context context = rows.getContext();
        SharedPreferences preferences = Extensions.preferences(context);
        SpotifyStyle.toggleRow(whileOn, "Skip ads that still reach the player",
                "When Spotify starts an ad anyway, ask the player to skip it. Some ads can't be skipped.",
                preferences.getBoolean(SKIP_ACTIVE, true), (button, on) -> Skips.tap(ID, () -> {
                    preferences.edit().putBoolean(SKIP_ACTIVE, on).apply();
                    if (!Extensions.isOn(context, ID)) return;
                    if (on) {
                        PlayerBridge.addStateListener(LISTENER);
                        listenToPlayingAd();
                    } else {
                        PlayerBridge.removeStateListener(LISTENER);
                    }
                }));
    }
}
