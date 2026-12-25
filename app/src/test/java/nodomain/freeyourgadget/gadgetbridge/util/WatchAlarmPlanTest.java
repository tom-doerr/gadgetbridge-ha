package nodomain.freeyourgadget.gadgetbridge.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import nodomain.freeyourgadget.gadgetbridge.model.Alarm;
import nodomain.freeyourgadget.gadgetbridge.util.WatchAlarmPlan.Applied;
import nodomain.freeyourgadget.gadgetbridge.util.WatchAlarmPlan.Result;
import nodomain.freeyourgadget.gadgetbridge.util.WatchAlarmPlan.Slot;
import nodomain.freeyourgadget.gadgetbridge.util.WatchAlarmPlan.Wanted;

public class WatchAlarmPlanTest {
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    private static final Map<String, Applied> NONE = Collections.emptyMap();

    private static long at(final String local) {
        return ZonedDateTime.parse(local + "+01:00[Europe/Berlin]").toInstant().toEpochMilli();
    }

    private static List<Wanted> once(final String id, final String local, final String title) throws Exception {
        return WatchAlarmPlan.parse("{\"alarms\": [{\"id\": \"" + id + "\", \"title\": \"" + title
                + "\", \"at\": \"" + local + ":00+01:00\"}]}");
    }

    /** The watch of the tests: a smart wake-up slot, the wearer's 07:00 alarm, four unused slots. */
    private static List<Slot> watch() {
        final List<Slot> slots = new ArrayList<>();
        slots.add(new Slot(0, true, true, false, 0, 0, 0, ""));
        slots.add(new Slot(1, false, false, true, 7, 0, 31, "Work"));
        for (int position = 2; position <= 5; position++) {
            slots.add(Slot.free(position));
        }
        return slots;
    }

    /** The watch after it took what a plan wrote. */
    private static List<Slot> after(final List<Slot> watch, final Result r) {
        final List<Slot> slots = new ArrayList<>();
        for (final Slot slot : watch) {
            slots.add(r.write.containsKey(slot.position) ? r.write.get(slot.position) : slot);
        }
        return slots;
    }

    private static List<String> states(final Result r) {
        final List<String> states = new ArrayList<>();
        for (final WatchAlarmPlan.Message message : r.messages) {
            states.add(message.id + ":" + message.state);
        }
        return states;
    }

    @Test
    public void readsBothKindsOfAlarm() throws Exception {
        final List<Wanted> wanted = WatchAlarmPlan.parse("{\"alarms\": ["
                + "{\"id\": \"reset\", \"title\": \" Press Reset \", \"at\": \"2026-12-25T08:30:00+01:00\"},"
                + "{\"id\": \"pills\", \"title\": \"Pills\", \"time\": \"07:15\", \"days\": [\"mon\", \"sun\"]}]}");
        assertEquals(at("2026-12-25T08:30:00"), wanted.get(0).atMillis);
        assertEquals("Press Reset", wanted.get(0).title);
        assertEquals(0, wanted.get(1).atMillis);
        assertEquals(7, wanted.get(1).hour);
        assertEquals(15, wanted.get(1).minute);
        assertEquals(Alarm.ALARM_MON | Alarm.ALARM_SUN, wanted.get(1).repetition);
        assertTrue(WatchAlarmPlan.parse("{\"alarms\": []}").isEmpty());
    }

