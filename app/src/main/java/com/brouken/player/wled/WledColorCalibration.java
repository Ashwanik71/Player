package com.brouken.player.wled;

/** Optical calibration used by {@link WledColorProcessor} (same meaning as WLED TV's ColorCalibration). */
public final class WledColorCalibration {
    public final float saturation;
    public final float contrast;
    public final int maxBrightness;
    public final int blackThreshold;
    public final float gainR, gainG, gainB;

    public WledColorCalibration(float saturation, float contrast, int maxBrightness, int blackThreshold,
                                float gainR, float gainG, float gainB) {
        this.saturation = saturation;
        this.contrast = contrast;
        this.maxBrightness = maxBrightness;
        this.blackThreshold = blackThreshold;
        this.gainR = gainR;
        this.gainG = gainG;
        this.gainB = gainB;
    }

    boolean sameAs(WledColorCalibration o) {
        return o != null && o.saturation == saturation && o.contrast == contrast
                && o.maxBrightness == maxBrightness && o.blackThreshold == blackThreshold
                && o.gainR == gainR && o.gainG == gainG && o.gainB == gainB;
    }
}
