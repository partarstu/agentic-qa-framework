// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.jetbrains.annotations.NotNull;

import java.time.Instant;
import java.util.List;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY;
import static org.quaia.core.utils.IsoTimestamps.isoUtc;

/** A filter of the points of a vector collection: every {@code must} condition holds and no {@code mustNot} condition does. */
@JsonInclude(NON_EMPTY)
public record VectorFilter(@NotNull List<? extends Condition> must, @JsonProperty("must_not") @NotNull List<FieldCondition> mustNot) {

    public VectorFilter {
        must = List.copyOf(must);
        mustNot = List.copyOf(mustNot);
    }

    /** A condition a point has to meet. */
    public sealed interface Condition permits FieldCondition, HasId, RangeCondition {
    }

    /** A condition on one payload field. */
    public record FieldCondition(@NotNull String key, @NotNull Match match) implements Condition {
    }

    /** A condition on the date-time a payload field holds. */
    public record RangeCondition(@NotNull String key, @NotNull DatetimeRange range) implements Condition {

        /** The field holds a date-time before the given time. */
        public static @NotNull RangeCondition before(@NotNull String key, @NotNull Instant time) {
            return new RangeCondition(key, new DatetimeRange(isoUtc(time)));
        }
    }

    /** The date-times before {@code lt}, in ISO-8601 form. */
    public record DatetimeRange(@NotNull String lt) {
    }

    /** The point has one of these ids. */
    public record HasId(@JsonProperty("has_id") @NotNull List<PointId> ids) implements Condition {
        public HasId {
            ids = List.copyOf(ids);
        }
    }

    /** How a payload field is matched. */
    public sealed interface Match permits MatchValue, MatchAny {
    }

    /** The field holds exactly this value. */
    public record MatchValue(@NotNull String value) implements Match {
    }

    /** The field holds one of these values. */
    public record MatchAny(@NotNull List<String> any) implements Match {
        public MatchAny {
            any = List.copyOf(any);
        }
    }
}
