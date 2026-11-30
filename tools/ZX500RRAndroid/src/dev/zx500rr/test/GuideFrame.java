package dev.zx500rr.test;

final class GuideFrame {
    final String title, detail, distance;
    final float turn;
    final boolean navigation;
    final boolean textOnly;
    final float[] routeXY;

    GuideFrame(String title, String detail, String distance, float turn, boolean navigation, float[] routeXY) {
        this(title, detail, distance, turn, navigation, routeXY, false);
    }
    private GuideFrame(String title, String detail, String distance, float turn, boolean navigation, float[] routeXY, boolean textOnly) {
        this.title = title;
        this.detail = detail;
        this.distance = distance;
        this.turn = turn;
        this.navigation = navigation;
        this.textOnly = textOnly;
        this.routeXY = routeXY;
    }

    static GuideFrame hint(String source, String title, String detail) {
        return new GuideFrame(title, detail, source, Float.NaN, true, new float[0], true);
    }

    static GuideFrame message(String title, String detail) {
        return new GuideFrame(title, detail, "", Float.NaN, true, new float[0]);
    }

    static final GuideFrame TEST = new GuideFrame("动态测试图", "", "", 0, false, new float[0]);
    private static volatile GuideFrame latest = TEST;
    static GuideFrame current() { return latest; }
    static void publish(GuideFrame value) { latest = value; }
}
