package com.goodspb.piji.examples.http;

import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.schema.Schema;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.Locale;
import tools.jackson.databind.JsonNode;

/** Tells the current time in a time zone. It reads nothing and changes nothing, so it is safe to serve. */
final class CurrentTimeTool implements AgentTool {

    /** The tool's name. */
    static final String NAME = "current_time";

    private static final JsonNode PARAMETERS = Schema.object()
            .prop("timezone", Schema.string().desc("An IANA time zone such as Asia/Tokyo; UTC when left out"))
            .build();
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Clock clock;

    /**
     * Creates the tool.
     *
     * @param clock the clock to read
     */
    CurrentTimeTool(Clock clock) {
        this.clock = clock;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String label() {
        return "Current time";
    }

    @Override
    public String description() {
        return "Get the current date and time in a time zone.";
    }

    @Override
    public JsonNode parameters() {
        return PARAMETERS;
    }

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
        String zoneName = args.path("timezone").asString("UTC").strip();
        ZoneId zone;
        try {
            zone = ZoneId.of(zoneName.isEmpty() ? "UTC" : zoneName);
        } catch (DateTimeException e) {
            return ToolResult.error("Unknown time zone: " + zoneName + ". Use an IANA name such as Europe/Paris.");
        }
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(zone));
        return ToolResult.text(FORMAT.format(now) + " " + now.getDayOfWeek().getDisplayName(TextStyle.FULL,
                Locale.ENGLISH) + " (" + zone.getId() + ", UTC" + now.getOffset().getId().replace("Z", "+00:00")
                + ")");
    }
}
