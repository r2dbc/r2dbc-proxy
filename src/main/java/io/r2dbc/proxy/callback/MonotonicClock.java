/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.r2dbc.proxy.callback;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Monotonic {@link Clock} for measuring elapsed time, based on {@link System#nanoTime()}.
 * <p>
 * {@link #instant()} returns the time this clock was created plus the time elapsed since then.
 * Unlike {@link Clock#systemUTC()}, it never jumps forward or backward when the system time
 * is changed (e.g. by NTP), so durations between two instants are always accurate.
 * <p>
 * Because it does not follow changes to the system time, the returned instant can slowly
 * differ from the actual current time. Use it to calculate durations, not as a timestamp.
 *
 * @author Tadaya Tsuyukubo
 * @since 1.1.8
 */
final class MonotonicClock extends Clock {

    private final ZoneId zone;

    private final Instant baseInstant;

    private final long baseNanos;

    MonotonicClock() {
        this(ZoneOffset.UTC, Instant.now(), System.nanoTime());
    }

    private MonotonicClock(ZoneId zone, Instant baseInstant, long baseNanos) {
        this.zone = zone;
        this.baseInstant = baseInstant;
        this.baseNanos = baseNanos;
    }

    @Override
    public ZoneId getZone() {
        return this.zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        if (this.zone.equals(zone)) {
            return this;
        }
        // share the same base to stay on the same timeline
        return new MonotonicClock(zone, this.baseInstant, this.baseNanos);
    }

    @Override
    public Instant instant() {
        return this.baseInstant.plusNanos(System.nanoTime() - this.baseNanos);
    }

}
