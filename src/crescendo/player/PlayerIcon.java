package crescendo.player;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

import androidx.core.graphics.PathParser;

import org.telegram.messenger.AndroidUtilities;

import java.util.HashMap;

public class PlayerIcon extends Drawable {

    public static final String CHEVRON_DOWN = "M6 9l6 6 6-6";
    public static final String MORE = circle(12, 5, 1.8f) + circle(12, 12, 1.8f) + circle(12, 19, 1.8f);
    public static final String HEART = "M12 20.5s-7.5-4.6-7.5-10.3A4.3 4.3 0 0 1 12 7.6a4.3 4.3 0 0 1 7.5 2.6c0 5.7-7.5 10.3-7.5 10.3z";
    public static final String SHUFFLE = "M16 4h4v4M4 20L20 4M20 16v4h-4M14.5 14.5L20 20M4 4l5 5";
    public static final String REPEAT = "M17 2l3 3-3 3M4 11V9a4 4 0 0 1 4-4h12M7 22l-3-3 3-3M20 13v2a4 4 0 0 1-4 4H4";
    // The 13.1.1 app's transport glyph set (Phase 104): player_new_shuffle / repeatall /
    // repeatone from its resources, 84-unit viewports, fill paths only. Each file carries 2-3
    // <path> elements; they concatenate into one d-string and PathParser keeps every M...Z
    // contour. repeatone's third path is its "1" numeral.
    public static final String SHUFFLE_M3 =
            "M57 20.1619C57 19.3095 57.998 18.8481 58.6475 19.4002L68.5928 27.8533C69.0662 28.2557 69.062 28.9877 68.584 29.3846L58.6387 37.6394C57.987 38.1802 57.0001 37.7168 57 36.8699V30.9998C52.6676 31 49.8893 32.1968 47.7119 33.9695C45.4084 35.8451 43.6596 38.4414 41.5156 41.6414C37.2658 47.9845 32.0656 55.686 19.1074 58.9256C17.7681 59.2603 16.4102 58.4455 16.0752 57.1062C15.7403 55.7668 16.5551 54.409 17.8945 54.074C28.9359 51.3137 33.2363 45.015 37.3613 38.8582C39.4047 35.8084 41.5626 32.5295 44.5557 30.0926C47.6748 27.5531 51.5836 26 57 25.9998V20.1619Z"
            + " M56.9993 46.1625C56.9993 45.3103 57.9973 44.8484 58.6468 45.3998L68.5921 53.8539C69.0655 54.2564 69.0614 54.9884 68.5833 55.3852L58.638 63.6401C57.9864 64.1804 56.9996 63.717 56.9993 62.8705V56.9995C51.7046 56.9994 47.8894 55.4756 44.8421 52.9916C43.5977 51.9772 42.5003 50.8125 41.4944 49.5825C42.6295 48.1415 43.6275 46.7177 44.5462 45.3715C45.6409 46.8302 46.7342 48.0845 48.0003 49.1166C50.1091 50.8356 52.7944 51.9994 56.9993 51.9995V46.1625Z"
            + " M16.5628 26.9409C16.8714 25.5954 18.2123 24.7547 19.5579 25.0629C27.082 26.7872 31.9932 30.0183 35.6145 33.6342C34.8937 34.6487 34.2409 35.6266 33.6409 36.5131C33.337 36.9622 33.0337 37.4046 32.7327 37.8422C29.5293 34.4303 25.282 31.5038 18.4407 29.936C17.0952 29.6273 16.2544 28.2865 16.5628 26.9409Z";
    public static final String REPEAT_ALL_M3 =
            "M66.0411 35.2723C67.2712 35.0965 68.4112 35.9514 68.587 37.1814C69.6656 44.7323 67.795 50.7849 64.1885 54.9685C60.6103 59.1191 55.4733 61.2498 50.3594 61.2498H29.8594V67.3367C29.8594 68.1891 28.8614 68.6505 28.212 68.0984L18.2666 59.6453C17.7933 59.2429 17.7974 58.5109 18.2754 58.114L28.2207 49.8592C28.8724 49.3185 29.8592 49.782 29.8594 50.6287V56.7498H50.3594C54.2452 56.7498 58.1086 55.13 60.7803 52.031C63.4236 48.9648 65.053 44.2668 64.1319 37.8181C63.9562 36.5881 64.811 35.4481 66.0411 35.2723Z"
            + " M54.1407 16.6619C54.1407 15.8095 55.1386 15.3481 55.7881 15.9002L65.7334 24.3533C66.2068 24.7557 66.2027 25.4877 65.7247 25.8846L55.7793 34.1394C55.1277 34.6802 54.1407 34.2167 54.1407 33.3699V27.2498H33.6407C29.7548 27.2498 25.8915 28.8694 23.2198 31.9685C20.5766 35.0348 18.947 39.7328 19.8682 46.1814C20.0437 47.4114 19.189 48.5515 17.959 48.7273C16.7291 48.903 15.5891 48.048 15.4131 46.8181C14.3344 39.2673 16.2052 33.2147 19.8116 29.031C23.3898 24.8803 28.5267 22.7498 33.6407 22.7498H54.1407V16.6619Z";
    public static final String REPEAT_ONE_M3 =
            "M66.169 44.9842C66.4537 43.7747 67.6655 43.0248 68.875 43.3094C70.0845 43.5941 70.8344 44.8059 70.5499 46.0154C68.2824 55.651 60.2753 61.2498 50.3594 61.2498H29.8594V67.3367C29.8594 68.1891 28.8614 68.6505 28.212 68.0984L18.2666 59.6453C17.7933 59.2429 17.7974 58.5109 18.2754 58.114L28.2207 49.8592C28.8724 49.3185 29.8592 49.782 29.8594 50.6287V56.7498H50.3594C58.4432 56.7498 64.4362 52.348 66.169 44.9842Z"
            + " M42.3594 16.6619C42.3594 15.8095 43.3574 15.3481 44.0069 15.9002L53.9522 24.3533C54.4256 24.7557 54.4214 25.4877 53.9434 25.8846L43.9981 34.1394C43.3464 34.6802 42.3595 34.2167 42.3594 33.3699V27.2498H33.6407C29.7548 27.2498 25.8915 28.8694 23.2198 31.9685C20.5766 35.0348 18.947 39.7328 19.8682 46.1814C20.0437 47.4114 19.189 48.5516 17.959 48.7273C16.7291 48.903 15.5891 48.048 15.4131 46.8181C14.3344 39.2673 16.2052 33.2147 19.8116 29.031C23.3898 24.8803 28.5267 22.7498 33.6407 22.7498H42.3594V16.6619Z"
            + " M68.4034 18.5017C68.4497 18.5026 68.4959 18.5052 68.542 18.5086C68.582 18.5115 68.6217 18.5146 68.6612 18.5193C68.7018 18.5243 68.742 18.5309 68.7823 18.5379C68.8216 18.5446 68.8608 18.5508 68.8995 18.5594C68.9386 18.568 68.977 18.5791 69.0157 18.5896C69.059 18.6014 69.1022 18.6127 69.1446 18.6267C69.172 18.6358 69.1986 18.647 69.2256 18.657C69.2739 18.6749 69.3223 18.692 69.3692 18.7127C69.4001 18.7263 69.4296 18.7427 69.46 18.7576C69.5001 18.7773 69.5403 18.7964 69.5791 18.8181C69.6131 18.8371 69.6457 18.8582 69.6788 18.8787C69.7136 18.9004 69.7486 18.9217 69.7823 18.9451C69.8167 18.9689 69.8496 18.9947 69.8829 19.0203C69.9125 19.0431 69.9422 19.0655 69.9707 19.0896C70.0029 19.1168 70.0336 19.1457 70.0645 19.1746C70.0948 19.2029 70.1255 19.2307 70.1543 19.2605C70.1807 19.2878 70.2052 19.3168 70.2305 19.3455C70.2587 19.3773 70.287 19.4089 70.3135 19.4422C70.3366 19.4712 70.358 19.5017 70.3799 19.532C70.4102 19.5736 70.4401 19.6155 70.4678 19.659C70.4743 19.6692 70.482 19.6789 70.4883 19.6892C70.4965 19.7025 70.5029 19.7169 70.5108 19.7303C70.5378 19.776 70.5638 19.8223 70.5879 19.8699C70.603 19.8996 70.6171 19.9297 70.6309 19.9598C70.6515 20.0047 70.6706 20.0502 70.6885 20.0965C70.7008 20.128 70.7128 20.1594 70.7237 20.1912C70.7384 20.2343 70.7513 20.278 70.7637 20.3221C70.7747 20.361 70.785 20.4 70.794 20.4392C70.8027 20.4774 70.8105 20.5157 70.8174 20.5545C70.8255 20.599 70.8324 20.6435 70.8379 20.6883C70.8422 20.7226 70.8458 20.757 70.8487 20.7918C70.853 20.8436 70.8555 20.8953 70.8565 20.9471C70.8568 20.9645 70.8594 20.9823 70.8594 20.9998V35.9998C70.8592 37.3803 69.74 38.4998 68.3594 38.4998C66.9789 38.4998 65.8596 37.3803 65.8594 35.9998V25.4734L63.17 27.1287C61.9943 27.852 60.4542 27.4857 59.7305 26.3103C59.007 25.1346 59.3734 23.5947 60.5489 22.8709L67.0489 18.8709C67.0651 18.8609 67.0823 18.8521 67.0987 18.8426C67.1415 18.8175 67.1851 18.7938 67.2295 18.7713C67.2597 18.756 67.2899 18.7413 67.3204 18.7273C67.3653 18.7068 67.4108 18.6877 67.4571 18.6697C67.4886 18.6575 67.52 18.6454 67.5518 18.6346C67.5952 18.6197 67.6392 18.607 67.6836 18.5945C67.7216 18.5838 67.7596 18.574 67.7979 18.5652C67.8367 18.5563 67.8756 18.5479 67.9151 18.5408C67.9593 18.5328 68.0035 18.5258 68.0479 18.5203C68.0822 18.516 68.1167 18.5124 68.1514 18.5096C68.2032 18.5053 68.2549 18.5028 68.3067 18.5017C68.3242 18.5014 68.3418 18.4998 68.3594 18.4998C68.3741 18.4998 68.3888 18.5015 68.4034 18.5017Z";
    public static final String PREV = roundRect(5, 5.5f, 2.6f, 13, 1.2f) + "M19 6.6v10.8a1 1 0 0 1-1.55.84l-8.1-5.4a1 1 0 0 1 0-1.68l8.1-5.4A1 1 0 0 1 19 6.6z";
    public static final String NEXT = roundRect(16.4f, 5.5f, 2.6f, 13, 1.2f) + "M5 6.6v10.8a1 1 0 0 0 1.55.84l8.1-5.4a1 1 0 0 0 0-1.68l-8.1-5.4A1 1 0 0 0 5 6.6z";
    public static final String PLAY = "M8 5.8v12.4a1 1 0 0 0 1.54.84l9.6-6.2a1 1 0 0 0 0-1.68l-9.6-6.2A1 1 0 0 0 8 5.8z";
    public static final String PAUSE = roundRect(6, 5, 4.6f, 14, 1.6f) + roundRect(13.4f, 5, 4.6f, 14, 1.6f);
    public static final String SPEED = "M12 14l3.5-3.5M4.6 18a8.5 8.5 0 1 1 14.8 0";
    public static final String LYRICS = "M4 6h12M4 11h16M4 16h9";
    public static final String QUEUE = "M4 6h12M4 11h12M4 16h7M15 14v6l5-3z";
    public static final String NOTE = "M9 17V5l11-2v12" + circle(6.5f, 17, 2.5f) + circle(17.5f, 15, 2.5f);
    public static final String CLOSE = "M6 6l12 12M18 6L6 18";
    public static final String CHECK = "M4.5 12.5l5 5L19.5 7.5";
    // lucide's rotate-ccw — the equalizer's reset control.
    public static final String RESET = "M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8" + "M3 3v5h5";
    // Phase 107's queue header: the app's outline_header_search redrawn on our stroke grid
    // (its file is a 72-viewport fill), and msg_add / player_new_order riding their Solar
    // stroke variants (1.67 stroke there, our 2 here — the buttons draw at 18 dp).
    public static final String SEARCH = circle(11, 11, 7) + "M16 16l4.4 4.4";
    public static final String ADD = "M12 5v14M5 12h14";
    public static final String ORDER = "M16 18V6M12 10l4-4 4 4M8 6v12M4 14l4 4 4-4";