    @Test
    public void refusesWhatItWillNotActOn() {
        final String[] bad = {
                "{\"id\": \"a b\", \"title\": \"x\", \"at\": \"2026-12-25T08:30:00+01:00\"}",
                "{\"id\": \"a\", \"title\": \" \", \"at\": \"2026-12-25T08:30:00+01:00\"}",
                "{\"id\": \"a\", \"title\": \"x\", \"at\": \"2026-12-25T08:30:00\"}",  // no offset: which moment?
                "{\"id\": \"a\", \"title\": \"x\", \"at\": \"2026-12-25T08:30:20+01:00\"}",
                "{\"id\": \"a\", \"title\": \"x\", \"at\": \"2026-12-25T08:30:00+01:00\", \"time\": \"08:30\"}",
                "{\"id\": \"a\", \"title\": \"x\", \"time\": \"24:00\", \"days\": [\"mon\"]}",
                "{\"id\": \"a\", \"title\": \"x\", \"time\": \"08:30\", \"days\": []}",
                "{\"id\": \"a\", \"title\": \"x\", \"time\": \"08:30\", \"days\": [\"monday\"]}",
        };
        for (final String alarm : bad) {
            assertThrows(alarm, IllegalArgumentException.class, () -> WatchAlarmPlan.parse("{\"alarms\": [" + alarm + "]}"));
        }
        final String one = "{\"id\": \"a\", \"title\": \"x\", \"at\": \"2026-12-25T08:30:00+01:00\"}";
        assertThrows(IllegalArgumentException.class, () -> WatchAlarmPlan.parse("{\"alarms\": [" + one + "," + one + "]}"));
        assertThrows(IllegalArgumentException.class, () -> WatchAlarmPlan.parse(
                "{\"alarms\": [" + one + "," + one.replace("\"a\"", "\"b\"") + "]}"));  // one alarm under two names
        assertThrows(org.json.JSONException.class, () -> WatchAlarmPlan.parse("{}"));
    }

    @Test
    public void takesTheFirstUnusedSlotAndIsConfirmedByTheWatchsList() throws Exception {
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset");
        final long now = at("2026-12-25T00:30:00");
        assertTrue(WatchAlarmPlan.due(wanted, NONE, now, BERLIN));
        final Result sent = WatchAlarmPlan.plan(watch(), wanted, NONE, now, BERLIN);
        assertEquals(Collections.singleton(2), sent.write.keySet());  // not the smart slot 0, not the wearer's slot 1
        final Slot set = sent.write.get(2);
        assertTrue(set.enabled && !set.unused);
        assertEquals("08:30 once Press Reset", WatchAlarmPlan.time(set.hour, set.minute) + " "
                + WatchAlarmPlan.days(set.repetition) + " " + set.title);
        assertEquals(WatchAlarmPlan.SENT, sent.applied.get("reset").state);
        assertTrue(WatchAlarmPlan.due(wanted, sent.applied, now, BERLIN));  // the confirmation is still to come

        final Result confirmed = WatchAlarmPlan.plan(after(watch(), sent), wanted, sent.applied, now, BERLIN);
        assertTrue(confirmed.write.isEmpty());
        assertEquals(Arrays.asList("reset:confirmed"), states(confirmed));
        assertFalse(confirmed.messages.get(0).error);
        assertFalse(WatchAlarmPlan.due(wanted, confirmed.applied, now, BERLIN));

        final Result again = WatchAlarmPlan.plan(after(watch(), sent), wanted, confirmed.applied, now, BERLIN);
        assertTrue(again.write.isEmpty() && again.messages.isEmpty() && again.waiting.isEmpty());
    }

    @Test
    public void saysSoWhenTheWatchDidNotTakeIt() throws Exception {
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset");
        final long now = at("2026-12-25T00:30:00");
        final Result sent = WatchAlarmPlan.plan(watch(), wanted, NONE, now, BERLIN);
        final Result refused = WatchAlarmPlan.plan(watch(), wanted, sent.applied, now, BERLIN);  // the list is as before
        assertEquals(Arrays.asList("reset:refused"), states(refused));
        assertTrue(refused.messages.get(0).error);
        assertTrue(refused.write.isEmpty());
        // not sent again and again: the outcome stands until the server changes the alarm
        final Result later = WatchAlarmPlan.plan(watch(), wanted, refused.applied, now, BERLIN);
        assertTrue(later.write.isEmpty() && later.messages.isEmpty());
        assertFalse(WatchAlarmPlan.due(wanted, refused.applied, now, BERLIN));
    }

    @Test
    public void findsItsAlarmWhenTheWatchNumbersItDifferentlyOrCutsTheTitle() throws Exception {
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset for free");
        final long now = at("2026-12-25T00:30:00");
        final Result sent = WatchAlarmPlan.plan(watch(), wanted, NONE, now, BERLIN);
        final List<Slot> renumbered = watch();
        renumbered.set(4, new Slot(4, false, false, true, 8, 30, 0, "Press Reset"));
        final Result confirmed = WatchAlarmPlan.plan(renumbered, wanted, sent.applied, now, BERLIN);
        assertEquals(Arrays.asList("reset:confirmed"), states(confirmed));
        assertEquals(4, confirmed.applied.get("reset").position);
    }

