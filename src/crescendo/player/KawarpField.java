package crescendo.player;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ColorSpace;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.Half;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Locale;

/**
 * The domain-warped background the mobile app draws on API 33 and up: a 1:1 port of
 * {@code @kawarp/core} 1.2.0 (MIT), the library behind {@code KawarpBackground.kt}.
 *
 * <p>Two clocks, not one. A cover change is blurred once — downsampled to 128×128 and run through
 * eight Kawase passes — and stored as a half-float texture so the gradient does not band. Every
 * frame then does a single fused AGSL pass over that pair of textures: the domain warp, the
 * crossfade between the previous cover and the new one, and the reference's output filter. Nothing
 * is blurred per frame; the drift comes entirely from the noise field moving through the texture.
 *
 * <p>The reference renders into WebGL's default 300×150 backbuffer and lets CSS stretch the result
 * over the page, which is also why the cover shows upside down. The backbuffer is reproduced by
 * {@code LyricsBackgroundView}'s raster view: a 300×150 view on a hardware layer, scaled up over
 * the field, so the shader fills ~45 000 layer pixels and the GPU stretches the finished texture -
 * the app's own pipeline (KawarpBackground.kt rasterises into a fixed 300×150 offscreen layer and
 * scales it bilinearly). A plain hardware Bitmap cannot be drawn into at all on this API ("can't
 * create mutable bitmap with Config.HARDWARE"), so the layer is the raster rather than a bitmap.
 * Where the canvas handed down is software, or the driver refuses the shader, the field falls back
 * to the blurred cover itself.
 *
 * <p>Below API 33 nothing here is reachable; {@link #isSupported()} guards the caller, which keeps
 * {@code LyricsBackgroundView}'s polygon field as the fallback rather than the target.
 */
final class KawarpField {

    /**
     * The tag {@code adb logcat | grep Crescendo} finds. {@code FileLog} would be the codebase's
     * usual route, but its debug calls are gated by {@code BuildVars.LOGS_ENABLED} and this ships in
     * a release build, so the line would never be written; which of the two draw paths is live is
     * exactly what has to be readable from the device.
     */
    private static final String LOG_TAG = "Crescendo";

    /** The blurred cover is this many pixels square, matching the library's FBO size. */
    static final int TEXTURE = 128;
    /** The reference's canvas is never sized, so WebGL's 300×150 default is what it draws into. */
    static final int CANVAS_WIDTH = 300;
    static final int CANVAS_HEIGHT = 150;
    /** Eight passes is the library default, and what the reference's 60% blur maps to. */
    static final int BLUR_PASSES = 8;
    /** Crossfade of a cover change; the library doubles it to a second after the first one. */
    private static final float TRANSITION_MS = 500f;
    private static final float TRANSITION_LATER_MS = 1000f;
    /** The saturation the reference asks for. */
    private static final float SATURATION = 1.5f;
    private static final float DITHERING = 0.008f;
    private static final float WARP_INTENSITY = 1f;
    private static final float SCALE = 1f;
    /** The Brightness stop's lift ceiling (the walk's first round): the raw 1.55 washed out. */
    private static final float UBRIGHT_MAX = 1.35f;
    /**
     * The rest floors (Phase 119): the paused field's drift and envelopes decay past these and the
     * frame clock drops. REST_SPEED 0.005 advances ~0.04 ms of warp per frame - sub-pixel forever;
     * the chase (0.05/frame) crosses it about a second after pause at 120 fps, ~3.5 s under the
     * Effects 30 fps cap (the chase is per-frame, so the wall time scales with the cap).
     * ENVELOPE_FLOOR lets a pause mid-decay run bloom's 0.9 s tau through the settle frames first;
     * at rest the frozen uniforms hold the pause moment's look (the energy follower freezes with
     * the analyzer silent, so nothing shifts - the frame is still either way).
     */
    private static final float REST_SPEED = 0.005f;
    private static final float ENVELOPE_FLOOR = 0.02f;

    /**
     * The Energy stop's clock (Phase 141) — BackgroundMotionTuning's constants, minus three
     * on purpose. MOTION_INTENSITY 1.5 is not ported: upstream scales both the rate and the
     * zoom with it onto a clock whose neutral lands at ~2.16 warp-time per second, while ours
     * idles at 1.0 (every other stop's look), so the raw 0.66–2.76 span brackets today's
     * drift instead of starting at it. PAUSED_RATE 0.1 is not ported: our pause is a full
     * stop (Phase 119, the recorded divergence). PLAY_EASE / FOLLOW_EASE / MAX_FRAME_STEP
     * have no separate port: the base clock's 0.05/frame chase and the view's 0.05 s dt clamp
     * already cover them.
     */
    private static final float ENERGY_RATE_QUIET = 0.66f;       // RATE_QUIET
    private static final float ENERGY_RATE_LOUD = 2.76f;        // RATE_LOUD
    private static final float ENERGY_RATE_UNANALYZED = 1.44f;  // RATE_UNANALYZED
    private static final float ENERGY_NEUTRAL = 0.35f;          // NEUTRAL_ENERGY — the seed

