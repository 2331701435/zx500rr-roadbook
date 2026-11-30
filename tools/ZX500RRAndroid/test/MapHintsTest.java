package dev.zx500rr.test;

import java.util.HashMap;
import java.util.Map;

public class MapHintsTest {
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    public static void main(String[] args) {
        String amap = MapHintText.source("com.autonavi.minimap");
        String baidu = MapHintText.source("com.baidu.BaiduMap");
        String google = MapHintText.source("com.google.android.apps.maps");
        check(amap != null && baidu != null && google != null, "three allowlisted packages");
        check(MapHintText.source("com.autonavi.minimap.clone") == null, "exact packages");
        check(!MapHintText.mayRead("promo", true) && !MapHintText.mayRead(null, false),
                "skip extras before reading when category or ongoing is ineligible");
        MapHintText turn = MapHintText.select(amap, null, true, "300 米后右转", "进入建设大道", null);
        check(turn != null && turn.title.equals("300 米后右转") && turn.detail.equals("进入建设大道"), "mandarin maneuver");
        MapHintText another = MapHintText.select(amap, null, true, "300 米后右转", "进入建设大道", null);
        check(turn.sameText(another), "deduplicate visible strings");
        MapHintText localized = MapHintText.select(google,"navigation",false,"次を左へ","国道１号",null);
        check(localized != null && localized.title.equals("次を左へ"), "explicit navigation language independent");
        MapHintText bilingual = MapHintText.select(google,"service",true,"In 400 ft","Turn left onto Main St",null);
        check(bilingual != null && bilingual.detail.equals("Turn left onto Main St"), "English actionable text");
        MapHintText branded = MapHintText.select(baidu,"navigation",true,"百度地图","200 米后靠左行驶",null);
        check(branded != null && branded.title.equals("200 米后靠左行驶") && branded.detail.isEmpty(),"remove brand heading");
        check(MapHintText.select(amap,"navigation",true,"高德地图","导航中，请点击返回导航",null)==null,"no turn status");
        check(MapHintText.select(google,"navigation",true,"Google Maps","Sensitive notification content hidden",null)==null,
                "redacted text is not a map hint");
        check(MapHintText.select(amap,null,true,"下载中","剩余 1 分钟",null)==null,"ongoing download");
        check(MapHintText.select(amap,null,true,"向右转赢优惠券","距解放路 200 米",null)==null,"reject promotional text");
        check(MapHintText.select(baidu,null,true,"已添加收藏","解放路",null)==null,"ignore saved place");
        check(MapHintText.select(google,null,true,"Take the survey",null,null)==null,"non-navigation take verb");
        check(MapHintText.select(null,"navigation",true,"Turn left",null,null)==null,"unapproved package");
        Map<String,MapHintText.Candidate> entries = new HashMap<>();
        entries.put("a",new MapHintText.Candidate("a",10,turn));
        entries.put("b",new MapHintText.Candidate("b",20,bilingual));
        check(MapHintText.latest(entries).text == bilingual, "show latest notification");
        entries.remove("b");
        check(MapHintText.latest(entries).text == turn, "restore other active notification on removal");
        entries.clear();
        check(MapHintText.latest(entries) == null,"wait after last notification disappears");
        System.out.println("Map notification allowlist, content, redaction and selection tests passed.");
    }
}