    @Test
    public void anAlarmForALaterDayWaitsUntilItsTimeIsTheNextSuchTimeOfDay() throws Exception {
        final List<Wanted> wanted = once("trip", "2026-12-27T08:30", "Train");
        final long early = at("2026-12-25T00:30:00");
        final Result waits = WatchAlarmPlan.plan(watch(), wanted, NONE, early, BERLIN);
        assertTrue(waits.write.isEmpty() && waits.applied.isEmpty() && waits.messages.isEmpty());
        assertEquals("waiting", waits.waiting.get(0).state);
        assertFalse(WatchAlarmPlan.due(wanted, NONE, early, BERLIN));
        // during 08:30 on the day before, a watch given the alarm might ring at once: not yet
        assertFalse(WatchAlarmPlan.due(wanted, NONE, at("2026-12-26T08:30:00"), BERLIN));
        assertFalse(WatchAlarmPlan.due(wanted, NONE, at("2026-12-26T08:30:59"), BERLIN));

        final long dayBefore = at("2026-12-26T08:31:00");
        assertTrue(WatchAlarmPlan.due(wanted, NONE, dayBefore, BERLIN));
        final Result sent = WatchAlarmPlan.plan(watch(), wanted, NONE, dayBefore, BERLIN);
        assertEquals(Collections.singleton(2), sent.write.keySet());
    }

    @Test
    public void anAlarmWhoseTimeHasPassedIsNeverSet() throws Exception {
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset");
        final long late = at("2026-12-25T08:30:00");  // would ring a day late
        assertTrue(WatchAlarmPlan.due(wanted, NONE, late, BERLIN));
        final Result missed = WatchAlarmPlan.plan(watch(), wanted, NONE, late, BERLIN);
        assertTrue(missed.write.isEmpty());
        assertEquals(Arrays.asList("reset:missed"), states(missed));
        assertTrue(missed.messages.get(0).error);
        assertFalse(WatchAlarmPlan.due(wanted, missed.applied, late, BERLIN));
        assertTrue(WatchAlarmPlan.plan(watch(), wanted, missed.applied, late, BERLIN).messages.isEmpty());
    }

    @Test
    public void takesItsAlarmOffWhenTheServerDropsOrChangesIt() throws Exception {
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset");
        final long now = at("2026-12-25T00:30:00");
        final Result sent = WatchAlarmPlan.plan(watch(), wanted, NONE, now, BERLIN);
        final List<Slot> holding = after(watch(), sent);
        final Map<String, Applied> applied = WatchAlarmPlan.plan(holding, wanted, sent.applied, now, BERLIN).applied;

        final List<Wanted> nothing = WatchAlarmPlan.parse("{\"alarms\": []}");
        assertTrue(WatchAlarmPlan.due(nothing, applied, now, BERLIN));
        final Result dropped = WatchAlarmPlan.plan(holding, nothing, applied, now, BERLIN);
        assertEquals(Collections.singleton(2), dropped.write.keySet());
        assertTrue(dropped.write.get(2).unused);
        assertTrue(dropped.applied.isEmpty());
        assertEquals(Arrays.asList("reset:removed"), states(dropped));

        final List<Wanted> moved = once("reset", "2026-12-25T09:00", "Press Reset");
        final Result changed = WatchAlarmPlan.plan(holding, moved, applied, now, BERLIN);
        assertEquals(Arrays.asList("reset:removed", "reset:sent"), states(changed));
        assertEquals(Collections.singleton(2), changed.write.keySet());  // its old slot, with the new time
        assertEquals(9, changed.write.get(2).hour);
        assertEquals(0, changed.write.get(2).minute);
    }

