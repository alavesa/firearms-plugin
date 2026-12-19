// A thermal scope look in plain Shadertoy form: luminance -> false colour, scanlines, a round lens.
// guns.yml / attachments.yml:  ads-shader: "thermal_scope.glsl"
vec3 heat(float t) {
    return clamp(vec3(smoothstep(0.30, 0.80, t) + 0.25 * t,
                      smoothstep(0.50, 1.00, t),
                      smoothstep(0.00, 0.40, t) * (1.0 - smoothstep(0.40, 0.75, t))), 0.0, 1.0);
}

void mainImage(out vec4 fragColor, in vec2 fragCoord) {
    vec2 uv = fragCoord / iResolution.xy;
    vec3 c = texture(iChannel0, uv).rgb;
    float l = pow(dot(c, vec3(0.299, 0.587, 0.114)), 0.8);
    vec3 col = heat(l);
    col *= 0.92 + 0.08 * sin(fragCoord.y * 1.6 + iTime * 6.0);
    vec2 d = (uv - 0.5) * vec2(iResolution.x / iResolution.y, 1.0);
    col *= smoothstep(0.52, 0.46, length(d));
    fragColor = vec4(col, 1.0);
}
