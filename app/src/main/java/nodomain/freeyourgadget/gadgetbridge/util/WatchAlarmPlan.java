/*  Copyright (C) 2026 Gadgetbridge HA fork contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.util;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Which alarm slots of the watch to change so that it holds the alarms the server wants: the logic of
 * {@link WatchAlarmOffer} without Android, the watch or the network.
 * <p>
 * Rules: a slot the watch reports as unused is taken; a watch without one lends the slot of its last switched-off
 * one-time alarm (a spent alarm), which is put back as it was when this app's alarm is over or taken off. Only a
 * slot that still holds what this app put there is changed or freed, so the wearer's other alarms and edits made
 * on the watch stay. A watch alarm has a time of day but no date: an alarm for one moment is set once that moment
 * is the next time the watch shows its hour and minute, and never after it has passed. An alarm counts as set
 * only when the watch's own list, read back, shows it.
 */
final class WatchAlarmPlan {
    /** Sent to the watch; its list has not shown it yet. Holds a slot. */
    static final String SENT = "sent";
    /** The watch's list shows it. Holds a slot. */
    static final String CONFIRMED = "confirmed";
    /** Sent, but the watch's list did not show it (or showed it switched off). */
    static final String REFUSED = "refused";
    /** Changed or removed on the watch before its time: left alone, not set again. */
    static final String GONE = "gone";
    /** Its moment passed before the watch could be given it. */
    static final String MISSED = "missed";
    /** Its moment has passed and the watch no longer holds it switched on. */
    static final String DONE = "done";

    private static final List<String> DAYS = Arrays.asList("mon", "tue", "wed", "thu", "fri", "sat", "sun");

    private WatchAlarmPlan() {
    }

    /** One alarm the server wants on the watch. */
    static final class Wanted {
        final String id;
        final String title;
        /** Rings once, at this moment; 0 = repeats on {@link #repetition} at {@link #hour}:{@link #minute}. */
        final long atMillis;
        final int hour;
        final int minute;
        /** Days as in {@link nodomain.freeyourgadget.gadgetbridge.model.Alarm}: Monday = 1 ... Sunday = 64. */
        final int repetition;

        Wanted(final String id, final String title, final long atMillis, final int hour, final int minute,
               final int repetition) {
            this.id = id;
            this.title = title;
            this.atMillis = atMillis;
            this.hour = hour;
            this.minute = minute;
            this.repetition = repetition;
        }

        /** Everything but the id: a change of it makes a new alarm. */
        String fingerprint() {
            return atMillis != 0
                    ? "at " + atMillis + " " + title
                    : String.format(Locale.ROOT, "%02d:%02d on %d %s", hour, minute, repetition, title);
        }
    }

    /** What one alarm slot of the watch holds. */
    static final class Slot {
        final int position;
        /** Not for an ordinary alarm (the smart wake-up slot): never taken. */
        final boolean reserved;
        final boolean unused;
        final boolean enabled;
        final int hour;
        final int minute;
        final int repetition;
        final String title;

        Slot(final int position, final boolean reserved, final boolean unused, final boolean enabled,
             final int hour, final int minute, final int repetition, final String title) {
            this.position = position;
            this.reserved = reserved;
            this.unused = unused;
            this.enabled = enabled;
            this.hour = hour;
            this.minute = minute;
            this.repetition = repetition;
            this.title = title;
        }

        static Slot free(final int position) {
            return new Slot(position, false, true, false, 0, 0, 0, "");
        }
    }

    /** What became of a wanted alarm, kept between runs. */
    static final class Applied {
        final String id;
        final String fingerprint;
        final String state;
        final int position;
        final int hour;
        final int minute;
        final int repetition;
        final String title;
        final long atMillis;
        /** The wearer's switched-off alarm whose slot this one borrowed, to put back; null = the slot was unused. */
        @Nullable
        final Slot lender;

        Applied(final String id, final String fingerprint, final String state, final int position, final int hour,
                final int minute, final int repetition, final String title, final long atMillis,
                @Nullable final Slot lender) {
            this.id = id;
            this.fingerprint = fingerprint;
            this.state = state;
            this.position = position;
            this.hour = hour;
            this.minute = minute;
            this.repetition = repetition;
            this.title = title;
            this.atMillis = atMillis;
            this.lender = lender;
        }

        boolean holdsSlot() {
            return SENT.equals(state) || CONFIRMED.equals(state);
        }