    @Test
    public void afterItsTimeTheSlotIsFreedOnceTheWatchShowsItSwitchedOff() throws Exception {
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset");
        final long now = at("2026-12-25T00:30:00");
        final Result sent = WatchAlarmPlan.plan(watch(), wanted, NONE, now, BERLIN);
        final List<Slot> holding = after(watch(), sent);
        final Map<String, Applied> applied = WatchAlarmPlan.plan(holding, wanted, sent.applied, now, BERLIN).applied;

        // still switched on after its time (snoozed, or the watch was off): not touched
        final long after = at("2026-12-25T08:40:00");
        assertTrue(WatchAlarmPlan.due(wanted, applied, after, BERLIN));
        final Result ringing = WatchAlarmPlan.plan(holding, wanted, applied, after, BERLIN);
        assertTrue(ringing.write.isEmpty() && ringing.messages.isEmpty());
        assertEquals(WatchAlarmPlan.CONFIRMED, ringing.applied.get("reset").state);

        final List<Slot> rung = watch();
        rung.set(2, new Slot(2, false, false, false, 8, 30, 0, "Press Reset"));
        final Result done = WatchAlarmPlan.plan(rung, wanted, applied, after, BERLIN);
        assertTrue(done.write.get(2).unused);
        assertEquals(Arrays.asList("reset:done"), states(done));
        assertFalse(WatchAlarmPlan.due(wanted, done.applied, after, BERLIN));  // and it is not set for the next day
        assertTrue(WatchAlarmPlan.plan(after(rung, done), wanted, done.applied, after, BERLIN).write.isEmpty());

        // a watch that deletes an alarm once it has rung
        final Result deleted = WatchAlarmPlan.plan(watch(), wanted, applied, after, BERLIN);
        assertTrue(deleted.write.isEmpty());
        assertEquals(Arrays.asList("reset:done"), states(deleted));
    }

    @Test
    public void leavesAloneWhatTheWearerChangedOnTheWatch() throws Exception {
        final List<Wanted> wanted = WatchAlarmPlan.parse(
                "{\"alarms\": [{\"id\": \"pills\", \"title\": \"Pills\", \"time\": \"07:15\", \"days\": [\"mon\"]}]}");
        final long now = at("2026-12-25T00:30:00");
        final Result sent = WatchAlarmPlan.plan(watch(), wanted, NONE, now, BERLIN);
        final List<Slot> holding = after(watch(), sent);
        final Map<String, Applied> applied = WatchAlarmPlan.plan(holding, wanted, sent.applied, now, BERLIN).applied;

        // switched off on the watch: still there, nothing to do
        final List<Slot> off = watch();
        off.set(2, new Slot(2, false, false, false, 7, 15, 1, "Pills"));
        final Result quiet = WatchAlarmPlan.plan(off, wanted, applied, now, BERLIN);
        assertTrue(quiet.write.isEmpty() && quiet.messages.isEmpty());

        // moved to another time on the watch: the wearer's alarm now
        final List<Slot> moved = watch();
        moved.set(2, new Slot(2, false, false, true, 7, 45, 1, "Pills"));
        final Result gone = WatchAlarmPlan.plan(moved, wanted, applied, now, BERLIN);
        assertTrue(gone.write.isEmpty());
        assertEquals(Arrays.asList("pills:gone"), states(gone));
        assertFalse(WatchAlarmPlan.due(wanted, gone.applied, now, BERLIN));
        assertTrue(WatchAlarmPlan.plan(moved, wanted, gone.applied, now, BERLIN).write.isEmpty());  // not set again
        // and when the server drops it, the wearer's version stays
        final Result dropped = WatchAlarmPlan.plan(moved, WatchAlarmPlan.parse("{\"alarms\": []}"), gone.applied, now, BERLIN);
        assertTrue(dropped.write.isEmpty() && dropped.applied.isEmpty());
    }

    @Test
    public void aFullWatchKeepsItsAlarms() throws Exception {
        final List<Slot> full = new ArrayList<>();
        full.add(new Slot(0, true, true, false, 0, 0, 0, ""));
        for (int position = 1; position <= 4; position++) {
            full.add(new Slot(position, false, false, true, 6, position, 0, "Alarm"));  // waiting to ring
        }
        full.add(new Slot(5, false, false, false, 6, 30, 31, "Work"));  // switched off for the holidays: not spent
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset");
        final long now = at("2026-12-25T00:30:00");
        final Result r = WatchAlarmPlan.plan(full, wanted, NONE, now, BERLIN);
        assertTrue(r.write.isEmpty() && r.applied.isEmpty());
        assertEquals("no-slot", r.waiting.get(0).state);
        assertTrue(r.waiting.get(0).error);
        assertTrue(WatchAlarmPlan.due(wanted, NONE, now, BERLIN));  // a slot may be free at the next look
    }

