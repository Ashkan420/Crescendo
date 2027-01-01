package crescendo.player;

import android.graphics.Color;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;

/**
 * The app's blur3 {@code LiquidGlassEffect}, ported for Phase 121's glass buttons: an AGSL
 * RuntimeShader over a RenderNode that refracts the backdrop around a rounded-rect rim and
 * composites a tinted foreground over it. The math is the app's {@code update} verbatim —
 * only its two R8 outline shims collapse to a direct {@code new RuntimeShader(...)} here, and
 * the shader source is embedded instead of read from the host's {@code R.raw} (the 12.x jar
 * does not carry that resource, and a host-R reference fails the compat pass — the same rule
 * that keeps {@link KawarpField}'s AGSL inline).
 *
 * <p>The shader pipeline per pixel, from {@code liquid_glass_shader.agsl}: the SDF of the
 * rounded rect gives the glass body; its screen-space gradient gives the surface normal;
 * {@code refract} bends the view ray into the glass; the bent ray offsets the UV, which smears
 * a squeezed copy of the backdrop along the rim (the refraction band is {@code thickness});
 * finally the premultiplied foreground tint srcOvers onto the refracted backdrop. Any uniform
 * moving more than a tenth of a pixel — or a colour change — re-sets them and recreates the
 * {@link RenderEffect}, so a morphing button re-records per animation frame by design (the
 * app's own glass search morph does the same).
 */
final class LiquidGlassEffect {

    /** The app's res/raw/liquid_glass_shader.agsl, verbatim. */
    private static final String AGSL = String.join("\n",
            "uniform shader img;",
            "",
            "uniform float2 resolution;",
            "uniform float2 center;",
            "uniform float2 size;",
            "uniform float4 radius;",
            "uniform float thickness;",
            "uniform float refract_index;",
            "uniform float refract_intensity;",
            "uniform float4 foreground_color_premultiplied;",
            "",
            "half sdfRect(half2 p, half4 r) {",
            "  r.xy = (p.x > 0.0) ? r.xy : r.zw;",
            "  r.x  = (p.y > 0.0) ? r.x  : r.y;",
            "  half2 q = abs(p) - size + r.x;",
            "  return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r.x;",
            "}",
            "",
            "half4 srcOver(half4 src, half4 dst) {",
            "    half3 outRGB = (src.rgb + dst.rgb * (1.0 - src.a));",
            "    float outA = src.a + (1.0 - src.a) * dst.a;",
            "    return half4(outRGB, outA);",
            "}",
            "",
            "half4 main(in float2 fragCoord) {",
            "  half2 p = fragCoord - center;",
            "  half sd = sdfRect(p, radius);",
            "  half2 uv = fragCoord;",
            "  if (sd < 0.0) {",
            "    half sdX = sdfRect(p + half2(1.0, 0.0), radius);",
            "    half sdY = sdfRect(p + half2(0.0, 1.0), radius);",
            "",
            "    half n_cos = max(thickness + sd, 0.0) / thickness;",
            "    half n_cos2 = n_cos * n_cos;",
            "    half n_sin = sqrt(1.0 - n_cos2);",
            "    half3 normal = normalize(half3((sdX - sd) * n_cos, (sdY - sd) * n_cos, n_sin));",
            "",
            "    half3 refract_vec = refract(half3(0.0, 0.0, -1.0), normal, 1.0 / refract_index);",
            "    half h = sd < -thickness ? thickness : sqrt(sd * (-2.0 * thickness - sd));",
            "    half refract_length = (h + 8.0 * thickness) / -refract_vec.z;",
            "",
            "    uv += refract_vec.xy * refract_length * refract_intensity;",
            "  }",
            "",
            "  return srcOver(half4(foreground_color_premultiplied), img.eval(uv));",
            "}");

    private final RenderNode node;
    private final RuntimeShader shader;
    private RenderEffect effect;

    // The last pushed uniforms: any move past a tenth of a pixel recreates the effect (the
    // app's update dedupe), so an idle button costs no RenderEffect churn.
    private float centerX;
    private float centerY;
    private float sizeX;
    private float sizeY;
    private float radiusLeftTop;
    private float radiusRightTop;
    private float radiusRightBottom;
    private float radiusLeftBottom;
    private float thickness;
    private float intensity;
    private float index;
    private int foregroundColor;

