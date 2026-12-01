package dev.zx500rr.test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public final class TileRotationTest {
    private static final class Window implements TileRotation.WindowCommand {
        String user, fixed;
        boolean dropFixed, failRestore;
        int delayedChecks;
        final List<String> writes = new ArrayList<>();
        Window(String user, String fixed) { this.user = user; this.fixed = fixed; }
        public String run(String... args) throws IOException {
            if (args.length == 1) {
                if (!"user-rotation".equals(args[0])) return fixed;
                if (!writes.isEmpty() && delayedChecks > 0) { delayedChecks--; return "free"; }
                return user;
            }
            writes.add(String.join(" ", args));
            if ("user-rotation".equals(args[0])) user = args.length == 2 ? "free" : "lock " + args[2];
            else if ("enabled".equals(args[1]) && dropFixed) return "";
            else if ("default".equals(args[1]) && failRestore) throw new IOException("restore error");
            else fixed = args[1];
            return "";
        }
    }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("rotation session regression");
    }
    public static void main(String[] args) throws Exception {
        Window automatic = new Window("free", "default");
        automatic.delayedChecks = 2;
        try (TileRotation lease = new TileRotation(automatic)) {
            lease.lock(1, () -> false);
            check(automatic.user.equals("lock 1") && automatic.fixed.equals("enabled"));
        }
        check(automatic.user.equals("free") && automatic.fixed.equals("default"));
        check(automatic.writes.equals(List.of("user-rotation lock 1", "fixed-to-user-rotation enabled",
                "fixed-to-user-rotation default", "user-rotation free")));
        Window portrait = new Window("lock 0", "disabled");
        try (TileRotation lease = new TileRotation(portrait)) {
            lease.lock(3, () -> false);
        }
        check(portrait.user.equals("lock 0") && portrait.fixed.equals("disabled"));
        Window already = new Window("lock 3", "enabled");
        try (TileRotation lease = new TileRotation(already)) {
            lease.lock(3, () -> false);
        }
        check(already.writes.isEmpty());
        Window cancel = new Window("free", "default");
        try (TileRotation lease = new TileRotation(cancel)) {
            lease.lock(1, () -> !cancel.writes.isEmpty());
        }
        check(cancel.writes.equals(List.of("user-rotation lock 1", "user-rotation free")));
        Window rejected = new Window("free", "disabled");
        rejected.dropFixed = true;
        try (TileRotation lease = new TileRotation(rejected)) {
            lease.lock(1, () -> false);
            throw new AssertionError("unconfirmed landscape accepted");
        } catch (IOException expected) {
            check(rejected.user.equals("free") && rejected.fixed.equals("disabled"));
        }
        Window unknown = new Window("free", "unsupported");
        try {
            new TileRotation(unknown);
            throw new AssertionError("unknown setting accepted");
        } catch (IOException expected) { check(unknown.writes.isEmpty()); }
        Window partialRestore = new Window("free", "default");
        partialRestore.failRestore = true;
        try (TileRotation lease = new TileRotation(partialRestore)) {
            lease.lock(1, () -> false);
        } catch (IOException expected) {
            check(partialRestore.user.equals("free"));
            partialRestore = null;
        }
        check(partialRestore == null);
        System.out.println("TileRotationTest: passed");
    }
}
