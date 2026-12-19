// A magnified optic: the picture is pushed in a little, a soft dark rim and a faint blue-green lens tint.
// guns.yml / attachments.yml:  ads-shader: "acog_lens_vignette.glsl"
void mainImage(out vec4 fragColor, in vec2 fragCoord) {
    vec2 uv = fragCoord / iResolution.xy;
    vec2 p = (uv - 0.5) * 0.88 + 0.5;
    vec3 c = texture(iChannel0, p).rgb;
    vec2 d = (uv - 0.5) * vec2(iResolution.x / iResolution.y, 1.0);
    float r = length(d);
    c = mix(c, c * vec3(0.92, 1.0, 0.98), 0.5);
    c *= smoothstep(0.62, 0.30, r);
    c = mix(c, vec3(0.0), smoothstep(0.46, 0.49, r));
    fragColor = vec4(c, 1.0);
}
