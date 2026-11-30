package dev.zx500rr.test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

/** GPX trail follower. Distances are along the imported segment, with no road routing. */
final class Route {
    static final String CUE_NAMESPACE = "urn:dev.zx500rr:route:1";
    private static final int MAX_BYTES = 4 * 1024 * 1024, MAX_POINTS = 20000;
    private static final double EARTH = 6371008.8, METERS = EARTH * Math.PI / 180;
    private final double[][] points;
    private final double[] mapPath;
    private final double[] lengths;
    private final int segments;
    private final Cue[] cues;

    private Route(ArrayList<double[]> selected, int segments, List<Cue> instructions) {
        this.segments = segments;
        points = selected.toArray(new double[0][]);
        mapPath = new double[points.length * 2];
        lengths = new double[points.length];
        for (int i = 0; i < points.length; i++) {
            mapPath[2*i] = points[i][0];
            mapPath[2*i+1] = points[i][1];
            if (i > 0) lengths[i] = lengths[i - 1] + distance(points[i - 1], points[i]);
        }
        cues = instructions.toArray(new Cue[0]);
    }

    int size() { return points.length; }
    double latitude(int index) { return points[index][0]; }
    double longitude(int index) { return points[index][1]; }
    /** Shared read-only WGS-84 latitude/longitude pairs, preserving every bend in the selected segment. */
    double[] mapPath() { return mapPath; }

    String description() {
        return size() + " 点 · " + meters(lengths[size() - 1])
                + (segments > 1 ? " · 已取最长连续段（共 " + segments + " 段）" : "");
    }

