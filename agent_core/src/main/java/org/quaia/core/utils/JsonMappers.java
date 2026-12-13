// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.deser.std.NumberDeserializers;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_FLOAT;
import static com.fasterxml.jackson.databind.DeserializationFeature.ACCEPT_FLOAT_AS_INT;
import static com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;
import static com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;
import static org.quaia.core.utils.IsoTimestamps.isoUtc;

/**
 * The shared Jackson mappers of every module, configured here once and never reconfigured by a user, which derives a reader or writer
 * for a different setting; the records the project exchanges and stores are written in camelCase, with null fields, a whole number
 * written as a float read as an integer and a fractional one refused, and an unknown field ignored except in a caller's data.
 */
public final class JsonMappers {
    /** Jackson's default mapper, for the formats of other systems. */
    public static final ObjectMapper PLAIN = new ObjectMapper();
    /** The default mapper that also converts {@code java.time} values, writing them as ISO-8601 text. */
    public static final ObjectMapper WITH_TIME = new ObjectMapper().registerModule(new JavaTimeModule()).disable(WRITE_DATES_AS_TIMESTAMPS);
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(FAIL_ON_UNKNOWN_PROPERTIES, false)
            .configure(ACCEPT_FLOAT_AS_INT, false)
            .registerModule(valueModule());
    private static final ObjectMapper STRICT_MAPPER = MAPPER.copy().configure(FAIL_ON_UNKNOWN_PROPERTIES, true);
    private static final ObjectMapper DATA_WRITER = MAPPER.copy().setDefaultPropertyInclusion(NON_NULL);
    private static final ObjectMapper REQUEST_READER = textOnlyFromStrings(MAPPER.copy());
    private static final TypeReference<Map<String, Object>> DATA_TYPE = new TypeReference<>() {
    };

    private JsonMappers() {
    }

    /** Returns the record as the JSON object an A2A data part carries, without its null fields. */
    public static @NotNull Map<String, Object> toData(@NotNull Object value) {
        return toMap(DATA_WRITER, value);
    }

    /** Returns the record as a JSON object, its null fields included, e.g. the payload of a stored record. */
    public static @NotNull Map<String, Object> toFields(@NotNull Object value) {
        return toMap(MAPPER, value);
    }

    /**
     * Reads the JSON data a caller sent, e.g. as the data part of an A2A message, into the given record, rejecting unknown fields.
     *
     * @throws IllegalArgumentException with the reason, the record's own one included, when the data does not match the record
     */
    public static <T> @NotNull T fromData(@NotNull Object data, @NotNull Class<T> type) {
        return readData(STRICT_MAPPER, data, type);
    }

    public static @NotNull String toJson(@NotNull Object value) {
        return write(MAPPER, value);
    }

    public static @NotNull String toJsonWithoutNulls(@NotNull Object value) {
        return write(DATA_WRITER, value);
    }

    /**
     * Reads the JSON into the given record.
     *
     * @throws IllegalArgumentException when the JSON is malformed, the JSON {@code null} or does not match the record
     */
    public static <T> @NotNull T fromJson(@NotNull String json, @NotNull Class<T> type) {
        return read(MAPPER, json, type);
    }

    /**
     * Reads the JSON into the given generic type, e.g. a map of records.
     *
     * @throws IllegalArgumentException when the JSON is malformed, the JSON {@code null} or does not match the type
     */
    public static <T> @NotNull T fromJson(@NotNull String json, @NotNull TypeReference<T> type) {
        return read(MAPPER, json, type);
    }

    /**
     * Reads the body of an HTTP request into the given record as {@link #fromJson(String, Class)} does, except that a number or a boolean
     * where the record expects text is refused, and so is the JSON {@code null}.
     *
     * @throws IllegalArgumentException whose message is the reason to answer the caller with, when the body is malformed, no JSON object
     *                                  or does not match the record
     */
    public static <T> @NotNull T fromRequestBody(@NotNull String body, @NotNull Class<T> type) {
        return readRequestBody(REQUEST_READER, body, type);
    }

    private static Map<String, Object> toMap(ObjectMapper mapper, Object value) {
        return mapper.convertValue(value, DATA_TYPE);
    }

    private static <T> T readData(ObjectMapper mapper, Object data, Class<T> type) {
        try {
            return mapper.convertValue(data, type);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(reasonOf(e), e);
        }
    }