    /**
     * The flow's attack, per source (Phase 86 Part D). Upstream's 1.1 s rides Spotify's
     * pre-segmented envelope — the document's map is exact and pre-smoothed at segment scale,
     * so the walk r6 word-response problem it fixed does not exist there — and that is the
     * document's attack now. The live fallback keeps the walk r6's 3.0 s (the reader's walk
     * verdict was section-level response, not word-level, and the temporal damping belongs to
     * the live signal; the slew follower's ~1 s head start keeps its arrivals responsive —
     * the one-line walk dial if it ever reads too slow). The release keeps upstream's 2.8 s
     * both ways.
     */
    private static final float ENERGY_ATTACK_DOCUMENT = 1.1f;   // ENERGY_ATTACK (BackgroundMotion.kt:36)
    private static final float ENERGY_ATTACK = 3.0f;            // the live fallback's (walk r6)
    private static final float ENERGY_RELEASE = 2.8f;           // ENERGY_RELEASE
    private static final float ENERGY_SCALE_PER = 0.025f;       // SCALE_PER_ENERGY

    /**
     * The library's BLEND, DOMAIN_WARP and OUTPUT passes fused into one shader, plus the reference's
     * {@code saturate(2.5) brightness(0.65)} filter over the whole page — all pure functions of the
     * coordinate, so composing them costs nothing.
     */
    private static final String AGSL = String.join("\n",
            "uniform float2 uResolution;",
            "uniform float uTime;",
            "uniform float uBlend;",
            "uniform float uIntensity;",
            "uniform float uSaturation;",
            "uniform float uDithering;",
            "uniform float uScale;",
            "uniform float uBright;",
            "uniform shader texCur;",
            "uniform shader texNext;",
            "",
            "const float BLUR_SIZE = 128.0;",
            "// The reference never sizes its canvas, so WebGL draws into the default 300x150",
            "// backbuffer and CSS stretches it over the page.",
            "const float2 CANVAS_SIZE = float2(300.0, 150.0);",
            "",
            "float3 mod289v3(float3 x) { return x - floor(x * (1.0 / 289.0)) * 289.0; }",
            "float2 mod289v2(float2 x) { return x - floor(x * (1.0 / 289.0)) * 289.0; }",
            "float3 permute(float3 x) { return mod289v3(((x * 34.0) + 1.0) * x); }",
            "",
            "float snoise(float2 v) {",
            "    const float4 C = float4(0.211324865405187, 0.366025403784439,",
            "                            -0.577350269189626, 0.024390243902439);",
            "    float2 i  = floor(v + dot(v, C.yy));",
            "    float2 x0 = v - i + dot(i, C.xx);",
            "    float2 i1 = (x0.x > x0.y) ? float2(1.0, 0.0) : float2(0.0, 1.0);",
            "    float4 x12 = x0.xyxy + C.xxzz;",
            "    x12.xy -= i1;",
            "    i = mod289v2(i);",
            "    float3 p = permute(permute(i.y + float3(0.0, i1.y, 1.0)) + i.x + float3(0.0, i1.x, 1.0));",
            "    float3 m = max(0.5 - float3(dot(x0, x0), dot(x12.xy, x12.xy), dot(x12.zw, x12.zw)), 0.0);",
            "    m = m * m; m = m * m;",
            "    float3 x = 2.0 * fract(p * C.www) - 1.0;",
            "    float3 h = abs(x) - 0.5;",
            "    float3 ox = floor(x + 0.5);",
            "    float3 a0 = x - ox;",
            "    m *= 1.79284291400159 - 0.85373472095314 * (a0 * a0 + h * h);",
            "    float3 g;",
            "    g.x = a0.x * x0.x + h.x * x0.y;",
            "    g.y = a0.y * x12.x + h.y * x12.y;",
            "    g.z = a0.z * x12.z + h.z * x12.w;",
            "    return 130.0 * dot(m, g);",
            "}",
            "",
            "float hash(float3 p) {",
            "    p = fract(p * 0.1031);",
            "    p += dot(p, p.zyx + 31.32);",
            "    return fract((p.x + p.y) * p.z);",
            "}",
            "",
            "half4 main(float2 fragCoord) {",
            "    // WebGL texcoords start at the bottom-left, and the cover is uploaded without",
            "    // flipping, so it shows upside down, as in a browser. Same here.",
            "    float2 vTexCoord = float2(fragCoord.x / uResolution.x, 1.0 - fragCoord.y / uResolution.y);",
            "",
            "    // OUTPUT pass uv-scale, applied up front (warp is pure in uv, so order commutes)",
            "    float2 uv = clamp((vTexCoord - 0.5) / uScale + 0.5, 0.0, 1.0);",
            "",
            "    // DOMAIN_WARP pass",
            "    float t = uTime * 0.05;",
            "    float2 center = uv - 0.5;",
            "    float centerWeight = 1.0 - smoothstep(0.0, 0.7, length(center));",
            "    float n1 = snoise(uv * 0.35 + float2(t, t * 0.7));",
            "    float n2 = snoise(uv * 0.35 + float2(-t * 0.8, t * 0.5) + float2(50.0, 50.0));",
            "    float n3 = snoise(uv * 0.9 + float2(t * 1.2, -t) + float2(100.0, 0.0));",
            "    float n4 = snoise(uv * 0.9 + float2(-t, t * 1.1) + float2(0.0, 100.0));",
            "    float2 warp = float2(n1 * 0.65 + n3 * 0.35, n2 * 0.65 + n4 * 0.35) * centerWeight;",
            "    float2 warpedUV = clamp(uv + warp * uIntensity, 0.0, 1.0);",
            "",
            "    // BLEND pass, fused: sample both album textures at the warped coordinate.",
            "    float2 texPos = warpedUV * BLUR_SIZE;",
            "    half4 c1 = texCur.eval(texPos);",
            "    half4 c2 = texNext.eval(texPos);",
            "    half4 color = mix(c1, c2, half(uBlend));",
            "",
            "    // OUTPUT pass: vignette, saturation, dithering (in canvas texcoord space)",
            "    float2 vc = vTexCoord - 0.5;",
            "    float vignette = 1.0 - dot(vc, vc) * 0.3;",
            "    color.rgb *= half(vignette);",
            "    half gray = dot(color.rgb, half3(0.299, 0.587, 0.114));",
            "    color.rgb = mix(half3(gray), color.rgb, half(uSaturation));",
            "    float frame = floor(uTime * 60.0);",
            "    float2 grid = vTexCoord * CANVAS_SIZE - 0.5;",
            "    float2 cell = floor(grid);",
            "    float2 f = grid - cell;",
            "    float2 lo = clamp(cell, float2(0.0), CANVAS_SIZE - 1.0);",
            "    float2 hi = clamp(cell + 1.0, float2(0.0), CANVAS_SIZE - 1.0);",
            "    float noise = mix(",
            "        mix(hash(float3(lo.x, lo.y, frame)), hash(float3(hi.x, lo.y, frame)), f.x),",
            "        mix(hash(float3(lo.x, hi.y, frame)), hash(float3(hi.x, hi.y, frame)), f.x),",
            "        f.y);",
            "    color.rgb += half3(half((noise - 0.5) * uDithering));",
            "    color.rgb = clamp(color.rgb, half3(0.0), half3(1.0));",
            "",
            "    // `filter: saturate(2.5) brightness(0.65)` over the whole canvas, on top of the",
            "    // shader's own filter above. CSS saturate() is luma preserving using Rec.709 weights,",
            "    // distinct from the shader's Rec.601, and chained CSS primitives rasterise to 8-bit",
            "    // between steps, so clamp between them too.",
            "    half cssGray = dot(color.rgb, half3(0.213, 0.715, 0.072));",
            "    color.rgb = mix(half3(cssGray), color.rgb, half(2.5));",
            "    color.rgb = clamp(color.rgb, half3(0.0), half3(1.0));",
            "    color.rgb *= half(0.65);",
            "    // Phase 105's uBright: the reference's blob-alpha lift (pulse/energy) with the",
            "    // drop's white bloom folded in as a brightness term — on this field a lift reads",
            "    // closer than a wash. 1.0 unless the Brightness stop drives it; clamped so a",
            "    // bright cover cannot clip where the 0.65 dim could not reach.",
            "    color.rgb *= half(uBright);",
            "    color.rgb = clamp(color.rgb, half3(0.0), half3(1.0));",
            "",
            "    return color;",
            "}");