    private static final HashMap<String, Path> cache = new HashMap<>();

    private final Path strokePath;
    private final Path fillPath;
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int size;
    private final int viewport;
    private boolean fillStroke;

    public PlayerIcon(String stroke, String fill, int sizeDp) {
        this(stroke, fill, sizeDp, 24);
    }

    public PlayerIcon(String stroke, String fill, int sizeDp, int viewportUnits) {
        strokePath = stroke == null ? null : path(stroke);
        fillPath = fill == null ? null : path(fill);
        size = AndroidUtilities.dp(sizeDp);
        viewport = viewportUnits;
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setStrokeWidth(2f);
        fillPaint.setStyle(Paint.Style.FILL);
    }

    public static PlayerIcon stroke(String d, int sizeDp) {
        return new PlayerIcon(d, null, sizeDp);
    }

    public static PlayerIcon fill(String d, int sizeDp) {
        return new PlayerIcon(null, d, sizeDp);
    }

    /** The 13.1.1 app's transport vectors: 84-unit viewports (Phase 104). */
    public static PlayerIcon m3fill(String d, int sizeDp) {
        return new PlayerIcon(null, d, sizeDp, 84);
    }

    public static String circle(float cx, float cy, float r) {
        return "M" + (cx - r) + " " + cy + "a" + r + " " + r + " 0 1 0 " + (2 * r) + " 0a" + r + " " + r + " 0 1 0 " + (-2 * r) + " 0z";
    }

