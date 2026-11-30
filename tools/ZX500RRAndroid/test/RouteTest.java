package dev.zx500rr.test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

public class RouteTest {
    static Route parse(String s) throws Exception {
        return Route.read(new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)));
    }

    static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
    }

    static void rejected(String s) throws Exception {
        try { parse(s); }
        catch (java.io.IOException | org.xml.sax.SAXException expected) { return; }
        throw new AssertionError("malformed or disallowed input accepted");
    }

    public static void main(String[] args) throws Exception {
        String head = "<gpx xmlns='http://www.topografix.com/GPX/1/1' xmlns:ext='urn:test'>";
        String close = "</gpx>";
        String a = "<trkpt lat='0' lon='0'/>";
        String east = "<trkpt lat='0' lon='.02'/>";
        String track = "<trk><trkseg>" + a + a + east +
                "<ext:trkpt lat='45' lon='45'/></trkseg>" +
                "<trkseg><trkpt lat='20' lon='20'/><trkpt lat='20.00002' lon='20'/></trkseg></trk>";
        String rte = "<rte><rtept lat='1' lon='1'/><rtept lat='1.001' lon='1'/></rte>";
        Route route = parse(head + track + rte + close);
        check(route.size() == 2 && route.description().contains("共 3 段") &&
                route.description().contains("2.2 km"), "segment and duplicate filtering");
        GuideFrame n = route.locate(0, .01, Float.NaN, 5);
        check(n.title.equals("沿轨迹前进") && n.distance.equals("剩余 1.1 km") &&
                Math.abs(n.turn - 90) < 1 && n.detail.contains("北"), "nearest point and north-up bearing");
        GuideFrame e = route.locate(0, .01, 90, 5);
        check(Math.abs(e.turn) < 1 && Math.abs(e.routeXY[0]) < .001f &&
                e.routeXY[1] > 0 && e.routeXY[e.routeXY.length - 1] < 0, "heading-up plot");
        for (float v : n.routeXY) check(Float.isFinite(v) && Math.abs(v) <= 1, "bounded preview");
        GuideFrame off = route.locate(.001, .01, 0, 5);
        check(off.title.equals("偏离轨迹") && off.detail.contains("111 m") &&
                Math.abs(Math.abs(off.turn) - 180) < 1, "off route");
        check(route.locate(0, .02, 0, 5).title.contains("终点"), "arrival");
        GuideFrame poor = route.locate(.01, .01, 0, 250);
        check(poor.title.contains("精度") && Float.isNaN(poor.turn), "poor GPS confidence");
        check(route.locate(Double.NaN, .01, 0, 5).routeXY.length == 0, "invalid fix");
        Route across = parse(head + "<rte><rtept lat='0' lon='179.99'/>" +
                "<rtept lat='0' lon='-179.99'/></rte>" + close);
        check(across.locate(0,180,90,4).distance.equals("剩余 1.1 km"), "antimeridian");
        rejected(head+a+close);
        rejected(head+"<rte><rtept lat='NaN' lon='0'/></rte>"+close);
        rejected(head+"<extensions><trk><trkseg>"+a+east+"</trkseg></trk></extensions>"+close);
        rejected("<!DOCTYPE gpx [<!ENTITY local SYSTEM 'file:///private'>]>" + head + "&local;" + close);
        StringBuilder massive = new StringBuilder(head+"<trk><trkseg>");
        for (int i=0;i<20001;i++) massive.append(a);
        rejected(massive+"</trkseg></trk>"+close);
        try { Route.read(new ByteArrayInputStream(new byte[4*1024*1024+1])); throw new AssertionError("size limit"); }
        catch (java.io.IOException expected) { }
        System.out.println("GPX parser, segment isolation, track guidance and coordinate tests passed.");
    }
}