    /** The CSS filter the reference puts over the whole page, on top of the shader's own. */
    private static final float CSS_SATURATION = 2.5f;
    private static final float BRIGHTNESS = 0.65f;

    private final RuntimeShader shader;
    private final Paint shaderPaint = new Paint();
    /** The shader-free field: the same cover, filtered the way the shader filters it. */
    private final Paint softPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint vignettePaint = new Paint();
    private final RectF dst = new RectF();
    private RadialGradient vignette;
    private int vignetteWidth;
    private int vignetteHeight;
    /** Set when the driver refuses the shader, so the field stays on the soft fallback for good. */
    private boolean shaderBroken;
    /** Whether the path in use has been reported yet; one line per session is enough. */
    private boolean pathLogged;
    /** False until the first cover arrives; until then the caller paints the cover itself. */
    private boolean albumInstalled;
    /** Rebuilt only when a cover changes: the shader wraps the bitmap it was made from. */
    private BitmapShader texCur;
    private BitmapShader texNext;

    private Bitmap currentAlbum;
    private Bitmap nextAlbum;

    private float currentSpeed = 1f;
    private float targetSpeed = 1f;
    private float accumulatedTime;
    private float transitionDuration = TRANSITION_MS;
    // Phase 159: the running transition's target track key (PlayerArt.key of the capture's
    // track) - a second capture bearing the same key is that track's own upgrade, not a new
    // song, and must not restart the blend.
    private String targetKey;
    private boolean transitioning;
    private long transitionStartMs;
    private final long createdMs = System.currentTimeMillis();
    private boolean durationGrown;

    // --- The rhythm envelopes (Phase 105) -------------------------------------------------------

