package com.brouken.player.ai;

/** One AI subtitle line, in media time. */
final class AiCue {
    final long startUs;
    final long endUs;
    final String text;

    AiCue(long startUs, long endUs, String text) {
        this.startUs = startUs;
        this.endUs = endUs;
        this.text = text;
    }

    AiCue shiftedTo(long newStartUs) {
        return new AiCue(newStartUs, newStartUs + (endUs - startUs), text);
    }
}
