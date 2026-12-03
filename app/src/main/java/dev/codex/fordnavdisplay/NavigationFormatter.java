package dev.codex.fordnavdisplay;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared provider-neutral formatter for Ford's two AVRCP text fields. */
final class NavigationFormatter {
    static final int MAX_FIELD_CHARS = 19;

    private static final Pattern TURN_PATTERN = Pattern.compile(
            "(?i)\\b(u[ -]?turn|turn|left|right|keep|bear|merge|continue|straight|head|proceed|follow|toward|towards|take|exit|roundabout|ramp)\\b");
    private static final Pattern DISTANCE_PATTERN = Pattern.compile(
            "(?i)(\\d+(?:[.,]\\d+)?)\\s*(miles?|mi|feet|foot|ft|kilometers?|kilometres?|km|meters?|metres?|m)\\b");
    private static final Pattern EXIT_PATTERN = Pattern.compile(
            "(?i)\\b(?:take\\s+(?:the\\s+)?exit|exit|take\\s+the)\\s*(?:number\\s*|#)?(\\d+[a-z]?)\\b");

    private NavigationFormatter() { }

    static boolean hasTurnAndDistance(String value) {
        return TURN_PATTERN.matcher(value).find() && DISTANCE_PATTERN.matcher(value).find();
    }

    static boolean hasInstruction(String value) {
        return value != null && TURN_PATTERN.matcher(value).find();
    }

    static boolean isRouteComplete(String value) {
        if (value == null) return false;
        // Vela Maps posts a standalone "Arrived" notification, with no
        // "at destination" suffix. Treat that as completion so the last turn
        // does not remain on the display until Android later removes the card.
        if (Pattern.compile("(?i)^\\s*arrived[.!]?\\s*$").matcher(value).matches()) return true;
        return Pattern.compile("(?i)\\b(?:you(?:'ve| have)? arrived|arrived at (?:your )?destination|destination reached|you are at (?:your )?destination|route (?:is )?(?:complete|completed|finished)|trip (?:is )?(?:complete|completed|finished))\\b")
                .matcher(value).find();
    }

    /** Returns {line1, line2}; it never invents a distance or uses an overflow marker. */
    static String[] format(String title, String text, String bigText) {
        String[] fields = new String[]{clean(title), clean(text), clean(bigText)};
        String instruction = firstInstruction(fields);
        String exit = findExit(instruction);
        String direction = normalizeDirection(instruction, exit);
        String distance = findInstructionDistance(fields, instruction);
        String road = findRoad(fields, instruction);

        String line2 = road;
        if (line2.isEmpty() && !exit.isEmpty()) {
            line2 = exit;
            // Keep the exit identifier on line 2, and leave its arrow (if any)
            // with the distance on line 1 instead of repeating "EXIT 18".
            if (direction.startsWith(exit)) direction = direction.substring(exit.length()).trim();
        }
        String line1 = joinNonEmpty(distance, direction);
        if (line1.isEmpty()) line1 = road.isEmpty() ? "NAV ACTIVE" : "NEXT";
        if (line2.isEmpty()) line2 = "NO ROAD INFO";
        return new String[]{fitRadioField(line1), fitRadioField(line2)};
    }

    /** Adds a right-aligned numeric speed field without exceeding Ford's 19-cell row. */
    static String withSpeed(String instruction, String speedMph) {
        String left = fitRadioField(instruction == null ? "" : instruction);
        if (speedMph == null || !speedMph.matches("\\d{1,3}")) return left;
        String speed = speedMph;
        int speedStart = MAX_FIELD_CHARS - speed.length();
        if (left.length() + 1 <= speedStart) {
            return left + repeat(' ', speedStart - left.length()) + speed;
        }

        String separator = " | ";
        int leftLimit = MAX_FIELD_CHARS - speed.length() - separator.length();
        String clipped;
        Matcher arrow = Pattern.compile("\\s+([<>^v])$").matcher(left);
        if (arrow.find() && leftLimit >= 2) {
            String prefix = fitRadioField(left.substring(0, arrow.start()), leftLimit - 2);
            clipped = prefix.isEmpty() ? arrow.group(1) : prefix + " " + arrow.group(1);
        } else if (left.endsWith("U-TURN") && leftLimit >= 6) {
            clipped = "U-TURN";
        } else {
            clipped = fitRadioField(left, leftLimit);
        }
        String prefix = clipped + separator;
        return prefix + repeat(' ', Math.max(0, MAX_FIELD_CHARS - prefix.length() - speed.length())) + speed;
    }

