package com.shaforostoff.dcimsort.codec;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.os.Build;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * Full-flavor implementation backed by {@code libdcimsort_codecs.so} (jpegli, and optionally
 * libavif + aom when built with {@code -DENABLE_AVIF=ON}).
 *
 * <p>JPEG accepts an ARGB_8888 {@link Bitmap}; AVIF additionally accepts an optional gain map
 * (contents bitmap + {@link GainmapMeta}) and an EXIF TIFF block that libavif embeds directly.
 */
public final class NativeCodecs {
    private static final String TAG = "NativeCodecs";
    private static final boolean LOADED;

    static {
        boolean ok = false;
        // The real codecs are only built for arm64-v8a; 32-bit devices carry just a stub .so (present
        // solely so Google Play lets them install). Skip loading on those devices and fall back to the
        // pure-Java paths, mirroring the lite flavor. Guarding on the 64-bit ABI list avoids loading
        // (and then calling into) the stub, which has none of the JNI symbols.
        if (Build.SUPPORTED_64_BIT_ABIS.length > 0) {
            try {
                System.loadLibrary("dcimsort_codecs");
                ok = true;
            } catch (Throwable t) {
                Log.e(TAG, "Failed to load native codecs", t);
            }
        }
        LOADED = ok;
    }

    /** ICC profile per color space; a null value means Skia couldn't describe it. */
    private static final Map<ColorSpace, byte[]> iccCache = new HashMap<>();

    private NativeCodecs() {}

    /**
     * The JPEG input and the ICC profile describing it (null for sRGB). Wide-gamut SDR sources
     * (e.g. Display P3 camera photos) keep their pixels and get their profile embedded; HDR
     * transfers (HLG/PQ squeezed into 8 bits) and spaces with no profile are converted to sRGB.
     */
    private static final class Tagged {
        final Bitmap bmp;
        final byte[] icc;
        Tagged(Bitmap bmp, byte[] icc) { this.bmp = bmp; this.icc = icc; }
        void recycleIfCopy(Bitmap original) { if (bmp != original) bmp.recycle(); }
    }

