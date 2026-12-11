package com.brouken.player.ai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** AI subtitle lines for one video, sorted by start time. Main thread only. */
final class AiCueStore {

    private static final int MAX_CUES = 30_000;

    private final ArrayList<AiCue> cues = new ArrayList<>();

    void clear() {
        cues.clear();
    }

    int size() {
        return cues.size();
    }

    /** Adds a line unless (nearly) the same line is already there. Returns true if added. */
    boolean add(AiCue cue) {
        int index = insertionIndex(cue.startUs);
        // Skip near-duplicates (the same line produced twice, e.g. where two passes meet).
        for (int i = Math.max(0, index - 10); i < Math.min(cues.size(), index + 10); i++) {
            AiCue c = cues.get(i);
            if (Math.abs(c.startUs - cue.startUs) < 1_500_000L && c.text.equalsIgnoreCase(cue.text)) return false;
        }
        cues.add(index, cue);
        if (cues.size() > MAX_CUES) cues.remove(0);
        return true;
    }

    void addAll(List<AiCue> list) {
        for (AiCue c : list) add(c);
    }

    List<AiCue> snapshot() {
        return new ArrayList<>(cues);
    }

    List<AiCue> activeAt(long positionUs) {
        List<AiCue> active = null;
        // Lines last at most a few seconds, so start looking a little before the position.
        int i = insertionIndex(positionUs - 60_000_000L);
        for (; i < cues.size(); i++) {
            AiCue c = cues.get(i);
            if (c.startUs > positionUs) break;
            if (positionUs < c.endUs) {
                if (active == null) active = new ArrayList<>(2);
                active.add(c);
            }
        }
        return active == null ? Collections.<AiCue>emptyList() : active;
    }

    /** First index whose start is after {@code startUs} (keeps equal starts in arrival order). */
    private int insertionIndex(long startUs) {
        int lo = 0, hi = cues.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cues.get(mid).startUs <= startUs) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }
}