    /** Pads a short no-route artist to the right edge of Ford's 19-cell row. */
    static String rightAlign(String value) {
        String field = fitRadioField(value == null ? "" : value);
        return repeat(' ', Math.max(0, MAX_FIELD_CHARS - field.length())) + field;
    }

    private static String clean(String value) {
        if (value == null) return "";
        return normalizeSpaces(value.replace('\n', ' ').replace('\r', ' '));
    }

    private static String firstInstruction(String[] fields) {
        for (String value : fields) if (TURN_PATTERN.matcher(value).find()) return value;
        return "";
    }

    private static String findExit(String instruction) {
        Matcher matcher = EXIT_PATTERN.matcher(instruction);
        if (matcher.find()) return "EXIT " + matcher.group(1).toUpperCase(Locale.US);
        return Pattern.compile("(?i)\\bnext\\s+exit\\b").matcher(instruction).find() ? "NEXT EXIT" : "";
    }

    private static String normalizeDirection(String instruction, String exit) {
        if (instruction.isEmpty()) return "";
        if (Pattern.compile("(?i)\\bu[ -]?turn\\b").matcher(instruction).find()) return "U-TURN";
        boolean left = Pattern.compile("(?i)\\b(left|bear left)\\b").matcher(instruction).find();
        boolean right = Pattern.compile("(?i)\\b(right|bear right)\\b").matcher(instruction).find();
        if (!exit.isEmpty()) return exit + (left ? " <" : right ? " >" : "");
        if (Pattern.compile("(?i)\\bexit\\b").matcher(instruction).find()) return "EXIT" + (left ? " <" : right ? " >" : "");
        if (left) return "<";
        if (right) return ">";
        if (Pattern.compile("(?i)\\b(head|continue|straight|proceed|follow|toward|towards)\\b").matcher(instruction).find()) return "^";
        return "";
    }

    private static String findInstructionDistance(String[] fields, String instruction) {
        for (String value : fields) {
            Matcher matcher = DISTANCE_PATTERN.matcher(value);
            if (!matcher.find()) continue;
            boolean tiedToInstruction = TURN_PATTERN.matcher(value).find();
            boolean standalone = Pattern.compile("(?i)^\\s*(?:in\\s+)?\\d+(?:[.,]\\d+)?\\s*(?:miles?|mi|feet|foot|ft|kilometers?|kilometres?|km|meters?|metres?|m)\\s*[.!]?\\s*$").matcher(value).matches();
            if (!tiedToInstruction && !(standalone && !instruction.isEmpty())) continue;
            String number = matcher.group(1).replace(',', '.');
            String unit = matcher.group(2).toLowerCase(Locale.US);
            String normalizedUnit = unit.startsWith("mi") ? "MI"
                    : (unit.startsWith("ft") || unit.startsWith("fo") || unit.startsWith("fe")) ? "FT"
                    : (unit.startsWith("km") || unit.startsWith("kil")) ? "KM" : "M";
            return number + " " + normalizedUnit;
        }
        return "";
    }

    private static String findRoad(String[] fields, String instruction) {
        String extracted = roadAfterConnector(instruction);
        if (!extracted.isEmpty()) return normalizeRoad(extracted);
        for (String value : fields) {
            if (value.isEmpty() || value.equals(instruction) || TURN_PATTERN.matcher(value).find()) continue;
            if (DISTANCE_PATTERN.matcher(value).find() || Pattern.compile("(?i)\\b(arrive|min|minutes|hours)\\b").matcher(value).find()) continue;
            return normalizeRoad(value);
        }
        return "";
    }

