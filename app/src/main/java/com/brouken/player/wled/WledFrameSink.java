package com.brouken.player.wled;

/** Destination for encoded LED frames (separate so the engine can be tested without a network). */
public interface WledFrameSink {
    /** Sends one frame; returns the number of UDP packets sent (0 on failure). */
    int send(WledSettings settings, byte[] wirePayload, int ledCount);
}