    /**
     * RhythmBackground's envelopes (RB:39-44), kicked and decayed in {@link #tick}'s overload:
     * the per-beat swell (pulse), the downbeat's push (surge), the drop's bloom, and the two
     * state followers. RB tracks bass/mid/high per glow blob — this field has no per-band
     * blobs, so only the energy follower survives into the formulas.
     */
    private float pulse;
    private float surge;
    private float bloom;
    private float energy;
    private float rhythmIntensity = 0.5f;

    /**
     * The Energy stop's own envelope (Phase 141) — the loudness the clock integrates,
     * smoothed with the reference's slow attack/release pair. Deliberately separate from
     * {@link #energy}: the Brightness swell's fast pair (0.12/0.35) is the shipped look and
     * stays, the flow needs the reference's one (1.1/2.8). Seeded neutral so the analyzer's
     * first frame hands off from the 1.44 fallback without a step.
     */
    private float energyFlow = ENERGY_NEUTRAL;

    /**
     * The two Brightness-stop uniforms, at today's values unless the pulse drives them; read
     * in {@link #setShaderUniforms}, so a Speed-mode tick (or a null state) leaves the draw
     * untouched.
     */
    private float currentScale = SCALE;
    private float currentBright = 1f;

    /** True on the API levels that can run AGSL at all. */
    static boolean isSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU;
    }

    KawarpField() {
        shader = new RuntimeShader(AGSL);
        shaderPaint.setShader(shader);
        // The fallback has to end up where the shader does: its own Rec.601 saturation, then the
        // reference's `saturate(2.5) brightness(0.65)` over the page.
        ColorMatrix matrix = new ColorMatrix();
        matrix.setSaturation(SATURATION);
        ColorMatrix css = new ColorMatrix();
        css.setSaturation(CSS_SATURATION);
        matrix.postConcat(css);
        matrix.postConcat(new ColorMatrix(new float[]{
                BRIGHTNESS, 0f, 0f, 0f, 0f,
                0f, BRIGHTNESS, 0f, 0f, 0f,
                0f, 0f, BRIGHTNESS, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
        }));
        softPaint.setColorFilter(new ColorMatrixColorFilter(matrix));
        vignettePaint.setStyle(Paint.Style.FILL);
        // Black, opaque: the first cover fades in from it, and every crossfade starts there.
        currentAlbum = blackAlbum();
        nextAlbum = currentAlbum;
        texCur = linearShader(currentAlbum);
        texNext = linearShader(nextAlbum);
    }

    private static Bitmap blackAlbum() {
        Bitmap bitmap = Bitmap.createBitmap(TEXTURE, TEXTURE, Bitmap.Config.RGBA_F16, true,
                ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB));
        bitmap.eraseColor(Color.BLACK);
        return bitmap;
    }

    private static BitmapShader linearShader(Bitmap bitmap) {
        BitmapShader shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        shader.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        return shader;
    }

    /** True once a real cover has been installed, so the caller knows the field can be drawn. */
    boolean hasAlbum() {
        return albumInstalled;
    }

    /** How far a new cover has replaced the previous one, 0..1; eased by the caller. */
    private float blendFactor(long nowMs) {
        if (!transitioning) {
            return 1f;
        }
        if (transitionDuration <= 0f) {
            transitioning = false;
            return 1f;
        }
        float f = Math.min(1f, (nowMs - transitionStartMs) / transitionDuration);
        if (f >= 1f) {
            transitioning = false;
        }
        return f;
    }

    /**
     * One frame of the warp's clock. The speed eases towards its target per frame, not per second,
     * because that is what the library does (KawarpEngine.tick), and the total is what the noise
     * field is sampled at, so a dropped frame slows the drift rather than jumping it.
     */
    void tick(float dtSeconds, boolean playing) {
        // Paused, the warp settles to a stop (Phase 119): targetSpeed 0 and the chase's
        // 0.05/frame ease below decelerate the drift asymptotically - no frame ever snaps -
        // and the frame loop drops once isAtRest() reads settled. The reference keeps
        // animating on pause (the paused tenth was a port of exactly that); the heat report
        // retired it, a recorded divergence.
        targetSpeed = playing ? 1f : 0f;
        currentSpeed += (targetSpeed - currentSpeed) * 0.05f;
        accumulatedTime += dtSeconds * currentSpeed;
        if (!durationGrown && System.currentTimeMillis() - createdMs > 2 * TRANSITION_MS) {
            // dynamicBackground.ts bumps the transition to a second after the first cover.
            transitionDuration = TRANSITION_LATER_MS;
            durationGrown = true;
        }
    }

    /**
     * The rhythm-driven tick (Phase 105): {@code state} null is today's behaviour exactly. The
     * kicks and decays are RhythmBackground's step (RB:390-444) ported with its constants;
     * the Speed stop is the reference's tempo-locked orbit normalized onto this scalar clock.
     */
    void tick(float dtSeconds, boolean playing, RhythmController.State state) {
        if (state == null) {
            tick(dtSeconds, playing);
            return;
        }
        // The kicks (RB:390-404): fMin = the beat strength normalized to its 0.7 plateau;
        // downbeats kick harder than plain beats, and a drop blooms. RB's hat-driven shimmer
        // and the particle kicks belong to layers we did not take.
        if (state.beat > 0f) {
            float beatFloor = Math.min(1.0f, state.beat / 0.7f);
            pulse = Math.max(pulse, state.downbeat ? 0.75f * beatFloor : state.beat * 0.28f);
            surge = Math.max(surge, state.downbeat ? 1.6f * beatFloor : state.beat * 0.6f);
        }
        if (state.drop) {
            bloom = 1.0f;
            surge = Math.max(surge, 3.0f);
        }
        // The followers and decays (RB:435-444): approach() with the per-level up/down τ
        // pairs, then the three envelopes' exponential decays — frame-rate independent, so
        // the Framerate cap cannot stall them.
        energy = approach(energy, state.energy, dtSeconds, 0.12f, 0.35f);
        // The flow envelope (Phase 141): the PERCENTILE-MAPPED loudness (the probe round
        // proved the analyzer's normalized energy is a ~24 s decaying peak — inverted on
        // hits, saturated in sustained passages), smoothed with the reference's slow pair.
        // Until this track's first frame the target is the neutral seed, so the clock
        // leaves its fallback with no step when frames land.
        // The flow envelope (Phase 141): the PERCENTILE-MAPPED loudness (the probe round
        // proved the analyzer's normalized energy is a ~24 s decaying peak — inverted on
        // hits, saturated in sustained passages), smoothed with the reference's slow pair.
        // Until this track's first frame the target is the neutral seed, so the clock
        // leaves its fallback with no step when frames land. Phase 86 Part D: with a
        // document installed the target is the document's exact envelope (whose own read
        // needs no frames) and the attack runs upstream's 1.1 s — the document's map is
        // pre-smoothed, the walk r6 damping belongs to the live signal only. The document
        // takes over mid-song at once; the chase below and the envelope τ are the blend.
        boolean documentDriven = state.documentDriven;
        energyFlow = approach(energyFlow,
                state.framesEmitted || documentDriven ? state.trackEnergy : ENERGY_NEUTRAL,
                dtSeconds, documentDriven ? ENERGY_ATTACK_DOCUMENT : ENERGY_ATTACK,
                ENERGY_RELEASE);
        rhythmIntensity = approach(rhythmIntensity, state.intensity, dtSeconds, 1.2f, 1.2f);
        pulse *= (float) Math.exp(-dtSeconds / 0.22f);
        surge *= (float) Math.exp(-dtSeconds / 0.3f);
        bloom *= (float) Math.exp(-dtSeconds / 0.9f);
        if (playing) {
            if (state.energyMode) {
                // The Energy stop (Phase 141): the clock rides the loudness flow — the
                // reference replaced tempo entirely, so the rate is the quiet..loud span
                // straight from the envelope, no orbit and no intensity modulation (the
                // recorded calibration: our clock idles at 1.0, the raw span brackets it).
                // Until this track's first frame — or its document installs (Phase 86: the
                // pre-fetch window rides it exactly as the analyzer's warm-up does) — the
                // fallback answers, as upstream's RATE_UNANALYZED does with no analysis at
                // all. NO tempo term: the walk r5 verdict revoked the checkbox stacking — the
                // analyzer's octave hunt flipped 92<->186 ten times through the reader's Creep
                // run, each flip instantly doubling or halving the stacked factor (loud
                // plateaus at 4.3 against the intended 2.76 ceiling, a 2.21 -> 1.20 crash in
                // one second, spikes at every loud->quiet boundary); upstream's own MotionClock
                // carries no tempo term either. The checkbox keeps governing Speed and the
                // plain clock — this stop is pure loudness.
                targetSpeed = state.framesEmitted || state.documentDriven
                        ? ENERGY_RATE_QUIET + (ENERGY_RATE_LOUD - ENERGY_RATE_QUIET) * energyFlow
                        : ENERGY_RATE_UNANALYZED;
            } else if (state.brightnessMode) {
                // The Brightness stop keeps today's clock (the recorded fork): the tempo
                // orbit belongs to Speed, the swell and the lift to Brightness.
                targetSpeed = 1f;
            } else if (state.speedFollowsBpm && state.bpm > 0f) {
                // The tempo-follow checkbox (the walk's r2) wins the base: the ENTIRE speed
                // is the tempo ratio bpm/120 — no intensity modulation — whatever the
                // selector says; 90 BPM drifts at 0.75, 140 at ~1.17, unlocked = today.
                targetSpeed = Math.max(0.1f, Math.min(5f, state.bpm / 120f));
            } else if (state.effectsOn && state.bpm > 0f) {
                // RB:468's eased base — the orbit divided by its own 120-BPM idle value, so
                // 120 BPM at the idle intensity 0.5 lands exactly at today's 1.0. The surge
                // term does NOT ride here: folding it into the eased target let the 0.05/frame
                // climb eat the 0.3 s decay, and the push never read (the walk's first round).
                float orbit = (state.bpm / 120f) * (0.6f + (rhythmIntensity * 0.8f));
                targetSpeed = Math.max(0.1f, Math.min(5f, orbit));
            } else {
                // Tempo unlocked — today's look until the grid locks (the recorded decision;
                // RB's own unlocked fallback is a slow energy crawl, notes :468).
                targetSpeed = 1f;
            }
        } else {
            // Paused: no beats to read, and the warp settles to a stop like the plain tick
            // (Phase 119) - the envelopes decay through the settle frames, then the loop drops.
            targetSpeed = 0f;
        }
        currentSpeed += (targetSpeed - currentSpeed) * 0.05f;
        // RB:472 — the surge multiplies the per-frame increment itself, outside the ease:
        // a downbeat's 1.6 surge reads as an instant ~3.6× push for its 0.3 s decay, a plain
        // beat's 0.6 as a momentary ~2× — the app's own shape, and what makes the hits
        // noticeable. It is a selector effect: gain 1 with the selector Off (the checkbox's
        // pure tempo-follow carries no beat reaction), in Brightness (today's clock), and
        // under Energy (Phase 141 — the reference replaced beat reactivity with the loudness
        // flow, so a downbeat push would double-drive a clock the reference removed; the
        // surge envelope still decays, it just never gains).
        float surgeGain = state.effectsOn && !state.brightnessMode && !state.energyMode
                ? 1f + (surge * 1.6f) : 1f;
        accumulatedTime += dtSeconds * currentSpeed * surgeGain;
        if (!durationGrown && System.currentTimeMillis() - createdMs > 2 * TRANSITION_MS) {
            transitionDuration = TRANSITION_LATER_MS;
            durationGrown = true;
        }
        if (state.brightnessMode) {
            // RB:169's blob-radius factor mapped onto the field's uv-scale — DIVIDED, because
            // uScale > 1 samples more texture and reads as zoom-out (the :135 reading); the
            // swell is the divide's underside, nothing ever shrinks. RB:170's alpha lift with
            // the drop's 45% white blend folded into the bloom term (the recorded divergence —
            // a brightness lift reads closer on this field than a wash).
            currentScale = SCALE / (1f + (pulse * 0.05f) + (energy * 0.1f));
            // Capped at 1.35: the raw 1.55 ceiling flashed toward white on covers whose field
            // is already bright (the walk's first round — the reader kept the swell/popout
            // and asked only for the lift's peak); the cap keeps the pop and drops the wash.
            currentBright = Math.min(UBRIGHT_MAX,
                    1f + (pulse * 0.08f) + (energy * 0.12f) + (bloom * 0.35f));
        } else if (state.energyMode) {
            // The breathing zoom (Phase 141): upstream's SCALE_PER_ENERGY on this field's
            // uv-scale — DIVIDED like the Brightness swell, because uScale > 1 samples more
            // texture and reads as zoom-out, so the loud side is the divide's underside.
            // currentBright stays 1: Brightness owns the lift.
            currentScale = SCALE / (1f + energyFlow * ENERGY_SCALE_PER);
            currentBright = 1f;
        } else {
            currentScale = SCALE;
            currentBright = 1f;
        }
    }

    /**
     * Whether the paused field has settled far enough for the frame clock to drop (Phase 119):
     * not mid-crossfade (the wall-clock blend needs frames to finish, so the loop outlives the
     * fade by construction), the chase's drift below the rest floor, and the rhythm envelopes
     * decayed to the floor. Consulted only while paused - the playing gate never reaches it -
     * and both thresholds are floors, not motion: no new easing exists, the settle rides the
     * library's own 0.05/frame chase.
     */
    boolean isAtRest() {
        return !transitioning && currentSpeed <= REST_SPEED
                && pulse + surge + bloom <= ENVELOPE_FLOOR;
    }

    /** RB:482-490 — the exponential approach with a per-direction τ, in seconds. */
    private static float approach(float value, float target, float dt, float up, float down) {
        if (dt <= 0.0f) {
            return value;
        }
        if (target <= value) {
            up = down;
        }
        return value + ((target - value) * (1.0f - ((float) Math.exp(-dt / up))));
    }

    /**
     * Installs a freshly blurred cover: the one being shown becomes the crossfade's start point and
     * the new one its end, exactly like the library's FBO swap. {@code animate} false skips the
     * crossfade and installs the cover settled — a still field draws once, and that one draw must
     * not catch the fade at blend 0 against the black album every crossfade starts from.
     */
    void pushAlbum(Bitmap album, boolean animate, String captureKey) {
        if (album == null) {
            return;
        }
        // Phase 159: the same track's better capture mid-flight (Phase 151's file-probe
        // upgrade, re-captured by 155's arrival hook) must not RESTART the crossfade. The old
        // push reset transitionStartMs, so the outgoing song's colors were cut out within the
        // first ~90 ms - the reader watched a snap where the full second used to play (the
        // 1.12.481 bisect: pre-151 there was exactly one capture per track, and the whole
        // blend ran). An upgrade swaps the blend's TARGET in place - texCur keeps the
        // outgoing song's album and the clock keeps marching, so the old colors fade out over
        // the full duration and the better capture simply becomes the destination.
        if (transitioning && captureKey != null && captureKey.equals(targetKey)) {
            nextAlbum = album;
            texNext = linearShader(album);
            return;
        }
        targetKey = captureKey;
        albumInstalled = true;
        currentAlbum = nextAlbum;
        nextAlbum = album;
        texCur = linearShader(currentAlbum);
        texNext = linearShader(nextAlbum);
        transitionStartMs = System.currentTimeMillis();
        transitioning = animate;
    }

    /** Ends a running crossfade at once, so the still field's single draw samples blend 1. */
    void settleTransition() {
        transitioning = false;
    }

    /**
     * Draws the field into the raster view's layer canvas, which is the reference's 300×150
     * backbuffer. The caller (the raster view) is responsible for stretching the result over the
     * field and for what shows before the first album lands.
     *
     * <p>The warp, the crossfade and the output filter are all pure functions of the coordinate, so
     * the layer stretch only changes how soft the result looks.
     */
    void draw(Canvas canvas, int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        float blend = blendFactor(System.currentTimeMillis());
        // render(): the crossfade is eased with a half cosine.
        float eased = 0.5f - 0.5f * (float) Math.cos(blend * Math.PI);

        // exteraGram hands the lyrics sheet a software canvas: a RuntimeShader there throws
        // "Software rendering doesn't support RuntimeShader" and takes the whole app with it.
        if (shaderBroken || !canvas.isHardwareAccelerated()) {
            if (!pathLogged) {
                pathLogged = true;
                Log.d(LOG_TAG, "lyrics field on the soft fallback, canvas is not hardware");
            }
            drawSoft(canvas, width, height, eased);
            return;
        }
        if (!pathLogged) {
            pathLogged = true;
            Log.d(LOG_TAG, "lyrics field on the Kawarp shader");
        }

        setShaderUniforms(eased);

        int save = canvas.save();
        canvas.scale(width / (float) CANVAS_WIDTH, height / (float) CANVAS_HEIGHT);
        boolean drawn = true;
        try {
            canvas.drawRect(0f, 0f, CANVAS_WIDTH, CANVAS_HEIGHT, shaderPaint);
        } catch (RuntimeException refused) {
            // A driver that will not take the shader must not stop the lyrics from opening.
            shaderBroken = true;
            drawn = false;
        }
        canvas.restoreToCount(save);
        if (!drawn) {
            drawSoft(canvas, width, height, eased);
        }
    }

    /** The one uniform block, shared by the shader path and nothing else today. */
    private void setShaderUniforms(float eased) {
        shader.setFloatUniform("uResolution", (float) CANVAS_WIDTH, (float) CANVAS_HEIGHT);
        shader.setFloatUniform("uTime", accumulatedTime);
        shader.setFloatUniform("uBlend", eased);
        shader.setFloatUniform("uIntensity", WARP_INTENSITY);
        shader.setFloatUniform("uSaturation", SATURATION);
        shader.setFloatUniform("uDithering", DITHERING);
        shader.setFloatUniform("uScale", currentScale);
        shader.setFloatUniform("uBright", currentBright);
        shader.setInputShader("texCur", texCur);
        shader.setInputShader("texNext", texNext);
    }

    /**
     * The field without a shader: the blurred cover stretched over the view, crossfaded, flipped
     * the way the shader samples it, and vignetted. No per-pixel work, so it holds up on a software
     * canvas and stays smooth rather than showing the pre-33 field's circle edges.
     */
    private void drawSoft(Canvas canvas, int width, int height, float eased) {
        dst.set(0f, 0f, width, height);
        int save = canvas.save();
        // The shader reads its texture upside down (a WebGL quad without a flip), so match it.
        canvas.scale(1f, -1f, width * 0.5f, height * 0.5f);
        canvas.drawBitmap(currentAlbum, null, dst, softPaint);
        if (nextAlbum != currentAlbum) {
            softPaint.setAlpha(Math.round(255f * eased));
            canvas.drawBitmap(nextAlbum, null, dst, softPaint);
            softPaint.setAlpha(255);
        }
        canvas.restoreToCount(save);

        if (vignette == null || vignetteWidth != width || vignetteHeight != height) {
            // `vignette = 1.0 - dot(vc, vc) * 0.3` in canvas space, as an overlay gradient.
            vignette = new RadialGradient(width * 0.5f, height * 0.5f,
                    (float) Math.hypot(width, height) * 0.5f,
                    new int[]{0x00000000, 0x00000000, 0x4d000000},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
            vignetteWidth = width;
            vignetteHeight = height;
            vignettePaint.setShader(vignette);
        }
        canvas.drawRect(0f, 0f, width, height, vignettePaint);
    }

    void release() {
        if (nextAlbum != null && nextAlbum != currentAlbum && !nextAlbum.isRecycled()) {
            nextAlbum.recycle();
        }
    }

    // --- Image change path --------------------------------------------------------------------

    /**
     * Blurs a cover down to the 128×128 album texture and returns its half floats, ready for
     * {@link #albumOf(float[])}. Runs off the UI thread, once per cover change
     * (KawarpBlurCore.process).
     *
     * <p>The library's tint pass is skipped rather than ported: it is a mix towards a tint colour
     * at {@code tintIntensity}, and the reference sets that to zero, so the result is identical.
     */
    static float[] blurToFloats(Bitmap artwork) {
        int n = TEXTURE;
        Bitmap small = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(small);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(artwork, null, new RectF(0f, 0f, n, n), paint);

        int[] argb = new int[n * n];
        small.getPixels(argb, 0, n, 0, 0, n, n);
        small.recycle();

        float[] read = new float[n * n * 4];
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            read[i * 4] = ((p >> 16) & 0xff) / 255f;
            read[i * 4 + 1] = ((p >> 8) & 0xff) / 255f;
            read[i * 4 + 2] = (p & 0xff) / 255f;
            read[i * 4 + 3] = ((p >>> 24) & 0xff) / 255f;
        }

        float[] write = new float[n * n * 4];
        float[] sample = new float[4];
        for (int pass = 0; pass < BLUR_PASSES; pass++) {
            // A Kawase pass: four diagonal taps at +/- (i + 0.5) texels, averaged.
            float off = pass + 0.5f;
            int idx = 0;
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    float r = 0f;
                    float g = 0f;
                    float b = 0f;
                    float a = 0f;
                    for (int tap = 0; tap < 4; tap++) {
                        float sx = x + ((tap & 1) == 0 ? -off : off);
                        float sy = y + ((tap & 2) == 0 ? -off : off);
                        bilinearSample(read, n, sx, sy, sample);
                        r += sample[0];
                        g += sample[1];
                        b += sample[2];
                        a += sample[3];
                    }
                    write[idx] = r * 0.25f;
                    write[idx + 1] = g * 0.25f;
                    write[idx + 2] = b * 0.25f;
                    write[idx + 3] = a * 0.25f;
                    idx += 4;
                }
            }
            float[] swap = read;
            read = write;
            write = swap;
        }
        return read;
    }

    /** Clamp-to-edge bilinear sample at pixel space (px, py); texel centres sit on integers. */
    private static void bilinearSample(float[] img, int n, float px, float py, float[] out) {
        float x0f = (float) Math.floor(px);
        float y0f = (float) Math.floor(py);
        float fx = px - x0f;
        float fy = py - y0f;
        int x0 = Math.max(0, Math.min(n - 1, (int) x0f));
        int x1 = Math.max(0, Math.min(n - 1, (int) x0f + 1));
        int y0 = Math.max(0, Math.min(n - 1, (int) y0f));
        int y1 = Math.max(0, Math.min(n - 1, (int) y0f + 1));
        int i00 = (y0 * n + x0) * 4;
        int i10 = (y0 * n + x1) * 4;
        int i01 = (y1 * n + x0) * 4;
        int i11 = (y1 * n + x1) * 4;
        for (int c = 0; c < 4; c++) {
            float top = img[i00 + c] + (img[i10 + c] - img[i00 + c]) * fx;
            float bottom = img[i01 + c] + (img[i11 + c] - img[i01 + c]) * fx;
            out[c] = top + (bottom - top) * fy;
        }
    }

    /**
     * Packs blurred pixels into the half-float texture the shader samples: half floats written raw,
     * premultiplied, so nothing is rounded to eight bits on the way, which is what bands otherwise.
     */
    static Bitmap albumOf(float[] pixels) {
        int n = TEXTURE;
        Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(n, n, Bitmap.Config.RGBA_F16, true,
                    ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB));
        } catch (Throwable unsupported) {
            // Half floats need API 26 and a driver that takes the config; a plain buffer still
            // shows the same picture, with a little more banding in the shadows.
            bitmap = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        }
        if (bitmap.getConfig() == Bitmap.Config.RGBA_F16) {
            ByteBuffer bytes = ByteBuffer.allocate(n * n * 8).order(ByteOrder.nativeOrder());
            ShortBuffer halves = bytes.asShortBuffer();
            for (int i = 0; i < n * n * 4; i += 4) {
                float a = LyricsMotion.clamp01(pixels[i + 3]);
                halves.put(Half.toHalf(LyricsMotion.clamp01(pixels[i]) * a));
                halves.put(Half.toHalf(LyricsMotion.clamp01(pixels[i + 1]) * a));
                halves.put(Half.toHalf(LyricsMotion.clamp01(pixels[i + 2]) * a));
                halves.put(Half.toHalf(a));
            }
            bitmap.copyPixelsFromBuffer(bytes);
        } else {
            int[] argb = new int[n * n];
            for (int i = 0; i < argb.length; i++) {
                int r = Math.round(LyricsMotion.clamp01(pixels[i * 4]) * 255f);
                int g = Math.round(LyricsMotion.clamp01(pixels[i * 4 + 1]) * 255f);
                int b = Math.round(LyricsMotion.clamp01(pixels[i * 4 + 2]) * 255f);
                int a = Math.round(LyricsMotion.clamp01(pixels[i * 4 + 3]) * 255f);
                argb[i] = (a << 24) | (r << 16) | (g << 8) | b;
            }
            bitmap.setPixels(argb, 0, n, 0, 0, n, n);
        }
        return bitmap;
    }
}
