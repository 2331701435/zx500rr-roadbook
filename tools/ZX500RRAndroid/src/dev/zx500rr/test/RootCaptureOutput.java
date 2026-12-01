package dev.zx500rr.test;

import java.util.function.BooleanSupplier;

/** Tracks startup across screenrecord clips, including parameter sets before the first picture. */
final class RootCaptureOutput implements AvcPackets.Output {
    private final BooleanSupplier sharing;
    private final AvcPackets.Output downstream;
    private volatile boolean sentPicture;

    RootCaptureOutput(BooleanSupplier sharing, AvcPackets.Output downstream) {
        this.sharing = sharing;
        this.downstream = downstream;
    }

    @Override public void send(byte[] annexB, boolean picture) throws Exception {
        if (!sharing.getAsBoolean()) return;
        downstream.send(annexB, picture);
        if (picture) sentPicture = true;
    }

    boolean firstPictureTimedOut(long elapsedSinceStartMs) {
        return elapsedSinceStartMs >= 30_000 && !sentPicture && sharing.getAsBoolean();
    }
}
