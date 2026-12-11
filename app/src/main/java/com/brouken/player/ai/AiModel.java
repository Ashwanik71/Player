package com.brouken.player.ai;

import java.util.Locale;

/**
 * Whisper models (OpenAI, MIT license) in sherpa-onnx int8 format, downloaded once from
 * Hugging Face (csukuangfj/sherpa-onnx-whisper-*). Sizes are the published file sizes.
 */
public enum AiModel {
    FAST("base", "Fast", 29_120_534L, 130_672_026L, 816_730L),
    BALANCED("small", "Balanced", 112_442_483L, 262_226_114L, 816_730L),
    BEST("medium", "Best", 374_196_283L, 571_059_257L, 816_730L);

    public final String whisperName;
    public final String label;
    final long encoderBytes;
    final long decoderBytes;
    final long tokensBytes;

    AiModel(String whisperName, String label, long encoderBytes, long decoderBytes, long tokensBytes) {
        this.whisperName = whisperName;
        this.label = label;
        this.encoderBytes = encoderBytes;
        this.decoderBytes = decoderBytes;
        this.tokensBytes = tokensBytes;
    }

    public long totalBytes() {
        return encoderBytes + decoderBytes + tokensBytes;
    }

    public String sizeLabel() {
        return String.format(Locale.US, "%d MB", Math.round(totalBytes() / 1_000_000.0));
    }

    String encoderFile() {
        return whisperName + "-encoder.int8.onnx";
    }

    String decoderFile() {
        return whisperName + "-decoder.int8.onnx";
    }

    String tokensFile() {
        return whisperName + "-tokens.txt";
    }

    String url(String file) {
        return "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-" + whisperName + "/resolve/main/" + file;
    }

    static AiModel fromName(String name) {
        if (name != null) {
            for (AiModel m : values()) {
                if (m.name().equals(name)) return m;
            }
        }
        return BALANCED;
    }
}
