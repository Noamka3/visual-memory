package dev.visualmemory.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import org.springframework.boot.test.system.CapturedOutput;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * What a test captured from the log, read as the ECS JSON objects the application writes, one per
 * line (logging.structured.format.console=ecs).
 *
 * <p>What must be logged is checked against the parsed fields: {@link #events()}, {@link #messages()}.
 * What must never be logged is checked against {@link #text()}, which holds the output exactly as
 * written followed by every string value decoded from it: a value escaped inside a JSON string (a
 * quote, a tab, a line break) is found as well as text written outside the log.
 */
public final class LogEvents {

    /** The shape of a server-generated request identifier: a random (version 4) UUID. */
    public static final Pattern REQUEST_ID =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String raw;
    private final List<Event> events;
    private final List<String> otherLines;
    private final String decoded;

    private LogEvents(String raw) {
        this.raw = raw;
        List<Event> parsed = new ArrayList<>();
        List<String> other = new ArrayList<>();
        StringBuilder values = new StringBuilder();
        // Only line feeds end a line: the JSON writer leaves U+2028 and U+2029 unescaped, and
        // splitting on them would cut an event in two.
        for (String line : raw.split("\r?\n")) {
            JsonNode json = parse(line);
            if (json != null) {
                collectStrings(json, values);
            }
            if (json != null && json.at("/log/level").isString()) {
                parsed.add(new Event(json));
            } else if (!line.isBlank()) {
                other.add(line);
            }
        }
        this.events = List.copyOf(parsed);
        this.otherLines = List.copyOf(other);
        this.decoded = values.toString();
    }

    public static LogEvents of(CapturedOutput output) {
        return new LogEvents(output.getAll());
    }

    /**
     * What was captured from this position on: the length of the output when the test started
     * leaves out what was written before it, such as a Spring context starting.
     */
    public static LogEvents of(CapturedOutput output, int from) {
        return new LogEvents(output.getAll().substring(from));
    }

    /** Every log event, in the order it was written. */
    public List<Event> events() {
        return events;
    }

    /** The events written at this level, such as "ERROR". */
    public List<Event> atLevel(String level) {
        return events.stream().filter(event -> level.equals(event.level())).toList();
    }

    /** The events written by this class's logger. */
    public List<Event> from(Class<?> logger) {
        return events.stream().filter(event -> logger.getName().equals(event.logger())).toList();
    }

    /** The lines that are not log events, such as what the JVM or a library writes directly. */
    public List<String> otherLines() {
        return otherLines;
    }

    /** The message of every event, one per line. */
    public String messages() {
        return String.join("\n", events.stream().map(Event::message).toList());
    }

    /** How many events have a message containing this text. */
    public long countMessages(String part) {
        return events.stream().filter(event -> event.message().contains(part)).count();
    }

    /** The captured output as written, then every string value decoded from its JSON lines. */
    public String text() {
        return raw + "\n" + decoded;
    }

    private static JsonNode parse(String line) {
        if (!line.startsWith("{")) {
            return null;
        }
        try {
            JsonNode json = JSON.readTree(line);
            return json.isObject() ? json : null;
        } catch (JacksonException notJson) {
            return null;
        }
    }

    private static void collectStrings(JsonNode node, StringBuilder values) {
        if (node.isString()) {
            values.append(node.stringValue()).append('\n');
        }
        for (JsonNode child : node.values()) {
            collectStrings(child, values);
        }
    }

    /** One log event; {@link #field} reads any other ECS field by its dotted name. */
    public record Event(JsonNode json) {

        public String level() {
            return field("log.level");
        }

        public String logger() {
            return field("log.logger");
        }

        public String message() {
            return Objects.requireNonNullElse(field("message"), "");
        }

        /** The server-generated request identifier, or null for an event outside a request. */
        public String requestId() {
            return field("http.request.id");
        }

        /** A string field by its dotted ECS name, such as "error.stack_trace"; null if absent. */
        public String field(String name) {
            JsonNode value = json.at("/" + name.replace('.', '/'));
            return value.isString() ? value.stringValue() : null;
        }
    }
}
