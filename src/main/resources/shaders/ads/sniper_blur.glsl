// A scope: sharp in the middle, blurred towards the rim, black beyond the lens.
// guns.yml / attachments.yml:  ads-shader: "sniper_blur.glsl"
void mainImage(out vec4 fragColor, in vec2 fragCoord) {
    vec2 uv = fragCoord / iResolution.xy;
    vec2 d = (uv - 0.5) * vec2(iResolution.x / iResolution.y, 1.0);
    float r = length(d);
    float blur = smoothstep(0.12, 0.42, r) * 0.012;
    vec3 acc = texture(iChannel0, uv).rgb;
    for (int i = 1; i <= 8; i++) {
        float a = float(i) * 2.399963;
        vec2 o = vec2(cos(a), sin(a)) * sqrt(float(i) / 8.0) * blur;
        acc += texture(iChannel0, uv + o).rgb;
    }
    vec3 c = acc / 9.0;
    c *= smoothstep(0.50, 0.44, r);
    fragColor = vec4(c, 1.0);
}