        Applied as(final String newState, final int newPosition) {
            // an alarm that holds no slot any more has given its slot back, or lost it to the wearer
            return new Applied(id, fingerprint, newState, newPosition, hour, minute, repetition, title, atMillis,
                    SENT.equals(newState) || CONFIRMED.equals(newState) ? lender : null);
        }

        String when() {
            return time(hour, minute) + " " + days(repetition);
        }
    }

    /** A line for the log: "Watch alarm ID: STATE - text". Tools read the id and the state. */
    static final class Message {
        final String id;
        final String state;
        final String text;
        final boolean error;

        Message(final String id, final String state, final String text, final boolean error) {
            this.id = id;
            this.state = state;
            this.text = text;
            this.error = error;
        }

        @Override
        public String toString() {
            return "Watch alarm " + id + ": " + state + " - " + text;
        }
    }

    static final class Result {
        /** Slots to change on the watch, by position. Empty = nothing to send. */
        final Map<Integer, Slot> write = new TreeMap<>();
        final Map<String, Applied> applied = new LinkedHashMap<>();
        /** What happened in this run: each is logged. */
        final List<Message> messages = new ArrayList<>();
        /** What still holds an alarm back; the same in every run until it changes, so logged once. */
        final List<Message> waiting = new ArrayList<>();
    }

