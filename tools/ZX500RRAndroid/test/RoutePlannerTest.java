package dev.zx500rr.test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/** Uses the Android-compatible org.json runtime when run on a desktop JVM. */
public class RoutePlannerTest {
    private static String step(String action, String direction, String name, String line) {
        return "{\"maneuver\":{\"type\":\""+action+"\",\"modifier\":\""+direction+"\"},"
                +"\"name\":\""+name+"\",\"geometry\":{\"type\":\"LineString\",\"coordinates\":"+line+"}}";
    }
    private static String route(String... steps) {
        return "{\"code\":\"Ok\",\"routes\":[{\"legs\":[{\"steps\":["+String.join(",", steps)+"]}]}]}";
    }
    private static Route convert(String json) throws Exception {
        return Route.read(new ByteArrayInputStream(RoutePlanner.toGpx(json)));
    }
    private static void check(boolean pass, String detail) {
        if (!pass) throw new AssertionError(detail);
    }
    private static void reject(String json) throws Exception {
        try { convert(json); throw new AssertionError("expected invalid response"); }
        catch (IOException expected) { }
    }
    public static void main(String[] args) throws Exception {
        String depart = step("depart", "", "one", "[[2,45],[2.002,45]]");
        String left = step("turn", "left", "A & B", "[[2.002,45],[2.002,45.001],[2.002,45.002]]");
        String end = step("arrive","right","end","[[2.002,45.002],[2.002,45.002]]");
        Route r = convert(route(depart, left, end));
        check(r.size()==4 && r.mapPath()==r.mapPath() && r.mapPath().length==8, "deduplicated shared coordinates");
        check(r.longitude(1)==2.002 && r.latitude(1)==45, "coordinate axis order");
        GuideFrame f = r.locate(45,2,90,5);
        check(f.title.equals("左转") && f.detail.contains("A & B") && f.distance.startsWith("157 m"), "upcoming turn before junction");
        check(r.locate(45.001,2.002,0,5).title.equals("到达目的地"), "advance to next maneuver");
        check(r.locate(46,4,0,5).title.equals("偏离轨迹"), "no turn when off-route");
        check(r.locate(45,2,0,95).title.equals("定位精度不足"), "do not issue turn with poor accuracy");
        reject(route(depart,step("turn","left","disjoint","[[3,45],[3.002,45.001]]")));
        reject(route(depart,step("turn","left","invalid","[[2.002,45],[360,45]]")));
        reject("{\"code\":\"NoRoute\"}");
        reject("{\"code\":\"NoSegment\"}");
        reject("{\"code\":\"Ok\",\"routes\":[]}");
        if (args.length > 0) {
            Route sample = convert(new String(Files.readAllBytes(Paths.get(args[0])),StandardCharsets.UTF_8));
            check(sample.size()>5, "public example must contain road geometry");
            GuideFrame first = sample.locate(sample.latitude(0), sample.longitude(0), Float.NaN, 5);
            check(first.distance.endsWith(" 后"), "public example should supply upcoming maneuver");
            System.out.println("public sample: "+sample.description()+"; "+first.title+" "+first.distance+" "+first.detail);
        }
        System.out.println("PASS street route conversion, maneuver progression, geometry and server errors");
    }
}
