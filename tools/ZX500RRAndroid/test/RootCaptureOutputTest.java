package dev.zx500rr.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** Pass the captured two-picture Annex B stream as the first argument. */
public final class RootCaptureOutputTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        byte[] video = Files.readAllBytes(Paths.get(args[0]));
        AtomicBoolean sharing = new AtomicBoolean(true);
        int[] delivered = new int[2];
        RootCaptureOutput output = new RootCaptureOutput(sharing::get,
                (data, picture) -> delivered[picture ? 1 : 0]++);
        AnnexBStream parser = new AnnexBStream(output);

        check(!output.firstPictureTimedOut(29_999), "early timeout");
        check(output.firstPictureTimedOut(30_000), "no bytes at deadline");
        // This fixture begins with 21 bytes of SPS and 9 bytes of PPS.
        // Read into the first IDR without reaching its end.
        byte[] head = Arrays.copyOf(video, 40);
        parser.feed(head, head.length);
        check(delivered[0] == 2 && delivered[1] == 0, "only parameter sets reached the sink");
        check(output.firstPictureTimedOut(35_000), "partial picture falsely satisfied startup");

        byte[] tail = Arrays.copyOfRange(video, head.length, video.length);
        parser.feed(tail, tail.length);
        check(delivered[1] == 1 && !output.firstPictureTimedOut(120_000), "stationary map after first picture");
        parser.finish();
        check(delivered[1] == 2, "final picture after clip ends");

        RootCaptureOutput cancelled = new RootCaptureOutput(sharing::get, (data, picture) -> {
            throw new AssertionError("cancelled or locked capture sent a picture");
        });
        sharing.set(false);
        cancelled.send(tail, true);
        check(!cancelled.firstPictureTimedOut(35_000), "stop or lock misreported as timeout");

        RootCaptureOutput failing = new RootCaptureOutput(() -> true, (data, picture) -> {
            throw new IOException("write failed");
        });
        try {
            failing.send(tail, true);
            throw new AssertionError("lost downstream error");
        } catch (IOException expected) {
            check(failing.firstPictureTimedOut(35_000), "failed write counted as a complete picture");
        }
        System.out.println("RootCaptureOutputTest passed");
    }
}
