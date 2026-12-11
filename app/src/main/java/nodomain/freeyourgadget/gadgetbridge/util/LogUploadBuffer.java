/*  Copyright (C) 2026 Tom Doerr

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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The lines {@link PostgresLogUploader} has captured but not yet sent. Bounded FIFO: when it is full, the
 * oldest line makes room and is counted as dropped, so a phone that cannot reach the database for days
 * keeps its newest lines and a fixed memory use.
 */
final class LogUploadBuffer {
    static final class Line {
        final long seq;
        final long timestampMillis;
        final String level;
        final String logger;
        final String thread;
        final String message;

        Line(final long seq, final long timestampMillis, final String level, final String logger,
             final String thread, final String message) {
            this.seq = seq;
            this.timestampMillis = timestampMillis;
            this.level = level;
            this.logger = logger;
            this.thread = thread;
            this.message = message;
        }
    }

    /**
     * Collapses consecutive identical lines: the first is kept, the rest are only counted. One scan logs the
     * same warning thousands of times; uploaded one by one they would push everything else out of the buffer.
     */
    static final class RepeatCounter {
        private String lastKey;
        private long repeats;

        /**
         * @return -1 when this line repeats the one before it (drop it); otherwise how often the line before
         * it was repeated after its first copy (0 = never), which the caller reports before the new line.
         */
        synchronized long offer(final String key) {
            if (key.equals(lastKey)) {
                repeats++;
                return -1;
            }
            final long repeated = repeats;
            lastKey = key;
            repeats = 0;
            return repeated;
        }
    }

    private final ArrayDeque<Line> lines = new ArrayDeque<>();
    private final int capacity;
    private long dropped = 0;

    LogUploadBuffer(final int capacity) {
        this.capacity = capacity;
    }

    synchronized void add(final Line line) {
        if (lines.size() >= capacity) {
            lines.removeFirst();
            dropped++;
        }
        lines.addLast(line);
    }

    /** The oldest {@code max} lines; they stay buffered until {@link #removeThrough} confirms them sent. */
    synchronized List<Line> peek(final int max) {
        final List<Line> head = new ArrayList<>(Math.min(max, lines.size()));
        for (final Line line : lines) {
            if (head.size() >= max) {
                break;
            }
            head.add(line);
        }
        return head;
    }

    /** Removes the lines up to and including {@code seq}; lines dropped meanwhile are already gone. */
    synchronized void removeThrough(final long seq) {
        while (!lines.isEmpty() && lines.peekFirst().seq <= seq) {
            lines.removeFirst();
        }
    }

    /** How many lines were dropped since the last call. */
    synchronized long takeDropped() {
        final long count = dropped;
        dropped = 0;
        return count;
    }

    synchronized void clear() {
        lines.clear();
        dropped = 0;
    }

    synchronized boolean isEmpty() {
        return lines.isEmpty();
    }

    synchronized int size() {
        return lines.size();
    }
}
