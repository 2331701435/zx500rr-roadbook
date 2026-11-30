package dev.zx500rr.test;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Selects only user-visible strings. Never infers arrows, streets or maneuver distances. */
final class MapHintText {
    private static final Pattern AD = Pattern.compile(
            "领券|优惠券|领红包|签到奖励|领取奖励|促销|广告推广|会员特惠|收藏成功|已添加收藏|"
            + "\\b(coupon|sponsored|redeem|limited time offer|saved to your list)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INSTRUCTION = Pattern.compile(
            "直行|直走|左转|右转|左轉|右轉|掉头|调头|掉頭|左前方|右前方|环岛|環島|匝道|"
            + "靠左行驶|靠右行驶|驶入|驶出|駛入|駛出|沿.{1,28}(行驶|直行|前行|前进)|"
            + "从.{1,18}出口离开|到达目的地|到達目的地|重新规划路线|"
            + "\\b(turn (left|right)|keep (left|right)|head (north|south|east|west)\\w*|"
            + "continue (on|onto|straight)|take (?:the )?(?:next |first |second |third )?(?:exit|left|right|ramp)|merge (onto|left|right)|"
            + "roundabout|u[- ]turn|arriv(e|ing) at)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISTANCE = Pattern.compile(
            "\\d+(?:[.,]\\d+)?\\s*(?:公里|千米|米|英里|英尺|km\\b|m\\b|mi\\b|ft\\b|miles?\\b|feet\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ROAD = Pattern.compile(
            "(?:路口|大道|公路|大街|高速|[\u3400-\u9fff]{2,}(?:路|街|桥|橋)|"
            + "\\b(?:road|avenue|street|boulevard|highway|hwy|rd|st|ave)\\b)",
            Pattern.CASE_INSENSITIVE);
    final String source, title, detail;

    MapHintText(String source, String title, String detail) {
        this.source = source;
        this.title = title;
        this.detail = detail;
    }

    boolean sameText(MapHintText other) {
        return other != null && source.equals(other.source) && title.equals(other.title) && detail.equals(other.detail);
    }

    static final class Candidate {
        final String key;
        final long posted;
        final MapHintText text;

        Candidate(String key, long posted, MapHintText text) {
            this.key = key;
            this.posted = posted;
            this.text = text;
        }
    }

    static Candidate latest(Map<String, Candidate> entries) {
        Candidate newest = null;
        for (Candidate item : entries.values()) {
            if (newest == null || item.posted > newest.posted ||
                    (item.posted == newest.posted && item.key.compareTo(newest.key) > 0)) newest = item;
        }
        return newest;
    }

    static String source(String pkg) {
        if ("com.autonavi.minimap".equals(pkg)) return "高德地图";
        if ("com.baidu.BaiduMap".equals(pkg)) return "百度地图";
        if ("com.google.android.apps.maps".equals(pkg)) return "Google Maps";
        return null;
    }

    static boolean mayRead(String category, boolean ongoing) {
        if ("navigation".equals(category)) return true;
        return ongoing && (category == null || category.isEmpty() ||
                "service".equals(category) || "progress".equals(category));
    }

    static MapHintText select(String source, String category, boolean ongoing,
                             CharSequence rawTitle, CharSequence rawText, CharSequence rawBigText) {
        if (source == null || !mayRead(category, ongoing)) return null;
        String title = clean(rawTitle), compact = clean(rawText), expanded = clean(rawBigText);
        String all = title + " " + compact + " " + expanded;
        if (AD.matcher(all).find()) return null;
        boolean evidence = INSTRUCTION.matcher(all).find()
                || (DISTANCE.matcher(all).find() && ROAD.matcher(all).find());
        if (!"navigation".equals(category) && !evidence) return null;
        if (generic(title, source)) title = "";
        if (generic(compact, source)) compact = "";
        if (generic(expanded, source)) expanded = "";
        String detail = expanded.isEmpty() ? compact : expanded;
        if (!expanded.isEmpty() && !compact.isEmpty() && !expanded.contains(compact)
                && !compact.equals(title)) detail = clean(compact + " · " + expanded);
        if (title.isEmpty()) {
            title = detail;
            detail = "";
        } else if (title.equals(detail)) detail = "";
        return title.isEmpty() ? null : new MapHintText(source, title, detail);
    }

    private static boolean generic(String text, String source) {
        if (text.isEmpty() || text.equalsIgnoreCase(source)) return true;
        String s = text.toLowerCase(Locale.ROOT).replaceAll("[\\s，。,.！!：:·]+", "");
        return s.matches("(?:高德地图|百度地图)?(?:正在(?:为您)?|即将开始)?(?:导航|導航)(?:中|进行中)?(?:请?点击(?:返回|回到|继续)导航)?")
                || s.equals("点击返回导航") || s.equals("点击回到导航")
                || s.equals("点击继续导航") || s.equals("navigation")
                || s.equals("内容已隐藏") || s.equals("敏感内容已隐藏") || s.equals("通知内容已隐藏")
                || s.equals("contenthidden") || s.equals("sensitivenotificationcontenthidden")
                || s.equals("navigating") || s.equals("taptoresumenavigation")
                || s.equals("taptoopenmaps") || s.equals("taptoreturntonavigation");
    }

    private static String clean(CharSequence raw) {
        if (raw == null) return "";
        int end = Math.min(raw.length(), 180);
        if (end > 0 && Character.isHighSurrogate(raw.charAt(end - 1))) end--;
        return raw.subSequence(0, end).toString()
                .replaceAll("[\\p{Cntrl}\\p{Cf}\\s]+", " ").trim();
    }
}
