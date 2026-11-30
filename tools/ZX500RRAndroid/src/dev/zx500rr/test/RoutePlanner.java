package dev.zx500rr.test;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;

/** A manually requested ordinary car route. No location tracking or automatic reroute requests. */
final class RoutePlanner {
    private static final String ENDPOINT = "https://routing.openstreetmap.de/routed-car/route/v1/driving/";
    private static final int MAX_JSON = 3 * 1024 * 1024, MAX_POINTS = 20000;
    private static boolean requested;
    private static long lastRequestNs;
    private RoutePlanner() {}
    interface Internet { URLConnection open(URL url) throws IOException; }

    /** Blocking call: the caller must run on a worker and save the returned GPX only on success. */
    static byte[] plan(double startLat, double startLon, double endLat, double endLon) throws IOException {
        return plan(startLat, startLon, endLat, endLon, URL::openConnection);
    }

    static byte[] plan(double startLat, double startLon, double endLat, double endLon, Internet internet) throws IOException {
        if (!valid(startLat, startLon) || !valid(endLat, endLon)) throw new IOException("请输入有效的 WGS-84 经纬度");
        if (startLat == endLat && startLon == endLon) throw new IOException("起点和终点相同");
        URL url = new URL(ENDPOINT + String.format(Locale.ROOT, "%.6f,%.6f;%.6f,%.6f",
                startLon, startLat, endLon, endLat)
                + "?steps=true&geometries=geojson&overview=false&alternatives=false&generate_hints=false&radiuses=250;250");
        synchronized (RoutePlanner.class) {
            long now = System.nanoTime();
            if (requested && now - lastRequestNs < 1_000_000_000L) throw new IOException("请稍候再请求路线");
            requested = true;
            lastRequestNs = now;
        }
        HttpURLConnection c = (HttpURLConnection)internet.open(url);
        try {
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(12000);
            c.setReadTimeout(16000);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "ZX500RR-Ride/0.2.0 (Android dev.zx500rr.test; private field test)");
            int status = c.getResponseCode();
            if (status != 200 && status != 400) {
                throw new IOException(status == 429 ? "公共算路服务繁忙，请稍后重试" : "算路服务返回 HTTP " + status);
            }
            if (c.getContentLengthLong() > MAX_JSON) throw new IOException("路线过长，请分段规划");
            try (InputStream in = status == 200 ? c.getInputStream() : c.getErrorStream()) {
                if (in == null) throw new IOException("算路服务未返回路线");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) != -1;) {
                    if (out.size() + n > MAX_JSON) throw new IOException("路线过长，请分段规划");
                    out.write(buf, 0, n);
                }
                return toGpx(out.toString("UTF-8"));
            }
        } finally { c.disconnect(); }
    }

    private static final class Point {
        final double lat, lon;
        String action, road;
        Point(double lat, double lon) { this.lat=lat; this.lon=lon; }
    }

    static byte[] toGpx(String body) throws IOException {
        if (body.length() > MAX_JSON) throw new IOException("路线过长，请分段规划");
        try {
            JSONObject reply = new JSONObject(body);
            switch (reply.getString("code")) {
                case "NoRoute": throw new IOException("道路之间无法连通，请更换起终点");
                case "NoSegment": throw new IOException("起点或终点附近 250 米内没有找到可用道路");
                case "Ok": break;
                default: throw new IOException("服务未能规划这条路线");
            }
            JSONArray legs = reply.getJSONArray("routes").getJSONObject(0).getJSONArray("legs");
            if (legs.length() != 1) throw new IOException("服务返回了意外的路线段数");
            JSONArray steps = legs.getJSONObject(0).getJSONArray("steps");
            ArrayList<Point> points = new ArrayList<>();
            int coordinates = 0;
            for (int k = 0; k < steps.length(); k++) {
                JSONObject step = steps.getJSONObject(k);
                JSONObject geometry = step.getJSONObject("geometry");
                if (!"LineString".equals(geometry.getString("type"))) throw new IOException("路线几何格式异常");
                JSONArray line = geometry.getJSONArray("coordinates");
                if (line.length() == 0 || line.length() > MAX_POINTS || (coordinates += line.length()) > MAX_POINTS * 2) {
                    throw new IOException("路线数据缺失或超过点数限制，请分段规划");
                }
                JSONObject maneuver = step.getJSONObject("maneuver");
                String label = instruction(maneuver);
                String road = step.optString("name", "");
                for (int i = 0; i < line.length(); i++) {
                    JSONArray pair = line.getJSONArray(i);
                    double lon = pair.getDouble(0), lat = pair.getDouble(1);
                    if (!valid(lat, lon)) throw new IOException("服务返回无效的路线坐标");
                    Point point = points.isEmpty() ? null : points.get(points.size()-1);
                    boolean same = point != null && lat == point.lat && lon == point.lon;
                    if (k > 0 && i == 0 && !same) throw new IOException("路线段不连续，请重试");
                    if (!same) {
                        if (points.size() >= MAX_POINTS) throw new IOException("路线超过 20000 点，请分段规划");
                        point = new Point(lat, lon);
                        points.add(point);
                    }
                    if (i == 0 && label != null) {
                        point.action = label;
                        point.road = road;
                    }
                }
            }
            if (points.size() < 2) throw new IOException("服务未返回有效的道路路线");
            StringBuilder gpx = new StringBuilder(points.size()*50);
            gpx.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><gpx version=\"1.1\" creator=\"ZX500RR\" ")
               .append("xmlns=\"http://www.topografix.com/GPX/1/1\" xmlns:zx=\"").append(Route.CUE_NAMESPACE)
               .append("\"><trk><name>OSRM 道路路线</name><trkseg>");
            for (Point p : points) {
                gpx.append("<trkpt lat=\"").append(p.lat).append("\" lon=\"").append(p.lon).append('"');
                if (p.action == null) { gpx.append("/>"); continue; }
                gpx.append("><extensions><zx:cue action=\"").append(escape(p.action))
                   .append("\" road=\"").append(escape(p.road)).append("\"/></extensions></trkpt>");
            }
            return gpx.append("</trkseg></trk></gpx>").toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException ex) { throw new IOException("无法读取服务返回的导航路线", ex); }
    }

    private static boolean valid(double lat, double lon) {
        return Double.isFinite(lat) && Double.isFinite(lon) && Math.abs(lat) <= 85.05112878 && Math.abs(lon) <= 180;
    }

    private static String escape(String s) {
        StringBuilder safe = new StringBuilder();
        for (int at=0; at<s.length() && safe.length()<105;) {
            int ch=s.codePointAt(at);
            at+=Character.charCount(ch);
            if ((ch>=0x20 && ch<0xd800) || (ch>=0xe000 && ch<=0xfffd) || (ch>=0x10000 && ch<=0x10ffff))
                safe.appendCodePoint(ch);
        }
        return safe.toString().replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;");
    }

    private static String instruction(JSONObject maneuver) throws JSONException {
        String type = maneuver.getString("type"), modifier = maneuver.optString("modifier", "");
        String direction;
        switch (modifier) {
            case "left": direction="左转"; break;
            case "right": direction="右转"; break;
            case "slight left": direction="向左前方行驶"; break;
            case "slight right": direction="向右前方行驶"; break;
            case "sharp left": direction="向左急转"; break;
            case "sharp right": direction="向右急转"; break;
            case "uturn": direction="掉头"; break;
            case "straight": direction="直行"; break;
            default: direction="";
        }
        switch (type) {
            case "depart": return null;
            case "arrive": return "到达目的地";
            case "roundabout": case "rotary": case "roundabout turn":
                int exit = maneuver.optInt("exit",0);
                return exit > 0 && exit < 100 ? "环岛第 "+exit+" 个出口驶出" : "经环岛行驶";
            case "exit roundabout": case "exit rotary": return "驶出环岛";
            case "on ramp": return "驶入匝道" + suffix(direction);
            case "off ramp": return "驶出主路" + suffix(direction);
            case "fork": return "岔路口" + suffix(direction);
            case "merge": return "并入前方道路" + suffix(direction);
            case "end of road": return "道路尽头" + suffix(direction);
            default: return direction.isEmpty() ? "沿路线前进" : direction;
        }
    }

    private static String suffix(String direction) { return direction.isEmpty() ? "" : " · "+direction; }
}
