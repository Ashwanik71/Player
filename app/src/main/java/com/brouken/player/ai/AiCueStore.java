package com.brouken.player.ai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** AI subtitle lines for the current video, sorted by start time. Main thread only. */
final class AiCueStore {

    private static final int MAX_CUES = 5000;

    private final ArrayList<AiCue> cues = new ArrayList<>();

    void clear() {
        cues.clear();
    }

    void add(AiCue cue) {
        // Skip near-duplicates (the same line produced twice around a seek).
        for (int i = cues.size() - 1; i >= 0 && i >= cues.size() - 20; i--) {
            AiCue c = cues.get(i);
            if (c.text.equals(cue.text) && Math.abs(c.startUs - cue.startUs) < 1_500_000L) return;
        }
        int index = cues.size();
        while (index > 0 && cues.get(index - 1).startUs > cue.startUs) index--;
        cues.add(index, cue);
        if (cues.size() > MAX_CUES) cues.remove(0);
    }

    List<AiCue> activeAt(long positionUs) {
        List<AiCue> active = null;
        for (int i = 0; i < cues.size(); i++) {
            AiCue c = cues.get(i);
            if (c.startUs > positionUs) break;
            if (positionUs < c.endUs) {
                if (active == null) active = new ArrayList<>(2);
                active.add(c);
            }
        }
        return active == null ? Collections.<AiCue>emptyList() : active;
    }
}
