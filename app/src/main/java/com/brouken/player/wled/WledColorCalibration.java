package com.brouken.player.wled;

/** Optical calibration used by {@link WledColorProcessor} (same meaning as WLED TV's ColorCalibration). */
public final class WledColorCalibration {
    public final float saturation;
    public final float contrast;
    public final int maxBrightness;
    public final int blackThreshold;
    public final float gainR, gainG, gainB;
    /** Per-channel gamma curve (1.0 = unchanged, higher = darker mid-tones). */
    public final float gammaR, gammaG, gammaB;

    public WledColorCalibration(float saturation, float contrast, int maxBrightness, int blackThreshold,
                                float gainR, float gainG, float gainB,
                                float gammaR, float gammaG, float gammaB) {
        this.saturation = saturation;
        this.contrast = contrast;
        this.maxBrightness = maxBrightness;
        this.blackThreshold = blackThreshold;
        this.gainR = gainR;
        this.gainG = gainG;
        this.gainB = gainB;
        this.gammaR = gammaR;
        this.gammaG = gammaG;
        this.gammaB = gammaB;
    }

    boolean sameAs(WledColorCalibration o) {
        return o != null && o.saturation == saturation && o.contrast == contrast
                && o.maxBrightness == maxBrightness && o.blackThreshold == blackThreshold
                && o.gainR == gainR && o.gainG == gainG && o.gainB == gainB
                && o.gammaR == gammaR && o.gammaG == gammaG && o.gammaB == gammaB;
    }
}
