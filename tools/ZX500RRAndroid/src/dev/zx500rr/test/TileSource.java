package dev.zx500rr.test;

import android.graphics.Bitmap;

/** XYZ coordinates, WGS-84/Web Mercator. Bitmaps are borrowed, never recycled by the caller. */
interface TileSource {
    Bitmap tile(int z, int x, int y);
    int minZoom();
    int maxZoom();
    String attribution();
    default String status() { return ""; }
    default void beginFrame() {}
    default void endFrame() {}
    default int zoomFor(int requested) { return Math.min(maxZoom(), Math.max(minZoom(), requested)); }
    void close();
}