    private static Tagged tag(Bitmap b) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return new Tagged(b, null);
        ColorSpace cs = b.getColorSpace();
        if (cs == null || cs.isSrgb()) return new Tagged(b, null);
        byte[] icc = isHdr(cs) ? null : iccProfile(cs);
        if (icc != null) return new Tagged(b, icc);
        Bitmap srgb = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ARGB_8888,
                b.hasAlpha(), ColorSpace.get(ColorSpace.Named.SRGB));
        new Canvas(srgb).drawBitmap(b, 0, 0, null); // Canvas converts between color spaces
        return new Tagged(srgb, null);
    }

    private static boolean isHdr(ColorSpace cs) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                && (cs.equals(ColorSpace.get(ColorSpace.Named.BT2020_HLG))
                || cs.equals(ColorSpace.get(ColorSpace.Named.BT2020_PQ)));
    }

    /**
     * Skia already writes a correct ICC profile for any RGB color space when it encodes a JPEG,
     * so encode a 1x1 bitmap in {@code cs} and lift the profile out of its APP2 segments.
     */
    private static synchronized byte[] iccProfile(ColorSpace cs) {
        if (iccCache.containsKey(cs)) return iccCache.get(cs);
        byte[] icc = null;
        try {
            Bitmap probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888, false, cs);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            probe.compress(Bitmap.CompressFormat.JPEG, 90, bos);
            probe.recycle();
            icc = extractIcc(bos.toByteArray());
        } catch (Throwable t) {
            Log.w(TAG, "No ICC profile for " + cs.getName(), t);
        }
        iccCache.put(cs, icc);
        return icc;
    }

    private static final byte[] ICC_SIG = "ICC_PROFILE\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /** Concatenates the ICC chunks of a JPEG's APP2 "ICC_PROFILE" segments; null if none. */
    static byte[] extractIcc(byte[] jpeg) {
        ByteArrayOutputStream icc = new ByteArrayOutputStream();
        int i = 2; // past SOI
        while (i + 4 <= jpeg.length && (jpeg[i] & 0xFF) == 0xFF) {
            int marker = jpeg[i + 1] & 0xFF;
            if (marker == 0xDA) break; // start of scan: no more headers
            int len = ((jpeg[i + 2] & 0xFF) << 8) | (jpeg[i + 3] & 0xFF);
            int body = i + 4, end = i + 2 + len;
            if (end > jpeg.length) break;
            // body: "ICC_PROFILE\0", chunk number, chunk count, then profile bytes
            if (marker == 0xE2 && len >= 2 + ICC_SIG.length + 2 && startsWith(jpeg, body, ICC_SIG)) {
                int data = body + ICC_SIG.length + 2;
                icc.write(jpeg, data, end - data);
            }
            i = end;
        }
        return icc.size() > 0 ? icc.toByteArray() : null;
    }

    private static boolean startsWith(byte[] a, int off, byte[] prefix) {
        for (int k = 0; k < prefix.length; k++) if (a[off + k] != prefix[k]) return false;
        return true;
    }

    // jpegli's error handler calls exit(), so inputs it would reject must never reach it.
    private static boolean fitsJpeg(Bitmap b) {
        return b.getWidth() <= 65500 && b.getHeight() <= 65500;
    }

    public static boolean avifAvailable() {
        return LOADED && nativeAvifAvailable();
    }

    public static boolean jpegliAvailable() {
        return LOADED;
    }

    /**
     * Encodes {@code base} (ARGB_8888) to AVIF at {@code out}.
     *
     * @param gainmapContents optional gain-map bitmap (ARGB_8888); null for SDR.
     * @param meta            gain-map metadata; ignored when {@code gainmapContents} is null.
     * @param quality         0..100 (mapped to libavif quantizers natively).
     * @param exifTiff        optional raw TIFF/Exif block to embed; null to omit.
     */
    public static boolean encodeAvif(Bitmap base, Bitmap gainmapContents, GainmapMeta meta,
                                     int quality, byte[] exifTiff, File out) {
        if (!LOADED || base == null || out == null) return false;
        try {
            return nativeEncodeAvif(base, gainmapContents, meta, quality, exifTiff,
                    out.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "AVIF encode failed", t);
            return false;
        }
    }

    public static boolean encodeJpeg(Bitmap base, int quality, File out) {
        if (!LOADED || base == null || out == null || !fitsJpeg(base)) return false;
        Tagged t = null;
        try {
            t = tag(base);
            return nativeEncodeJpeg(t.bmp, quality, t.icc, out.getAbsolutePath());
        } catch (Throwable e) {
            Log.e(TAG, "JPEG encode failed", e);
            return false;
        } finally {
            if (t != null) t.recycleIfCopy(base);
        }
    }

    /**
     * Encodes a UltraHDR JPEG (JPEG_R): primary base JPEG + gainmap JPEG stitched with MPF and
     * XMP (hdrgm namespace). EXIF is embedded during encode so MPF offsets stay stable.
     *
     * @param gainmap  gainmap contents bitmap (RGBA_8888 or ALPHA_8).
     * @param meta     gainmap metadata; must not be null.
     * @param exifTiff optional raw TIFF/Exif block to embed; null to omit.
     */
    public static boolean encodeJpegR(Bitmap base, Bitmap gainmap, GainmapMeta meta,
                                      int quality, byte[] exifTiff, File out) {
        if (!LOADED || base == null || gainmap == null || meta == null || out == null
                || !fitsJpeg(base) || !fitsJpeg(gainmap)) return false;
        Tagged t = null;
        try {
            t = tag(base);
            return nativeEncodeJpegR(t.bmp, gainmap, meta, quality, t.icc, exifTiff,
                    out.getAbsolutePath());
        } catch (Throwable e) {
            Log.e(TAG, "JPEG_R encode failed", e);
            return false;
        } finally {
            if (t != null) t.recycleIfCopy(base);
        }
    }

    /**
     * Asks the native allocator to release cached free memory back to the OS. Call once after a
     * compression batch finishes; it's a no-op on any harm and safe to call when unloaded. Does
     * nothing for decoded {@link Bitmap}s (those live on the graphics heap, not the malloc heap).
     */
    public static void purgeMemory() {
        if (!LOADED) return;
        try {
            nativePurgeMemory();
        } catch (Throwable t) {
            Log.w(TAG, "purgeMemory failed", t);
        }
    }

    private static native void nativePurgeMemory();

    private static native boolean nativeAvifAvailable();

    private static native boolean nativeEncodeAvif(Bitmap base, Bitmap gainmapContents,
                                                   GainmapMeta meta, int quality, byte[] exifTiff,
                                                   String outPath);

    private static native boolean nativeEncodeJpeg(Bitmap base, int quality, byte[] icc,
                                                   String outPath);

    private static native boolean nativeEncodeJpegR(Bitmap base, Bitmap gainmap, GainmapMeta meta,
                                                    int quality, byte[] icc, byte[] exifTiff,
                                                    String outPath);
}