    static Route read(InputStream input) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (bytes.size() + count > MAX_BYTES) throw new IOException("GPX 文件超过 4 MiB");
            bytes.write(buffer, 0, count);
        }
        byte[] data = bytes.toByteArray();
        Charset encoding = StandardCharsets.UTF_8;
        if (data.length >= 2 && data[0] == (byte) 0xff && data[1] == (byte) 0xfe) {
            encoding = StandardCharsets.UTF_16LE;
        } else if (data.length >= 2 && data[0] == (byte) 0xfe && data[1] == (byte) 0xff) {
            encoding = StandardCharsets.UTF_16BE;
        }
        String xml = encoding.newDecoder().decode(ByteBuffer.wrap(data)).toString();
        if (xml.startsWith("\uFEFF")) xml = xml.substring(1);
        // Read exactly these characters with SAX, independent of platform-specific DTD switches.
        if (xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY")) {
            throw new IOException("GPX 不接受 DTD 或外部实体");
        }
        SAXParserFactory factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        XMLReader reader = factory.newSAXParser().getXMLReader();
        reader.setEntityResolver((publicId, systemId) -> { throw new SAXException("禁止外部实体"); });
        Parser handler = new Parser();
        reader.setContentHandler(handler);
        reader.parse(new InputSource(new StringReader(xml)));
        if (handler.longest == null) throw new IOException("GPX 缺少至少两个不同的连续轨迹点");
        return new Route(handler.longest, handler.segments, handler.longestCues);
    }

    private static final class Cue {
        final int at;
        final String action, road;
        Cue(int at, String action, String road) { this.at = at; this.action = action; this.road = road; }
    }

    private static final class Parser extends DefaultHandler {
        private String namespace;
        private int depth, groupDepth, pointCount, segments;
        private boolean inTrack;
        private ArrayList<double[]> current, longest;
        private ArrayList<Cue> currentCues, longestCues;
        private int pointDepth, extensionsDepth;
        private double length, longestLength;

        @Override public void startElement(String uri, String name, String qName, Attributes attrs)
                throws SAXException {
            depth++;
            if (depth > 64) throw new SAXException("GPX 的 XML 嵌套过深");
            if (depth == 1) {
                if (!"gpx".equals(name)) throw new SAXException("文件根节点应为 gpx");
                namespace = uri;
            }
            if (extensionsDepth > 0 && depth == extensionsDepth + 1 && CUE_NAMESPACE.equals(uri) && "cue".equals(name)) {
                String action = attrs.getValue("action"), road = attrs.getValue("road");
                if (action != null && !action.trim().isEmpty() && action.length() <= 80 && (road == null || road.length() <= 120)) {
                    int at = current.size() - 1;
                    Cue cue = new Cue(at, action.trim(), road == null ? "" : road.trim());
                    int last = currentCues.size()-1;
                    if (last >= 0 && currentCues.get(last).at == at) currentCues.set(last, cue);
                    else currentCues.add(cue);
                }
                return;
            }
            if (!namespace.equals(uri)) return;
            if (pointDepth > 0 && depth == pointDepth+1 && name.equals("extensions")) extensionsDepth = depth;
            if (depth == 2 && name.equals("trk")) {
                inTrack = true;
            } else if ((depth == 2 && name.equals("rte")) ||
                    (depth == 3 && inTrack && name.equals("trkseg"))) {
                groupDepth = depth;
                current = new ArrayList<>();
                currentCues = new ArrayList<>();
                length = 0;
            } else if (current != null && depth == groupDepth + 1 &&
                    name.equals(groupDepth == 3 ? "trkpt" : "rtept")) {
                if (++pointCount > MAX_POINTS) throw new SAXException("GPX 超过 20000 个点");
                double lat = coordinate(attrs.getValue("lat"), 90);
                double lon = coordinate(attrs.getValue("lon"), 180);
                double[] next = {lat, lon};
                pointDepth = depth;
                if (!current.isEmpty()) {
                    double step = distance(current.get(current.size() - 1), next);
                    if (step < .01) return;
                    length += step;
                }
                current.add(next);
            }
        }

        @Override public void endElement(String uri, String name, String qName) {
            if (depth == extensionsDepth) extensionsDepth = 0;
            if (depth == pointDepth) pointDepth = 0;
            if (current != null && depth == groupDepth) {
                if (current.size() >= 2) {
                    segments++;
                    if (length > longestLength) {
                        longest = current;
                        longestCues = currentCues;
                        longestLength = length;
                    }
                }
                current = null;
                currentCues = null;
            }
            if (depth == 2) inTrack = false;
            depth--;
        }

        private static double coordinate(String text, int max) throws SAXException {
            try {
                double value = Double.parseDouble(text == null ? "" : text);
                if (Double.isFinite(value) && Math.abs(value) <= max) return value;
            } catch (NumberFormatException ignored) { }
            throw new SAXException("GPX 包含无效的经纬度");
        }
    }

    // Degrees across the shorter arc, including tracks crossing the 180-degree meridian.
    private static double delta(double degrees) {
        return degrees - 360 * Math.floor((degrees + 180) / 360);
    }

    private static double distance(double[] a, double[] b) {
        double dLat = Math.sin(Math.toRadians(b[0] - a[0]) * .5);
        double dLon = Math.sin(Math.toRadians(delta(b[1] - a[1])) * .5);
        double h = dLat * dLat + dLon * dLon * Math.cos(Math.toRadians(a[0]))
                * Math.cos(Math.toRadians(b[0]));
        return 2 * EARTH * Math.asin(Math.sqrt(Math.min(1, h)));
    }

    private static String meters(double value) {
        return value < 1000 ? Math.round(value) + " m" : String.format(Locale.ROOT, "%.1f km", value / 1000);
    }

    private double[] pointAt(double length) {
        int index = Arrays.binarySearch(lengths, length);
        if (index >= 0) return points[index];
        int next = -index - 1;
        if (next <= 0) return points[0];
        if (next >= size()) return points[size() - 1];
        double f = (length - lengths[next - 1]) / (lengths[next] - lengths[next - 1]);
        double[] a = points[next - 1], b = points[next];
        return new double[]{a[0] + f * (b[0] - a[0]), a[1] + f * delta(b[1] - a[1])};
    }

    GuideFrame locate(double lat, double lon, float headingDegrees, float accuracyMeters) {
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180) {
            return GuideFrame.message("等待有效定位", "GPS 返回的坐标无效");
        }
        double eastScale = METERS * Math.max(1e-8, Math.cos(Math.toRadians(lat)));
        double best = Double.POSITIVE_INFINITY, progress = 0;
        for (int i = 1; i < points.length; i++) {
            double[] a = points[i - 1], b = points[i];
            double x = delta(a[1] - lon) * eastScale, y = (a[0] - lat) * METERS;
            double dx = delta(b[1] - a[1]) * eastScale, dy = (b[0] - a[0]) * METERS;
            double norm = dx * dx + dy * dy;
            double fraction = norm == 0 ? 0 : Math.max(0, Math.min(1, -(x * dx + y * dy) / norm));
            double ex = x + fraction * dx, ey = y + fraction * dy;
            double squared = ex * ex + ey * ey;
            if (squared < best) {
                best = squared;
                progress = lengths[i - 1] + fraction * (lengths[i] - lengths[i - 1]);
            }
        }
        double away = Math.sqrt(best), end = lengths[size() - 1], remaining = end - progress;
        boolean poor = !Float.isFinite(accuracyMeters) || accuracyMeters < 0 || accuracyMeters > 50;
        boolean offRoute = away > 50;
        boolean arrived = !offRoute && remaining < 20 && away < 20;
        boolean hasHeading = Float.isFinite(headingDegrees);
        double heading = hasHeading ? Math.toRadians(headingDegrees) : 0;
        double[] target = pointAt(Math.min(end, progress + (offRoute ? 0 : 45)));
        double east = delta(target[1] - lon) * eastScale, north = (target[0] - lat) * METERS;
        float turn = poor || arrived || Math.hypot(east, north) < 1 ? Float.NaN :
                (float)delta(Math.toDegrees(Math.atan2(east, north) - heading));
        String title = poor ? "定位精度不足" : arrived ? "接近轨迹终点" :
                offRoute ? "偏离轨迹" : "沿轨迹前进";
        String detail = poor ? "等待更准确的 GPS" : offRoute ? "距离轨迹 " + meters(away) :
                hasHeading ? "前方轨迹方向" : "北向显示";
        String distanceLabel = "剩余 " + meters(remaining);
        if (!poor && !offRoute && !arrived && cues.length > 0) {
            int lo=0, hi=cues.length;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (lengths[cues[mid].at] < progress) lo = mid + 1;
                else hi = mid;
            }
            if (lo < cues.length) {
                Cue next = cues[lo];
                title = next.action;
                detail = (next.road.isEmpty() ? "" : next.road + " · ") + distanceLabel;
                distanceLabel = meters(Math.max(0, lengths[next.at] - progress)) + " 后";
            }
        }
        return new GuideFrame(title, detail, distanceLabel, turn, true,
                preview(lat, lon, eastScale, progress, end, heading));
    }

    /** Local route preview, centered on the rider, normalized to [-1,1]. Right is +x, down is +y. */
    private float[] preview(double lat, double lon, double eastScale, double progress, double end, double heading) {
        int samples = 49;
        float[] xy = new float[samples * 2];
        double from = Math.max(0, progress - 140), to = Math.min(end, progress + 230);
        double cos = Math.cos(heading), sin = Math.sin(heading), scale = 170;
        for (int i = 0; i < samples; i++) {
            double[] pt = pointAt(from + (to - from) * i / (samples - 1));
            double east = delta(pt[1] - lon) * eastScale, north = (pt[0] - lat) * METERS;
            float x = (float)(east * cos - north * sin), y = (float)(-east * sin - north * cos);
            xy[2 * i] = x;
            xy[2 * i + 1] = y;
            scale = Math.max(scale, Math.max(Math.abs(x), Math.abs(y)));
        }
        for (int i = 0; i < xy.length; i++) xy[i] /= (float)scale;
        return xy;
    }
}
