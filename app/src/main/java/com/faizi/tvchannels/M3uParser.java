package com.faizi.tvchannels;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public final class M3uParser {

    /** Parses an M3U/M3U8 playlist. #EXTINF gives name + optional group-title. */
    public static List<Channel> parse(BufferedReader r) throws IOException {
        List<Channel> out = new ArrayList<>();
        String line;
        String name = null;
        String category = null;
        boolean firstLine = true;
        while ((line = r.readLine()) != null) {
            if (firstLine) {
                firstLine = false;
                if (line.startsWith("\uFEFF")) {
                    line = line.substring(1);
                }
            }
            line = line.trim();
            if (line.length() == 0) {
                continue;
            }
            if (line.startsWith("#EXTINF")) {
                int comma = findExtInfComma(line);
                String parsedName = (comma >= 0 && comma + 1 < line.length())
                        ? line.substring(comma + 1).trim() : "";
                name = parsedName.length() > 0 ? parsedName : "Канал";
                category = primaryCategory(attr(line, "group-title"));
            } else if (line.startsWith("#")) {
                // #EXTM3U, #EXTVLCOPT, comments — ignored
            } else {
                out.add(new Channel(name != null ? name : line, line, category));
                name = null;
                category = null;
            }
        }
        return out;
    }

    /**
     * Finds the comma separating #EXTINF attributes from the channel name.
     * Commas inside quoted attribute values are ignored; commas inside the
     * channel name (even if the name contains quotes) are preserved.
     */
    private static int findExtInfComma(String line) {
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                inQuotes = !inQuotes;
            } else if (ch == ',' && !inQuotes) {
                return i;
            }
        }
        // Fallback for malformed lines with an unclosed quote.
        return line.lastIndexOf(',');
    }

    /** Extracts attr="value" from an #EXTINF line. */
    private static String attr(String line, String key) {
        String needle = key + "=\"";
        int i = line.indexOf(needle);
        if (i < 0) return null;
        int start = i + needle.length();
        int end = line.indexOf('"', start);
        if (end < 0) return null;
        return line.substring(start, end);
    }

    /** Keep first semicolon-delimited category token, falling back to "Другое". */
    private static String primaryCategory(String raw) {
        if (raw == null) return "Другое";
        String c = raw.trim();
        int semi = c.indexOf(';');
        if (semi >= 0) c = c.substring(0, semi).trim();
        return c.length() == 0 ? "Другое" : c;
    }

    private M3uParser() {}
}