    /** A watch like the one this was built for: every slot holds an old one-time alarm, switched off. */
    private static List<Slot> spent() {
        final List<Slot> slots = new ArrayList<>();
        final int[][] times = {{6, 0}, {13, 30}, {14, 19}, {15, 0}, {15, 49}};
        for (int position = 0; position < times.length; position++) {
            slots.add(new Slot(position, false, false, false, times[position][0], times[position][1], 0, "Alarm"));
        }
        return slots;
    }

    @Test
    public void aWatchFullOfSpentAlarmsLendsItsLastSlotAndGetsItBack() throws Exception {
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset");
        final long now = at("2026-12-25T00:30:00");
        final Result sent = WatchAlarmPlan.plan(spent(), wanted, NONE, now, BERLIN);
        assertEquals(Collections.singleton(4), sent.write.keySet());
        assertTrue(sent.messages.get(0).text.contains("in place of the switched-off 15:49 once \"Alarm\""));
        final List<Slot> holding = after(spent(), sent);
        // what was done is kept as text between runs: the lender must survive that
        final Map<String, Applied> kept = WatchAlarmPlan.appliedFromJson(WatchAlarmPlan.appliedToJson(
                WatchAlarmPlan.plan(holding, wanted, sent.applied, now, BERLIN).applied));
        assertEquals(WatchAlarmPlan.CONFIRMED, kept.get("reset").state);

        // rung and switched off: the old alarm is back as it was
        final long after = at("2026-12-25T09:00:00");
        final List<Slot> rung = spent();
        rung.set(4, new Slot(4, false, false, false, 8, 30, 0, "Press Reset"));
        final Result done = WatchAlarmPlan.plan(rung, wanted, kept, after, BERLIN);
        final Slot back = done.write.get(4);
        assertEquals("15:49 once Alarm off", WatchAlarmPlan.time(back.hour, back.minute) + " "
                + WatchAlarmPlan.days(back.repetition) + " " + back.title + (back.enabled || back.unused ? " ?" : " off"));
        assertTrue(done.messages.get(0).text.contains("holds the switched-off 15:49 once \"Alarm\" again"));
        // the watch deleted the rung alarm itself: back as well
        final List<Slot> deleted = spent();
        deleted.set(4, Slot.free(4));
        assertEquals(15, WatchAlarmPlan.plan(deleted, wanted, kept, after, BERLIN).write.get(4).hour);
        // ... also on a watch that sorts its alarms by time and so numbers them anew (the GT 6 Pro does)
        final List<Slot> sorted = spent();
        sorted.set(1, new Slot(1, false, false, true, 8, 30, 0, "Press Reset"));
        sorted.set(2, new Slot(2, false, false, false, 13, 30, 0, "Alarm"));
        sorted.set(3, new Slot(3, false, false, false, 14, 19, 0, "Alarm"));
        sorted.set(4, new Slot(4, false, false, false, 15, 0, 0, "Alarm"));
        final Map<String, Applied> moved = WatchAlarmPlan.plan(sorted, wanted, sent.applied, now, BERLIN).applied;
        assertEquals(1, moved.get("reset").position);
        sorted.remove(1);  // rung and deleted: four alarms, numbered 0 to 3, and an unused slot 4
        final List<Slot> four = new ArrayList<>();
        for (int position = 0; position < sorted.size(); position++) {
            final Slot s = sorted.get(position);
            four.add(new Slot(position, false, false, false, s.hour, s.minute, 0, s.title));
        }
        four.add(Slot.free(4));
        final Result returned = WatchAlarmPlan.plan(four, wanted, moved, after, BERLIN);
        assertEquals(Collections.singleton(4), returned.write.keySet());
        assertEquals(49, returned.write.get(4).minute);
        // taken off the list before it rang: back as well
        final Result dropped = WatchAlarmPlan.plan(holding, WatchAlarmPlan.parse("{\"alarms\": []}"), kept, now, BERLIN);
        assertEquals(49, dropped.write.get(4).minute);
        assertFalse(dropped.write.get(4).enabled);
    }