    LiquidGlassEffect(RenderNode node) {
        this.node = node;
        // RuntimeShader is API 33+: the caller gates construction on TIRAMISU (the
        // KawarpField.isSupported() rule) and wraps this in a try/catch — a driver that
        // refuses the shader must never take the sheet down (the KawarpField.draw lesson).
        this.shader = new RuntimeShader(AGSL);
        this.effect = RenderEffect.createRuntimeShaderEffect(shader, "img");
        node.setRenderEffect(effect);
    }

    /**
     * Re-sets the current effect on the node — the Frosted swap's restore (walk r15): the
     * Frosted tier borrows the fill node's effect slot for its blur, and the tier flip back
     * to Liquid reattaches the shader without waiting for a uniform change to recreate it.
     */
    void reattach() {
        node.setRenderEffect(effect);
    }

    /**
     * Pushes the glass shape and colour. The corner radii arrive per corner (top-left,
     * top-right, bottom-right, bottom-left, the app's radii order); where a side's two corners
     * together exceed the shape's height the pair is scaled down to sum to exactly that height
     * — the app's clamp, which keeps the uniform legal for any morph state.
     */
    void update(float left, float top, float right, float bottom,
                float radiusLeftTop, float radiusRightTop, float radiusRightBottom, float radiusLeftBottom,
                float thickness, float intensity, float index, int foregroundColor) {
        float width = node.getWidth();
        float height = node.getHeight();
        float cx = (left + right) / 2f;
        float cy = (top + bottom) / 2f;
        float sx = (right - left) / 2f;
        float sy = (bottom - top) / 2f;
        float h = bottom - top;

        float rlt = radiusLeftTop;
        float rlb = radiusLeftBottom;
        float pair = rlt + rlb;
        if (pair > h) {
            float share = rlt / pair;
            rlt = h * share;
            rlb = (1f - share) * h;
        }
        float rrt = radiusRightTop;
        float rrb = radiusRightBottom;
        pair = rrt + rrb;
        if (pair > h) {
            float share = rrt / pair;
            rrb = h * (1f - share);
            rrt = h * share;
        }

        if (Math.abs(this.centerX - cx) > 0.1f || Math.abs(this.centerY - cy) > 0.1f
                || Math.abs(this.sizeX - sx) > 0.1f || Math.abs(this.sizeY - sy) > 0.1f
                || Math.abs(this.radiusLeftTop - rlt) > 0.1f || Math.abs(this.radiusRightTop - rrt) > 0.1f
                || Math.abs(this.radiusRightBottom - rrb) > 0.1f || Math.abs(this.radiusLeftBottom - rlb) > 0.1f
                || Math.abs(this.thickness - thickness) > 0.1f || Math.abs(this.intensity - intensity) > 0.1f
                || Math.abs(this.index - index) > 0.1f || foregroundColor != this.foregroundColor) {
            this.foregroundColor = foregroundColor;
            // The shader wants the foreground premultiplied: the tint rides in at ~0.85 alpha
            // (the app's glass multiplier), so the refraction reads through it.
            float alpha = Color.alpha(foregroundColor) / 255f;
            float red = (Color.red(foregroundColor) / 255f) * alpha;
            float green = (Color.green(foregroundColor) / 255f) * alpha;
            float blue = (Color.blue(foregroundColor) / 255f) * alpha;
            this.centerX = cx;
            this.centerY = cy;
            this.sizeX = sx;
            this.sizeY = sy;
            this.radiusLeftTop = rlt;
            this.radiusRightTop = rrt;
            this.radiusRightBottom = rrb;
            this.radiusLeftBottom = rlb;
            this.thickness = thickness;
            this.intensity = intensity;
            this.index = index;
            shader.setFloatUniform("resolution", width, height);
            shader.setFloatUniform("center", cx, cy);
            shader.setFloatUniform("size", sx, sy);
            shader.setFloatUniform("radius", rrb, rrt, rlb, rlt);
            shader.setFloatUniform("thickness", thickness);
            shader.setFloatUniform("refract_intensity", intensity);
            shader.setFloatUniform("refract_index", index);
            shader.setFloatUniform("foreground_color_premultiplied", red, green, blue, alpha);
            this.effect = RenderEffect.createRuntimeShaderEffect(shader, "img");
            node.setRenderEffect(effect);
        }
    }
}