    /**
     * {"alarms": [{"id": "a", "title": "Call", "at": "2026-12-25T08:30:00+01:00"},
     *             {"id": "b", "title": "Pills", "time": "07:15", "days": ["mon", "thu"]}]}
     * "at" = one ring at that moment (with its UTC offset, a whole minute); "time" + "days" = every such day, in
     * the watch's local time.
     *
     * @throws IllegalArgumentException for a list this app will not act on
     */
    static List<Wanted> parse(final String json) throws JSONException {
        final JSONArray array = new JSONObject(json).getJSONArray("alarms");
        final List<Wanted> wanted = new ArrayList<>();
        final Set<String> ids = new HashSet<>();
        final Set<String> fingerprints = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            final JSONObject o = array.getJSONObject(i);
            final String id = o.getString("id");
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
                throw new IllegalArgumentException("id must be a plain name, got: " + id);
            }
            final String title = o.getString("title").trim();
            if (title.isEmpty() || title.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException(id + ": title must be one line of text");
            }
            final Wanted alarm;
            if (o.has("at")) {
                if (o.has("time") || o.has("days")) {
                    throw new IllegalArgumentException(id + ": either at, or time and days");
                }
                final OffsetDateTime at;
                try {
                    at = OffsetDateTime.parse(o.getString("at"));
                } catch (final DateTimeParseException e) {
                    throw new IllegalArgumentException(id + ": at must be a date and time with its UTC offset", e);
                }
                if (at.getSecond() != 0 || at.getNano() != 0) {
                    throw new IllegalArgumentException(id + ": at must be a whole minute");
                }
                alarm = new Wanted(id, title, at.toInstant().toEpochMilli(), -1, -1, 0);
            } else {
                final String time = o.getString("time");
                if (!time.matches("([01][0-9]|2[0-3]):[0-5][0-9]")) {
                    throw new IllegalArgumentException(id + ": time must be HH:MM");
                }
                final JSONArray days = o.getJSONArray("days");
                int repetition = 0;
                for (int d = 0; d < days.length(); d++) {
                    final int day = DAYS.indexOf(days.getString(d));
                    if (day < 0) {
                        throw new IllegalArgumentException(id + ": days are " + DAYS + ", got: " + days.getString(d));
                    }
                    repetition |= 1 << day;
                }
                if (repetition == 0) {
                    throw new IllegalArgumentException(id + ": days must name a day (one ring: use at)");
                }
                alarm = new Wanted(id, title, 0, Integer.parseInt(time.substring(0, 2)),
                        Integer.parseInt(time.substring(3)), repetition);
            }
            if (!ids.add(id)) {
                throw new IllegalArgumentException("id twice: " + id);
            }
            if (!fingerprints.add(alarm.fingerprint())) {
                throw new IllegalArgumentException(id + ": the same time and title as another alarm");
            }
            wanted.add(alarm);
        }
        return wanted;
    }

    /**
     * @param watch   the watch's slots as it just reported them
     * @param applied what earlier runs did, by id
     */
    static Result plan(final List<Slot> watch, final List<Wanted> wanted, final Map<String, Applied> applied,
                       final long now, final ZoneId zone) {
        final TreeMap<Integer, Slot> slots = new TreeMap<>();
        for (final Slot slot : watch) {
            slots.put(slot.position, slot);
        }
        final Map<String, Wanted> wantedById = byId(wanted);
        final Result r = new Result();

        for (final Applied a : applied.values()) {
            final Wanted w = wantedById.get(a.id);
            final boolean stillWanted = w != null && w.fingerprint().equals(a.fingerprint);
            if (!a.holdsSlot()) {
                if (stillWanted) {
                    r.applied.put(a.id, a);  // its outcome stands until the server changes or drops the alarm
                }
                continue;
            }
            final String what = a.when() + " \"" + a.title + "\"";
            final Slot slot = find(slots, a);
            final boolean over = a.atMillis != 0 && a.atMillis <= now;
            if (slot == null) {
                if (!stillWanted) {
                    r.messages.add(new Message(a.id, "removed", "no longer wanted, and the watch no longer holds " + what
                            + giveBackIfEmpty(slots, a, r), false));
                } else if (SENT.equals(a.state)) {
                    r.messages.add(new Message(a.id, REFUSED, "the watch's list does not show " + what
                            + " after it was sent to slot " + a.position + giveBackIfEmpty(slots, a, r), true));
                    r.applied.put(a.id, a.as(REFUSED, a.position));
                } else if (over) {
                    r.messages.add(new Message(a.id, DONE, "its time has passed and the watch no longer holds it"
                            + giveBackIfEmpty(slots, a, r), false));
                    r.applied.put(a.id, a.as(DONE, a.position));
                } else {
                    r.messages.add(new Message(a.id, GONE, what + " was changed or removed on the watch: left as it is,"
                            + " not set again", false));
                    r.applied.put(a.id, a.as(GONE, a.position));
                }
                continue;
            }
            if (!stillWanted) {
                r.messages.add(new Message(a.id, "removed", (w == null ? "the server no longer lists it" : "the server changed it")
                        + ": taking " + what + " out of slot " + slot.position + giveBack(slots, slot.position, a, r), false));
                continue;
            }
            if (over && !slot.enabled) {
                r.messages.add(new Message(a.id, DONE, "its time has passed and the watch shows it switched off:"
                        + " freeing slot " + slot.position + giveBack(slots, slot.position, a, r), false));
                r.applied.put(a.id, a.as(DONE, slot.position));
                continue;
            }
            if (!SENT.equals(a.state)) {
                r.applied.put(a.id, a.as(a.state, slot.position));  // set and still there; switched off on the watch counts
            } else if (slot.enabled) {
                r.messages.add(new Message(a.id, CONFIRMED, "the watch's list shows " + a.when() + " \"" + slot.title
                        + "\" switched on in slot " + slot.position, false));
                r.applied.put(a.id, a.as(CONFIRMED, slot.position));
            } else {
                r.messages.add(new Message(a.id, REFUSED, "the watch's list shows " + what + " switched off right after"
                        + " it was sent switched on: freeing slot " + slot.position + giveBack(slots, slot.position, a, r), true));
                r.applied.put(a.id, a.as(REFUSED, slot.position));
            }
        }
        final Set<Integer> held = new HashSet<>();  // slots that hold this app's alarms: not to adopt or borrow
        for (final Applied a : r.applied.values()) {
            if (a.holdsSlot()) {
                held.add(a.position);
            }
        }

        for (final Wanted w : wanted) {
            if (r.applied.containsKey(w.id)) {
                continue;
            }
            int hour = w.hour;
            int minute = w.minute;
            if (w.atMillis != 0) {
                final ZonedDateTime at = Instant.ofEpochMilli(w.atMillis).atZone(zone);
                hour = at.getHour();
                minute = at.getMinute();
                if (w.atMillis <= now) {
                    r.messages.add(new Message(w.id, MISSED, "its time (" + at.toLocalDateTime()
                            + ") passed before the watch could be given it: not set", true));
                    r.applied.put(w.id, new Applied(w.id, w.fingerprint(), MISSED, -1, hour, minute, 0, w.title, w.atMillis, null));
                    continue;
                }
                if (nextRing(hour, minute, now, zone) != w.atMillis) {
                    r.waiting.add(new Message(w.id, "waiting", "a watch alarm has no date: it is set once "
                            + at.toLocalDateTime() + " is the next " + time(hour, minute), false));
                    continue;
                }
            }
            final Applied a = new Applied(w.id, w.fingerprint(), SENT, -1, hour, minute, w.repetition, w.title, w.atMillis, null);
            final String what = a.when() + " \"" + w.title + "\"";
            Slot there = null;  // the watch holds it already: this app's memory of setting it was lost
            for (final Slot slot : slots.values()) {
                if (there == null && !held.contains(slot.position) && slot.enabled && holds(slot, a)
                        && slot.title.trim().equals(w.title)) {
                    there = slot;
                }
            }
            if (there != null) {
                held.add(there.position);
                r.applied.put(w.id, a.as(CONFIRMED, there.position));
                r.messages.add(new Message(w.id, CONFIRMED, "the watch's list already shows " + what
                        + " switched on in slot " + there.position, false));
                continue;
            }
            Slot target = firstFree(slots);
            final Slot lender = target == null ? lastSpent(slots, held) : null;
            if (target == null) {
                target = lender;
            }
            if (target == null) {
                r.waiting.add(new Message(w.id, "no-slot", "the watch has no unused alarm slot for " + what
                        + " and no switched-off one-time alarm to lend one", true));
                continue;
            }
            final Slot set = new Slot(target.position, false, false, true, hour, minute, w.repetition, w.title);
            slots.put(set.position, set);
            r.write.put(set.position, set);
            held.add(set.position);
            r.applied.put(w.id, new Applied(w.id, w.fingerprint(), SENT, set.position, hour, minute, w.repetition,
                    w.title, w.atMillis, lender));
            r.messages.add(new Message(w.id, SENT, "sending " + what + " to slot " + set.position + (lender == null ? ""
                    : " in place of the switched-off " + text(lender) + ", which comes back when this alarm is over"), false));
        }
        return r;
    }

    /** Takes this app's alarm out of the slot: the lender's alarm comes back, or the slot is unused again. */
    private static String giveBack(final TreeMap<Integer, Slot> slots, final int position, final Applied a, final Result r) {
        final Slot back = a.lender == null ? Slot.free(position)
                : new Slot(position, false, false, false, a.lender.hour, a.lender.minute, a.lender.repetition, a.lender.title);
        slots.put(position, back);
        r.write.put(position, back);
        return a.lender == null ? "" : "; slot " + position + " holds the switched-off " + text(a.lender) + " again";
    }

    /**
     * The watch dropped this app's alarm by itself: a lender's alarm comes back into an unused slot, if there is
     * one. Not necessarily the recorded slot: a watch that sorts its alarms numbers them anew.
     */
    private static String giveBackIfEmpty(final TreeMap<Integer, Slot> slots, final Applied a, final Result r) {
        final Slot unused = a.lender == null ? null : firstFree(slots);
        return unused == null ? "" : giveBack(slots, unused.position, a, r);
    }

    /** The last slot with a switched-off one-time alarm that is not this app's: a spent alarm. */
    @Nullable
    private static Slot lastSpent(final TreeMap<Integer, Slot> slots, final Set<Integer> held) {
        for (final Slot slot : slots.descendingMap().values()) {
            if (!slot.reserved && !slot.unused && !slot.enabled && slot.repetition == 0 && !held.contains(slot.position)) {
                return slot;
            }
        }
        return null;
    }

    private static String text(final Slot slot) {
        return time(slot.hour, slot.minute) + " " + days(slot.repetition) + " \"" + slot.title + "\"";
    }

    /**
     * Whether a look at the watch's alarm list could change anything now: something to set, to take off, to
     * confirm, or an alarm whose time has passed and whose slot may be free again.
     */
    static boolean due(final List<Wanted> wanted, final Map<String, Applied> applied, final long now, final ZoneId zone) {
        final Map<String, Wanted> wantedById = byId(wanted);
        for (final Applied a : applied.values()) {
            final Wanted w = wantedById.get(a.id);
            if (w == null || !w.fingerprint().equals(a.fingerprint)) {
                return true;
            }
            if (a.holdsSlot() && (SENT.equals(a.state) || (a.atMillis != 0 && a.atMillis <= now))) {
                return true;
            }
        }
        for (final Wanted w : wanted) {
            if (applied.containsKey(w.id)) {
                continue;  // same fingerprint: looked at above
            }
            if (w.atMillis == 0 || w.atMillis <= now) {
                return true;
            }
            final ZonedDateTime at = Instant.ofEpochMilli(w.atMillis).atZone(zone);
            if (nextRing(at.getHour(), at.getMinute(), now, zone) == w.atMillis) {
                return true;
            }
        }
        return false;
    }

    /**
     * The next moment at which a watch in this zone shows hour:minute; -1 during that very minute: whether a watch
     * given the alarm then rings at once or a day later is not known, so no moment is promised.
     */
    static long nextRing(final int hour, final int minute, final long now, final ZoneId zone) {
        final ZonedDateTime current = Instant.ofEpochMilli(now).atZone(zone);
        final ZonedDateTime today = current.withHour(hour).withMinute(minute).withSecond(0).withNano(0);
        if (today.isAfter(current)) {
            return today.toInstant().toEpochMilli();
        }
        if (current.isBefore(today.plusMinutes(1))) {
            return -1;
        }
        return today.plusDays(1).toInstant().toEpochMilli();
    }

    private static Map<String, Wanted> byId(final List<Wanted> wanted) {
        final Map<String, Wanted> wantedById = new LinkedHashMap<>();
        for (final Wanted w : wanted) {
            wantedById.put(w.id, w);
        }
        return wantedById;
    }

    /**
     * The slot that holds what was put there: the recorded one, or another one with the same alarm (a watch may
     * renumber its alarms when one is deleted).
     */
    @Nullable
    private static Slot find(final TreeMap<Integer, Slot> slots, final Applied a) {
        final Slot recorded = slots.get(a.position);
        if (recorded != null && holds(recorded, a)) {
            return recorded;
        }
        for (final Slot slot : slots.values()) {
            if (holds(slot, a)) {
                return slot;
            }
        }
        return null;
    }

    private static boolean holds(final Slot slot, final Applied a) {
        if (slot.reserved || slot.unused || slot.hour != a.hour || slot.minute != a.minute || slot.repetition != a.repetition) {
            return false;
        }
        final String shown = slot.title.trim();
        return shown.equals(a.title) || (!shown.isEmpty() && a.title.startsWith(shown));  // a watch may cut a long title
    }

    @Nullable
    private static Slot firstFree(final TreeMap<Integer, Slot> slots) {
        for (final Slot slot : slots.values()) {
            if (slot.unused && !slot.reserved) {
                return slot;
            }
        }
        return null;
    }

    static String time(final int hour, final int minute) {
        return String.format(Locale.ROOT, "%02d:%02d", hour, minute);
    }

    static String days(final int repetition) {
        if (repetition == 0) {
            return "once";
        }
        final StringBuilder out = new StringBuilder();
        for (int day = 0; day < DAYS.size(); day++) {
            if ((repetition & (1 << day)) != 0) {
                out.append(out.length() == 0 ? "" : ",").append(DAYS.get(day));
            }
        }
        return out.toString();
    }

    static String appliedToJson(final Map<String, Applied> applied) throws JSONException {
        final JSONObject out = new JSONObject();
        for (final Applied a : applied.values()) {
            final JSONObject o = new JSONObject()
                    .put("fingerprint", a.fingerprint)
                    .put("state", a.state)
                    .put("position", a.position)
                    .put("hour", a.hour)
                    .put("minute", a.minute)
                    .put("repetition", a.repetition)
                    .put("title", a.title)
                    .put("at", a.atMillis);
            if (a.lender != null) {
                o.put("lender", new JSONObject()
                        .put("hour", a.lender.hour)
                        .put("minute", a.lender.minute)
                        .put("repetition", a.lender.repetition)
                        .put("title", a.lender.title));
            }
            out.put(a.id, o);
        }
        return out.toString();
    }

    static Map<String, Applied> appliedFromJson(final String json) throws JSONException {
        final Map<String, Applied> applied = new LinkedHashMap<>();
        if (json.isEmpty()) {
            return applied;
        }
        final JSONObject in = new JSONObject(json);
        for (final Iterator<String> ids = in.keys(); ids.hasNext(); ) {
            final String id = ids.next();
            final JSONObject o = in.getJSONObject(id);
            final JSONObject l = o.optJSONObject("lender");
            final int position = o.getInt("position");
            applied.put(id, new Applied(id, o.getString("fingerprint"), o.getString("state"), position,
                    o.getInt("hour"), o.getInt("minute"), o.getInt("repetition"), o.getString("title"), o.getLong("at"),
                    l == null ? null : new Slot(position, false, false, false, l.getInt("hour"), l.getInt("minute"),
                            l.getInt("repetition"), l.getString("title"))));
        }
        return applied;
    }
}
