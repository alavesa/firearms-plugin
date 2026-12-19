// A screen-space flashlight look: a bright cone about the crosshair, bloom on what it hits, the rest a little darker.
// guns.yml (kind: flashlight) / attachments.yml (a SIDE light):  flashlight-shader: "flashlight_cone_post.glsl"
void mainImage(out vec4 fragColor, in vec2 fragCoord) {
    vec2 uv = fragCoord / iResolution.xy;
    vec3 c = texture(iChannel0, uv).rgb;
    vec2 d = (uv - 0.5) * vec2(iResolution.x / iResolution.y, 1.0);
    float cone = 1.0 - smoothstep(0.0, 0.55, length(d * vec2(1.0, 1.1)));
    cone *= cone;
    vec3 glow = vec3(0.0);
    for (int i = 1; i <= 6; i++) {
        float a = float(i) * 2.399963;
        glow += texture(iChannel0, uv + vec2(cos(a), sin(a)) * 0.012 * float(i)).rgb;
    }
    glow /= 6.0;
    c *= 0.82 + 0.18 * cone;
    c += glow * cone * 0.35 + vec3(0.06, 0.05, 0.03) * cone;
    fragColor = vec4(c, 1.0);
}
