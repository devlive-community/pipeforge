/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.metrics;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;
import org.devlive.pipeforge.api.annotation.Evolving;

/**
 * Where a plugin registers metrics of its own, such as {@code charsetReplacements} or {@code
 * apiCalls}. The engine sums each counter over the parallel instances of the node and shows it
 * with the node's metrics. Asking twice for one name gives the same counter.
 *
 * <pre>
 * Counter replaced = context.metricGroup().counter("charsetReplacements");
 * ...
 * replaced.inc();
 * </pre>
 */
@Evolving
public interface MetricGroup {

    /** Names are lower camel case: a lower case letter, then letters and digits. */
    Pattern NAME = Pattern.compile("[a-z][A-Za-z0-9]{0,63}");

    /**
     * The counter called {@code name}.
     *
     * @throws IllegalArgumentException when the name is not lower camel case
     */
    Counter counter(String name);

    /** A group that counts but reports to no one: for engines and tests without plugin metrics. */
    static MetricGroup unregistered() {
        return new Local();
    }

    /** Checks a name; {@code name} itself when it is valid. */
    static String checked(String name) {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "a metric name is lower camel case, such as charsetReplacements, not '" + name + "'");
        }
        return name;
    }

    /** Counters in memory, by name. */
    class Local implements MetricGroup {
        private final ConcurrentHashMap<String, Adder> counters = new ConcurrentHashMap<>();

        @Override
        public Counter counter(String name) {
            return counters.computeIfAbsent(checked(name), n -> new Adder());
        }

        /** The counts by name, in no order. */
        public java.util.Map<String, Long> counts() {
            java.util.Map<String, Long> counts = new java.util.HashMap<>();
            counters.forEach((name, counter) -> counts.put(name, counter.count()));
            return counts;
        }

        private static final class Adder implements Counter {
            private final LongAdder sum = new LongAdder();

            @Override
            public void inc(long n) {
                if (n < 0) {
                    throw new IllegalArgumentException("a counter only goes up: " + n);
                }
                sum.add(n);
            }

            @Override
            public long count() {
                return sum.sum();
            }
        }
    }
}