    @Test
    public void twoAlarmsBorrowTwoSlotsAndItsOwnSwitchedOffAlarmIsNotLent() throws Exception {
        final List<Wanted> one = once("a", "2026-12-25T08:30", "A");
        final long now = at("2026-12-25T00:30:00");
        final Result first = WatchAlarmPlan.plan(spent(), one, NONE, now, BERLIN);
        final List<Slot> holding = after(spent(), first);
        final Map<String, Applied> applied = WatchAlarmPlan.plan(holding, one, first.applied, now, BERLIN).applied;
        // the wearer switches A off on the watch: a switched-off one-time alarm, but this app's own
        holding.set(4, new Slot(4, false, false, false, 8, 30, 0, "A"));
        final List<Wanted> two = WatchAlarmPlan.parse("{\"alarms\": ["
                + "{\"id\": \"a\", \"title\": \"A\", \"at\": \"2026-12-25T08:30:00+01:00\"},"
                + "{\"id\": \"b\", \"title\": \"B\", \"at\": \"2026-12-25T09:30:00+01:00\"}]}");
        final Result second = WatchAlarmPlan.plan(holding, two, applied, now, BERLIN);
        assertEquals(Collections.singleton(3), second.write.keySet());
        assertEquals(15, second.applied.get("b").lender.hour);
        assertEquals(0, second.applied.get("b").lender.minute);
    }

    @Test
    public void anAlarmTheWatchAlreadyHoldsIsNotSetTwice() throws Exception {
        // the app's memory is gone (new phone, restored backup), the watch still holds the alarm
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Press Reset");
        final List<Slot> holding = watch();
        holding.set(3, new Slot(3, false, false, true, 8, 30, 0, "Press Reset"));
        final Result r = WatchAlarmPlan.plan(holding, wanted, NONE, at("2026-12-25T00:30:00"), BERLIN);
        assertTrue(r.write.isEmpty());
        assertEquals(Arrays.asList("reset:confirmed"), states(r));
        assertEquals(3, r.applied.get("reset").position);
    }

    @Test
    public void whatWasDoneSurvivesBeingKept() throws Exception {
        final List<Wanted> wanted = once("reset", "2026-12-25T08:30", "Zurücksetzen: 5 €");
        final Result sent = WatchAlarmPlan.plan(watch(), wanted, NONE, at("2026-12-25T00:30:00"), BERLIN);
        final Applied kept = WatchAlarmPlan.appliedFromJson(WatchAlarmPlan.appliedToJson(sent.applied)).get("reset");
        final Applied a = sent.applied.get("reset");
        assertEquals(a.fingerprint, kept.fingerprint);
        assertEquals(a.state + a.position + a.hour + a.minute + a.repetition + a.title + a.atMillis,
                kept.state + kept.position + kept.hour + kept.minute + kept.repetition + kept.title + kept.atMillis);
        assertTrue(WatchAlarmPlan.appliedFromJson("").isEmpty());
        assertNull(WatchAlarmPlan.appliedFromJson("{}").get("reset"));
    }

    @Test
    public void theNextRingFollowsTheWatchsClockAcrossAClockChange() {
        // 2027-03-28 in Berlin has 23 hours: 08:30 comes 23 h after 08:30 the day before
        final long before = ZonedDateTime.parse("2027-03-27T08:31:00+01:00[Europe/Berlin]").toInstant().toEpochMilli();
        final long ring = WatchAlarmPlan.nextRing(8, 30, before, BERLIN);
        assertEquals(ZonedDateTime.parse("2027-03-28T08:30:00+02:00[Europe/Berlin]").toInstant().toEpochMilli(), ring);
        assertEquals(23 * 3_600_000L - 60_000L, ring - before);
        assertEquals(-1, WatchAlarmPlan.nextRing(8, 30, before - 30_000L, BERLIN));  // 08:30:30: that very minute
        assertEquals(before - 60_000L + 24 * 3_600_000L - 3_600_000L,
                WatchAlarmPlan.nextRing(8, 30, before, BERLIN));
    }
}