    private static String roadAfterConnector(String instruction) {
        if (instruction.isEmpty()) return "";
        // Arrival-side wording is a maneuver, not a street name. In particular,
        // do not turn "destination is on the left" into the road "THE LEFT".
        if (Pattern.compile("(?i)\\b(?:your\\s+)?destination\\s+is\\s+on\\s+(?:the\\s+)?(?:left|right)\\b")
                .matcher(instruction).find()) return "";
        Matcher matcher = Pattern.compile("(?i)\\b(?:onto|on to|on|toward|towards|for)\\s+(.+)$").matcher(instruction);
        if (matcher.find()) return matcher.group(1).trim();
        matcher = Pattern.compile("(?i)\\bhead\\s+to\\s+(.+)$").matcher(instruction);
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    private static String normalizeRoad(String value) {
        String road = Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .replaceAll("(?i)^\\s*(?:onto|on to|toward|towards|for)\\s+", "")
                .replaceAll("[·•,;]+", " ").replaceAll("[^A-Za-z0-9#&'’ -]", " ")
                .replace('’', '\'').replaceAll("\\s+", " ").trim();
        road = road.replaceAll("(?i)\\binterstate\\s*(\\d+[A-Z]?)\\b", "I-$1")
                .replaceAll("(?i)\\bi\\s+(\\d+[A-Z]?)\\b", "I-$1")
                .replaceAll("(?i)\\bu\\s+s\\s+(?:highway|route)?\\s*(\\d+[A-Z]?)\\b", "US-$1")
                .replaceAll("(?i)\\bus\\s+(?:highway|route)\\s*(\\d+[A-Z]?)\\b", "US-$1")
                .replaceAll("(?i)\\bstate\\s+(?:road|route)\\s*(\\d+[A-Z]?)\\b", "SR-$1")
                .replaceAll("(?i)\\b(NORTHWEST)\\b", "NW").replaceAll("(?i)\\b(NORTHEAST)\\b", "NE")
                .replaceAll("(?i)\\b(SOUTHWEST)\\b", "SW").replaceAll("(?i)\\b(SOUTHEAST)\\b", "SE")
                .replaceAll("(?i)\\b(NORTHBOUND)\\b", "N").replaceAll("(?i)\\b(SOUTHBOUND)\\b", "S")
                .replaceAll("(?i)\\b(EASTBOUND)\\b", "E").replaceAll("(?i)\\b(WESTBOUND)\\b", "W")
                .replaceAll("(?i)\\b(NORTH)\\b", "N").replaceAll("(?i)\\b(SOUTH)\\b", "S")
                .replaceAll("(?i)\\b(EAST)\\b", "E").replaceAll("(?i)\\b(WEST)\\b", "W")
                .replaceAll("(?i)\\bSTREET\\b", "ST").replaceAll("(?i)\\bAVENUE\\b", "AVE")
                .replaceAll("(?i)\\bBOULEVARD\\b", "BLVD").replaceAll("(?i)\\bTERRACE\\b", "TER")
                .replaceAll("(?i)\\bDRIVE\\b", "DR").replaceAll("(?i)\\bROAD\\b", "RD")
                .replaceAll("(?i)\\bPARKWAY\\b", "PKWY").replaceAll("(?i)\\bLANE\\b", "LN")
                .replaceAll("(?i)\\bCOURT\\b", "CT").replaceAll("(?i)\\bCIRCLE\\b", "CIR")
                .replaceAll("(?i)\\bPLACE\\b", "PL").replaceAll("(?i)\\bHIGHWAY\\b", "HWY")
                .replaceAll("(?i)\\bTURNPIKE\\b", "TPKE").replaceAll("\\s+", " ").trim();
        if (road.matches("(?i)^(I-\\d+[A-Z]?|US-\\d+[A-Z]?|HWY\\s+\\d+[A-Z]?)\\s+(N|S|E|W)$")) {
            road = road.replaceAll("(?i)\\s+N$", " NORTH").replaceAll("(?i)\\s+S$", " SOUTH")
                    .replaceAll("(?i)\\s+E$", " EAST").replaceAll("(?i)\\s+W$", " WEST");
        }
        return road.toUpperCase(Locale.US);
    }

    private static String joinNonEmpty(String first, String second) {
        if (first.isEmpty()) return second;
        if (second.isEmpty()) return first;
        return first + " " + second;
    }

    private static final Pattern TRIP_HOURS = Pattern.compile("(?i)\\b(\\d+)\\s*(?:hrs?|hours?|h)\\b");
    private static final Pattern TRIP_MINUTES = Pattern.compile("(?i)\\b(\\d+)\\s*(?:mins?|minutes?)\\b");
    private static final Pattern TRIP_ARRIVAL = Pattern.compile("(?i)\\b(\\d{1,2}:\\d{2})\\s*([ap])\\.?\\s*m\\b\\.?|\\b(\\d{1,2}:\\d{2})\\b");

    /**
     * Ford's second display page (album + genre rows). Reads the trip summary maps put in the
     * notification body, e.g. Vela's "1 min · 900 ft · Arrive 6:52 PM". Returns {album, genre},
     * or null when no field looks like a trip summary. Pass body fields only, never the turn title.
     */
    static String[] tripLines(String... fields) {
        for (String field : fields) {
            if (field == null || field.isEmpty()) continue;
            Matcher hours = TRIP_HOURS.matcher(field);
            Matcher minutes = TRIP_MINUTES.matcher(field);
            boolean hasHours = hours.find(), hasMinutes = minutes.find();
            if (!hasHours && !hasMinutes) continue;
            Matcher arrival = TRIP_ARRIVAL.matcher(field);
            String arrive = "";
            if (arrival.find()) {
                arrive = arrival.group(1) != null
                        ? arrival.group(1) + " " + arrival.group(2).toUpperCase(Locale.US) + "M"
                        : arrival.group(3);
            }
            String distance = "";
            Matcher d = DISTANCE_PATTERN.matcher(field.replaceAll("(?i)\\b\\d+\\s*(?:mins?|minutes?)\\b", ""));
            if (d.find()) distance = d.group(1).replace(',', '.') + " " + shortUnit(d.group(2));
            if (arrive.isEmpty() && distance.isEmpty()) continue;

            String h = hasHours ? hours.group(1) : null, m = hasMinutes ? minutes.group(1) : null;
            String left = (h != null ? h + " HR" : "") + (h != null && m != null ? " " : "") + (m != null ? m + " MIN" : "");
            if (left.length() + 1 + distance.length() > MAX_FIELD_CHARS) {
                left = (h != null ? h + "H" : "") + (h != null && m != null ? " " : "") + (m != null ? m + "M" : "");
            }
            String genre = distance.isEmpty() ? left
                    : left + repeat(' ', Math.max(1, MAX_FIELD_CHARS - left.length() - distance.length())) + distance;
            String album = arrive.isEmpty() ? "" : "ARRIVE " + arrive;
            // Genre keeps its padding (fitRadioField would collapse it); clip hard to the row width.
            if (genre.length() > MAX_FIELD_CHARS) genre = genre.substring(0, MAX_FIELD_CHARS);
            return new String[] {fitRadioField(album), genre};
        }
        return null;
    }

    private static String shortUnit(String unit) {
        String u = unit.toLowerCase(Locale.US);
        if (u.startsWith("mi")) return "MI";
        if (u.startsWith("f")) return "FT";
        if (u.startsWith("k")) return "KM";
        return "M";
    }

    /** Fits a passthrough value (e.g. a song's album) to one radio row. */
    static String fitField(String value) {
        return fitRadioField(value == null ? "" : value);
    }

    private static String fitRadioField(String value) {
        return fitRadioField(value, MAX_FIELD_CHARS);
    }

    private static String fitRadioField(String value, int max) {
        String clean = normalizeSpaces(value);
        if (clean.length() <= max) return clean;
        int boundary = clean.lastIndexOf(' ', max);
        int end = boundary >= Math.max(1, max / 2) ? boundary : max;
        return clean.substring(0, end).replaceAll("[ -]+$", "");
    }

    private static String repeat(char value, int count) {
        StringBuilder out = new StringBuilder(count);
        for (int i = 0; i < count; i++) out.append(value);
        return out.toString();
    }

    /** Normalize Unicode spaces and invisible formatting marks before measuring radio columns. */
    private static String normalizeSpaces(String value) {
        return value.replaceAll("[\\s\\p{Z}\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF]+", " ").trim();
    }
}
