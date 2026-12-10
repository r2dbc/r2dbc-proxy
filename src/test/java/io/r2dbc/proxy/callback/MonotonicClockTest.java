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

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test for {@link MonotonicClock}.
 *
 * @author Tadaya Tsuyukubo
 */
class MonotonicClockTest {

    @Test
    void instantIsMonotonic() {
        MonotonicClock clock = new MonotonicClock();
        Instant previous = clock.instant();
        for (int i = 0; i < 10_000; i++) {
            Instant current = clock.instant();
            assertThat(current).isAfterOrEqualTo(previous);
            previous = current;
        }
    }

    @Test
    void instantAdvances() throws Exception {
        MonotonicClock clock = new MonotonicClock();
        Instant start = clock.instant();
        Thread.sleep(10);
        assertThat(Duration.between(start, clock.instant())).isGreaterThanOrEqualTo(Duration.ofMillis(10));
    }

    @Test
    void zone() {
        MonotonicClock clock = new MonotonicClock();
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        ZoneId pst = ZoneId.of("America/Los_Angeles");
        assertThat(clock.withZone(pst).getZone()).isEqualTo(pst);
        assertThat(clock.withZone(ZoneOffset.UTC)).isSameAs(clock);
    }

    @Test
    void withZoneSharesTimeline() {
        MonotonicClock clock = new MonotonicClock();
        Clock other = clock.withZone(ZoneId.of("America/Los_Angeles"));
        Instant a = clock.instant();
        Instant b = other.instant();
        assertThat(b).isAfterOrEqualTo(a);
        assertThat(Duration.between(a, b)).isLessThan(Duration.ofSeconds(1));
    }

}