    private static String write(ObjectMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize %s to JSON".formatted(value.getClass().getSimpleName()), e);
        }
    }

    private static <T> T read(ObjectMapper mapper, String json, Class<T> type) {
        T value;
        try {
            value = mapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid %s JSON: %s".formatted(type.getSimpleName(), e.getOriginalMessage()), e);
        }
        return requireValue(value, type.getSimpleName());
    }

    private static <T> T read(ObjectMapper mapper, String json, TypeReference<T> type) {
        T value;
        try {
            value = mapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid %s JSON: %s".formatted(type.getType().getTypeName(), e.getOriginalMessage()), e);
        }
        return requireValue(value, type.getType().getTypeName());
    }

    private static <T> T readRequestBody(ObjectMapper mapper, String body, Class<T> type) {
        T request;
        try {
            request = mapper.readValue(body, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(reasonOf(e), e);
        }
        if (request == null) {
            throw new IllegalArgumentException("The body must be a JSON object");
        }
        return request;
    }

    // A record that validates its components fails inside Jackson's mapping, whose message would hide the record's own reason, and
    // that reason may carry a cause of its own, e.g. the regex error behind an invalid pattern.
    private static String reasonOf(Exception failure) {
        var reason = failure instanceof JsonProcessingException json ? json.getOriginalMessage() : failure.getMessage();
        for (var cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (!(cause instanceof JsonProcessingException json)) {
                return String.valueOf(cause.getMessage());
            }
            reason = json.getOriginalMessage();
        }
        return reason;
    }

    // Jackson reads a root JSON null as no value at all, except into a JsonNode, which becomes a NullNode.
    private static <T> T requireValue(@Nullable T value, String typeName) {
        if (value == null) {
            throw new IllegalArgumentException("Invalid %s JSON: the value is null".formatted(typeName));
        }
        return value;
    }

    private static ObjectMapper textOnlyFromStrings(ObjectMapper mapper) {
        var textual = mapper.coercionConfigFor(LogicalType.Textual);
        for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)) {
            textual.setCoercion(shape, CoercionAction.Fail);
        }
        return mapper;
    }

    private static SimpleModule valueModule() {
        return new SimpleModule()
                .addDeserializer(long.class, new WholeNumberDeserializer<>(long.class, Long.class, BigDecimal::longValueExact))
                .addDeserializer(Long.class, new WholeNumberDeserializer<>(Long.class, Long.class, BigDecimal::longValueExact))
                .addDeserializer(int.class, new WholeNumberDeserializer<>(int.class, Integer.class, BigDecimal::intValueExact))
                .addDeserializer(Integer.class, new WholeNumberDeserializer<>(Integer.class, Integer.class, BigDecimal::intValueExact))
                .addSerializer(Instant.class, new InstantSerializer())
                .addDeserializer(Instant.class, new InstantDeserializer());
    }

    private static final class InstantSerializer extends StdSerializer<Instant> {
        private InstantSerializer() {
            super(Instant.class);
        }

        @Override
        public void serialize(Instant value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            generator.writeString(isoUtc(value));
        }
    }

    /** Reads an ISO-8601 time with its offset, as {@link IsoTimestamps#isoUtc(Instant)} writes it. */
    private static final class InstantDeserializer extends StdDeserializer<Instant> {
        private InstantDeserializer() {
            super(Instant.class);
        }

        @Override
        public Instant deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            var text = parser.getValueAsString();
            if (text == null) {
                return (Instant) context.handleUnexpectedToken(Instant.class, parser);
            }
            try {
                return OffsetDateTime.parse(text, ISO_OFFSET_DATE_TIME).toInstant();
            } catch (DateTimeParseException _) {
                return (Instant) context.handleWeirdStringValue(Instant.class, text, "an ISO-8601 time with its offset is expected");
            }
        }
    }

    // A2A data parts travel as protobuf Structs, which carry every number as a float, so a count arrives as 3.0.
    private static final class WholeNumberDeserializer<T extends Number> extends StdDeserializer<T> {
        private final Class<T> boxedType;
        private final JsonDeserializer<?> standard;
        private final Function<BigDecimal, T> exactValue;

        private WholeNumberDeserializer(Class<T> rawType, Class<T> boxedType, Function<BigDecimal, T> exactValue) {
            super(rawType);
            this.boxedType = boxedType;
            this.standard = NumberDeserializers.find(rawType, rawType.getName());
            this.exactValue = exactValue;
        }

        @Override
        public T deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(VALUE_NUMBER_FLOAT)) {
                return boxedType.cast(standard.deserialize(parser, context));
            }
            var value = parser.getDecimalValue();
            try {
                return exactValue.apply(value);
            } catch (ArithmeticException _) {
                return boxedType.cast(context.handleWeirdNumberValue(handledType(), value, "a whole number is expected"));
            }
        }

        @Override
        public T getNullValue(DeserializationContext context) throws JsonMappingException {
            return boxedType.cast(standard.getNullValue(context));
        }
    }
}