    public static String roundRect(float x, float y, float w, float h, float r) {
        return "M" + (x + r) + " " + y + "h" + (w - 2 * r) + "a" + r + " " + r + " 0 0 1 " + r + " " + r
                + "v" + (h - 2 * r) + "a" + r + " " + r + " 0 0 1 " + (-r) + " " + r
                + "h" + (2 * r - w) + "a" + r + " " + r + " 0 0 1 " + (-r) + " " + (-r)
                + "v" + (2 * r - h) + "a" + r + " " + r + " 0 0 1 " + r + " " + (-r) + "z";
    }

    private static Path path(String d) {
        Path p = cache.get(d);
        if (p == null) {
            p = PathParser.createPathFromPathData(d);
            cache.put(d, p);
        }
        return p;
    }

    public void setColor(int color) {
        if (strokePaint.getColor() != color || fillPaint.getColor() != color) {
            strokePaint.setColor(color);
            fillPaint.setColor(color);
            invalidateSelf();
        }
    }

    public void setFillStroke(boolean fill) {
        if (fillStroke != fill) {
            fillStroke = fill;
            invalidateSelf();
        }
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        canvas.save();
        canvas.translate(b.centerX() - size / 2f, b.centerY() - size / 2f);
        float k = size / (float) viewport;
        canvas.scale(k, k);
        if (fillPath != null) {
            canvas.drawPath(fillPath, fillPaint);
        }
        if (strokePath != null) {
            if (fillStroke) {
                canvas.drawPath(strokePath, fillPaint);
            }
            canvas.drawPath(strokePath, strokePaint);
        }
        canvas.restore();
    }

    @Override
    public void setAlpha(int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        strokePaint.setAlpha(a);
        fillPaint.setAlpha(a);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        strokePaint.setColorFilter(colorFilter);
        fillPaint.setColorFilter(colorFilter);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        return size;
    }

    @Override
    public int getIntrinsicHeight() {
        return size;
    }
}
