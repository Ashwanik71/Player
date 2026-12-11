package com.brouken.player.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads and writes the saved AI subtitles (.srt) and their progress file. Pure Java. */
final class AiSrt {

    private static final Pattern TIME_LINE = Pattern.compile(
            "(\\d+):(\\d{1,2}):(\\d{1,2})[,.](\\d{1,3})\\s*-->\\s*(\\d+):(\\d{1,2}):(\\d{1,2})[,.](\\d{1,3})");

    private AiSrt() {
    }

    // ------------------------------------------------------------------ SRT

    static String format(List<AiCue> cues) {
        StringBuilder sb = new StringBuilder(cues.size() * 64);
        int index = 1;
        for (AiCue c : cues) {
            String text = c.text.trim();
            if (text.isEmpty()) continue;
            long end = Math.max(c.endUs, c.startUs + 100_000L);
            sb.append(index++).append('\n')
                    .append(time(c.startUs)).append(" --> ").append(time(end)).append('\n')
                    .append(text.replace("\r", "").replaceAll("\n{2,}", "\n")).append("\n\n");
        }
        return sb.toString();
    }

    static List<AiCue> parse(String content) {
        ArrayList<AiCue> cues = new ArrayList<>();
        String[] lines = content.replace("﻿", "").replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        int i = 0;
        while (i < lines.length) {
            Matcher m = TIME_LINE.matcher(lines[i]);
            if (!m.find()) {
                i++;
                continue;
            }
            long start = toUs(m.group(1), m.group(2), m.group(3), m.group(4));
            long end = toUs(m.group(5), m.group(6), m.group(7), m.group(8));
            i++;
            StringBuilder text = new StringBuilder();
            while (i < lines.length && !lines[i].trim().isEmpty()) {
                if (text.length() > 0) text.append('\n');
                text.append(lines[i].trim());
                i++;
            }
            if (text.length() > 0 && end > start) cues.add(new AiCue(start, end, text.toString()));
        }
        return cues;
    }

    static String time(long us) {
        long ms = Math.max(0, us / 1000);
        long h = ms / 3_600_000L;
        long m = (ms / 60_000L) % 60;
        long s = (ms / 1000) % 60;
        long f = ms % 1000;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, f);
    }

    private static long toUs(String h, String m, String s, String f) {
        String frac = (f + "00").substring(0, 3);
        return ((Long.parseLong(h) * 3600 + Long.parseLong(m) * 60 + Long.parseLong(s)) * 1000
                + Long.parseLong(frac)) * 1000;
    }

    // ------------------------------------------------------------------ progress file

    static final class Progress {
        long durationUs;
        String language = "";
        final List<long[]> ranges = new ArrayList<>();
    }

    static String formatProgress(List<long[]> ranges, long durationUs, String language) {
        StringBuilder sb = new StringBuilder();
        sb.append("ai-subtitles 1\n");
        sb.append("duration ").append(durationUs / 1000).append('\n');
        if (language != null && !language.isEmpty()) sb.append("language ").append(language.replace('\n', ' ')).append('\n');
        for (long[] r : ranges) sb.append("done ").append(r[0] / 1000).append(' ').append(r[1] / 1000).append('\n');
        return sb.toString();
    }

    static Progress parseProgress(String content) {
        Progress p = new Progress();
        for (String raw : content.replace("\r", "").split("\n")) {
            String line = raw.trim();
            try {
                if (line.startsWith("duration ")) {
                    p.durationUs = Long.parseLong(line.substring(9).trim()) * 1000;
                } else if (line.startsWith("language ")) {
                    p.language = line.substring(9).trim();
                } else if (line.startsWith("done ")) {
                    String[] parts = line.substring(5).trim().split("\\s+");
                    if (parts.length == 2) {
                        long s = Long.parseLong(parts[0]) * 1000;
                        long e = Long.parseLong(parts[1]) * 1000;
                        if (e > s) p.ranges.add(new long[]{s, e});
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return p;
    }
}
