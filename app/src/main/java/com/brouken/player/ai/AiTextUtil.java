package com.brouken.player.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Cleans Whisper output and splits it into readable subtitle cues. Pure Java, no Android. */
final class AiTextUtil {

    /** Longest cue text; about two subtitle lines. */
    static final int MAX_CUE_CHARS = 84;
    private static final long MIN_CUE_US = 1_200_000L;
    private static final long LINGER_US = 400_000L;

    /** Phrases Whisper tends to invent on music, silence or noise. */
    private static final String[] HALLUCINATIONS = {
            "thanks for watching", "thank you for watching", "please subscribe", "subscribe to",
            "like and subscribe", "subtitles by", "subtitled by", "captions by", "transcribed by",
            "amara.org", "translated by", "www.", ".com", "copyright"
    };

    private AiTextUtil() {
    }

    static String clean(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\n', ' ').replaceAll("\\s+", " ").trim();
        while (s.startsWith("-") || s.startsWith("–")) s = s.substring(1).trim();
        return s;
    }

    /** True for text that should not be shown (music markers, credits, known Whisper inventions). */
    static boolean isNoise(String text) {
        if (text.isEmpty()) return true;
        String lower = text.toLowerCase(Locale.ROOT);
        String letters = lower.replaceAll("[^\\p{L}\\p{N}]", "");
        if (letters.isEmpty()) return true;
        // Whole text in brackets or music symbols, e.g. "[Music]", "(laughs)", "♪ ... ♪".
        if (lower.matches("^[\\[(*♪♫].*[\\])*♪♫]$")) return true;
        for (String h : HALLUCINATIONS) {
            if (lower.contains(h)) return true;
        }
        return false;
    }

    /** "<|hi|>" or "hi" to "Hindi". */
    static String languageName(String code) {
        if (code == null) return "";
        String c = code.replace("<|", "").replace("|>", "").trim();
        if (c.isEmpty()) return "";
        String name = new Locale(c).getDisplayLanguage(Locale.ENGLISH);
        return (name == null || name.isEmpty() || name.equalsIgnoreCase(c)) ? c : name;
    }

    /** Splits text into cues of at most two lines, sharing the speech time by text length. */
    static List<AiCue> toCues(String text, long startUs, long endUs) {
        List<String> parts = splitText(text);
        List<AiCue> cues = new ArrayList<>(parts.size());
        long span = Math.max(endUs - startUs, MIN_CUE_US * parts.size());
        int totalChars = 0;
        for (String p : parts) totalChars += p.length();
        long t = startUs;
        for (int i = 0; i < parts.size(); i++) {
            String p = parts.get(i);
            long share = totalChars > 0 ? span * p.length() / totalChars : span / parts.size();
            long dur = Math.max(share, MIN_CUE_US);
            boolean last = i == parts.size() - 1;
            long end = last ? Math.max(t + dur, endUs) + LINGER_US : t + dur;
            cues.add(new AiCue(t, end, p));
            t += dur;
        }
        return cues;
    }

    static List<String> splitText(String text) {
        List<String> out = new ArrayList<>();
        if (text.length() <= MAX_CUE_CHARS + 6) {
            out.add(text);
            return out;
        }
        // Sentences first, then pack them into chunks that fit two lines.
        String[] sentences = text.split("(?<=[.!?。！？])\\s+");
        StringBuilder current = new StringBuilder();
        for (String sentence : sentences) {
            for (String piece : breakLong(sentence)) {
                if (current.length() > 0 && current.length() + 1 + piece.length() > MAX_CUE_CHARS) {
                    out.add(current.toString());
                    current.setLength(0);
                }
                if (current.length() > 0) current.append(' ');
                current.append(piece);
            }
        }
        if (current.length() > 0) out.add(current.toString());
        return out;
    }

    /** Breaks a single over-long sentence at commas or word boundaries. */
    private static List<String> breakLong(String sentence) {
        List<String> out = new ArrayList<>();
        String rest = sentence.trim();
        while (rest.length() > MAX_CUE_CHARS) {
            int cut = rest.lastIndexOf(", ", MAX_CUE_CHARS);
            if (cut > MAX_CUE_CHARS / 3) {
                cut += 1; // keep the comma
            } else {
                cut = rest.lastIndexOf(' ', MAX_CUE_CHARS);
                if (cut <= 0) cut = MAX_CUE_CHARS;
            }
            out.add(rest.substring(0, cut).trim());
            rest = rest.substring(cut).trim();
        }
        if (!rest.isEmpty()) out.add(rest);
        return out;
    }
}
