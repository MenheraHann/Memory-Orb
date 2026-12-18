// Zero is the original VR lighting. MR uses analytic white light without
// sampling the room, requesting camera access or changing media opacity.
#ifdef MEMORY_WEB
uniform float roomMix;
#endif

// In glass radii. Even the centres of the flat proxy triangles must reach
// beyond the last non-zero sample. OrbGeometry uses the same two radii.
const float ORB_PROXY_RADIUS = 1.32;
const float ORB_BLOOM_END = 1.305;

// Low-energy fill plus a broad overhead softbox and a dimmer side return.
// Evaluate along each optical ray so the two highlights separate in stereo.
vec3 orbStudio(vec3 dir) {
    float key = max(0., dot(dir, normalize(vec3(-.31,.91,.26))));
    float fill = max(0., dot(dir, normalize(vec3(.78,.12,-.61))));
    key *= key;
    fill *= fill;
    float soft = key * key;
    float side = fill * fill;
    return vec3(.014, .016, .020) + vec3(1.,.99,.97) * (.014 * (1. + dir.y)
        + .175 * soft * soft + .067 * side * side);
}

// World-space lookup shared by both eyes, covers and video. Small static
// equirectangular probe. No screen colour copy and no camera input.
vec3 orbLake(vec3 dir, float level) {
    vec2 uv = vec2(fract(.513 + atan(dir.x, -dir.z + 1.e-6) * .15915494),
                   .5 - asin(clamp(dir.y, -1., 1.)) * .31830989);
#if defined(FLIP_UV_ATTRIBUTE) && !defined(MEMORY_WEB)
    uv.y = 1.0 - uv.y;
#endif
    return textureLod(materialParams_lake, uv, level).rgb;
}

// One front surface per eye. Nothing is projected onto a second, larger shell.
// The slope of a ray at its entry point drives both focus and glass thickness.
void memoryOrb(vec2 uv, vec4 sharp, vec4 knobs, vec4 accent, vec2 fit,
               vec3 pObject, vec3 vWorld, vec4 touch, out vec3 rgb, out float alpha) {
    // One physical orb of radius 66.25 mm. A small amount of extra raster
    // coverage lets this same draw integrate scattered light just beyond the
    // tangent, with no billboard, second sphere or full-screen blur pass.
    vec3 V = normalize(vWorld);
#ifdef MEMORY_WEB
    float room = roomMix;
    vec3 v = previewEye;
    vec3 position = pObject;
#else
    float room = materialParams.roomMix;
    vec3 v = normalize(getViewDirectionObjectSpace());
    vec3 position = pObject / 0.06625;
#endif
    vec3 tint = accent.rgb;
    float saturation = max(max(tint.r,tint.g),tint.b) - min(min(tint.r,tint.g),tint.b);
    float dyed = smoothstep(0.11, 0.32, saturation);
    // Closest point on this eye's ray to the centre. Reconstruct the exact
    // glass normal, independent of mesh tessellation and viewing distance.
    vec3 closest = position - v * dot(position, v);
    float r2 = dot(closest, closest);
    float r = sqrt(r2);
    float pixel = clamp(fwidth(r), .001, .06);
    float mu = sqrt(max(0.0, 1.0 - r2));
    vec3 n = closest + mu * v;
#ifdef MEMORY_WEB
    vec3 N = normalize(previewRotation * n);
#else
    vec3 N = normalize(mat3(getModelToWorld()) * n);
#endif
    // The same world-space key lights the inside lip and the scattering
    // outside it. A weaker return below leaves some of the rim in shadow.
    // The centre never receives this light, even for a fully black movie.
    float emission = 0.0;
    vec3 bloom = vec3(0.);
    if (r > .70) {
        float key = dot(N, normalize(vec3(.28, .92, .26)));
        float crown = smoothstep(.08, .99, key);
        float bounce = smoothstep(.52, .99, -key);
        float arcLight = .55 + .45 * crown + .33 * bounce;
        // Reuse the native grab / projector envelopes. No per-orb clock on
        // the racks and no detached halo when a ball leaves the socket.
        float activeLight = clamp(abs(touch.y), 0., 1.);
        float power = knobs.z * (.86 + .14 * dyed) * (1. + .29 * activeLight);
        vec3 dye = mix(vec3(.43, .72, 1.), tint * tint, dyed);
        // The brightest edge shifts toward a lighter spectral neighbour.
        // Azure becomes cyan in the crown while retaining a deep blue tail.
        vec3 fringe = mix(dye, vec3(1.), .16);
        fringe.g += .36 * dyed * (1. - fringe.g) * max(dye.b - dye.r, 0.);
        emission = min(.475, .83 * power * arcLight);
        if (r >= 1.) {
            // Approximate the radial spread of a luminous edge with two
            // Gaussians (sigma .036 R and .105 R). No extra media samples.
            float gap = r - 1.;
            vec2 blur = exp2(-vec2(556., 65.) * (gap * gap));
            float loss = dot(blur, vec2(.55, .45)) *
                         (1. - smoothstep(1.135, ORB_BLOOM_END, r));
            float radiance = .18 + .56 * crown + .34 * bounce;
            rgb = mix(dye, fringe, blur.x) * (1. + radiance * blur.x);
            alpha = emission * loss;
            return;
        }
        float inner = smoothstep(.70, 1., r);
        bloom = mix(dye, fringe, inner) * power * arcLight *
                inner * (.22 + (.55 + .74 * crown) * inner * inner);
    }
    float edge = smoothstep(1.0 - max(0.001, knobs.x), 1.0, r);
    float haze = edge * knobs.y;
    vec3 bent = refract(-v, n, 1.0 / 1.47);
    vec2 lens = n.xy + bent.xy * (0.60 * mu);
    vec2 st = clamp(0.5 + 0.5 * lens * fit, vec2(0.002), vec2(0.998));

#ifdef MEMORY_STILL
    // Filter from precomputed levels, clamped to the selected eye even at LOD 4.
    vec4 stillPixel = MEMORY_STILL(st, 4.0 * haze);
    // Fitted stickers leave room for the molten rim. Don't repeat the last
    // texel in the part of the lens that falls outside their image.
    if (max(abs(lens.x * fit.x), abs(lens.y * fit.y)) > 1.) stillPixel = vec4(0.);
    vec3 picture = stillPixel.rgb;
    if (stillPixel.a > 0. && stillPixel.a < 1.) {
        // Undo Android's sRGB premultiplication for straight surface output.
        vec3 encoded = mix(1.055 * pow(picture, vec3(1. / 2.4)) - .055,
                           12.92 * picture, lessThanEqual(picture, vec3(.0031308)));
        vec3 straight = clamp(encoded / stillPixel.a, 0., 1.);
        picture = mix(pow((straight + .055) / 1.055, vec3(2.4)),
                      straight / 12.92, lessThanEqual(straight, vec3(.04045)));
    }
#else
    // A single tap through the clear centre. Only the soft transition needs
    // the other two taps of the 1:2:1 Gaussian along the refracted radius.
    vec3 picture = GET_VIDEO_TEXTURE(st).rgb;
    if (haze > 0.03 && haze < 0.97) {
        vec2 delta = fit * lens * (0.002 + 0.015 * haze);
        vec3 sides = GET_VIDEO_TEXTURE(clamp(st - delta, vec2(0.002), vec2(0.998))).rgb
                   + GET_VIDEO_TEXTURE(clamp(st + delta, vec2(0.002), vec2(0.998))).rgb;
        picture += (sides - 2.0 * picture) * (0.25 * smoothstep(0.03, 0.48, haze));
    }
#if !defined(MEMORY_WEB) && !defined(MEMORY_DOCK)
    // The SDK briefly exposes its base colour before its first decoded texture.
    // Retain the actual per-eye cover through that interval, even after onStarted.
    float blend = materialParams._builtin_video_enableBaseColor ? 0.0 : materialParams.transition.y;
    if (blend < 1.0 && materialParams.transition.x >= 0.0) {
        vec2 u = st;
#ifdef FLIP_UV_ATTRIBUTE
        u.y = 1.0 - u.y;
#endif
        float split = materialParams.transition.x;
        float lod = 4.0 * haze;
        vec2 halfTap = vec2(1.0 + split, 1.0) * (0.5 * exp2(ceil(lod))) / vec2(textureSize(materialParams_poster, 0));
        u = clamp(u, halfTap, 1.0 - halfTap);
        u.x = (u.x + split * float(viewID)) / (1.0 + split);
        vec3 still = textureLod(materialParams_poster, u, lod).rgb;
        picture = mix(still, picture, smoothstep(0.0, 1.0, blend));
    }
#endif
#endif
    // A second intersection, not a second surface. Follow the refracted ray
    // through a unit sphere. The exit normal and front reflection move at
    // different rates, especially when the orb is close to one eye.
    const float eta = 1.0 / 1.47;
    float cosT = clamp(-dot(n, bent), 0.0, 1.0);
    vec3 insideRay = -eta * V + (eta * mu - cosT) * N;
    vec3 back = N + (2.0 * cosT) * insideRay;
    vec3 exitRay = 1.47 * insideRay + (mu - 1.47 * cosT) * back;
    vec3 R = reflect(-V, N);
    vec2 aF = vec2(eta * mu, mu);
    vec2 bF = vec2(cosT, eta * cosT);
    vec2 pol = (aF - bF) / (aF + bF);
    float F = 0.5 * dot(pol, pol);

    // Optical path from the air/glass interface to the luminous inner
    // volume, whose radius is 0.9 times the outer radius. Beer attenuation
    // only colours the glass. Preserve the centre of the original stereo pair.
    float path = 0.19 / (cosT + sqrt(max(0.0, cosT * cosT - 0.19)));
    vec3 pigment = tint * tint;
    vec3 gold = mix(pigment, tint, 0.08);
    vec3 transmittance = exp2(-path * (0.12 + (1.0 - pigment) * (1.05 + 3.7 * haze)));
    float thickness = smoothstep(0.40, 1.0, r);
    vec3 sun = normalize(vec3(-0.33, 0.91, 0.24));
    float facing = 0.5 + 0.5 * dot(N, sun);
    float light = facing * facing;
    float horizon = (1.0 - room) * (1.0 - smoothstep(.012, .21, abs(R.y + .12)));

    // Keep a clear, separate mantle around the stereo image. At grazing
    // angles the viewer sees the far side of the globe through this region.
    // Only the environment is inverted by the ball lens, never the film.
    float shell = smoothstep(.565, .963, r);
    float lower = smoothstep(-.21, .96, -N.y);
    float top = smoothstep(.12, .94, N.y);
    vec3 hot = mix(tint, vec3(1.0), .23);
    vec3 glassDye = mix(vec3(.79,.92,1.0), gold, dyed);
    float strength = .085 + .915 * dyed;
    vec3 coreLight = gold * (.038 + .145 * light) * strength;
    vec3 body = mix(picture, coreLight, .91 * haze) * transmittance * (.99 - .24 * thickness);

    // Both sides share the exact backdrop fade. Uniform branches skip
    // the unused environment entirely at the two stationary dial levels.
    vec3 frontScene = vec3(0.);
    vec3 farScene = vec3(0.);
    if (room < 1.) {
        float lod = clamp(log2(max(1.0, pixel * 103.0)), 0.0, 2.7);
        frontScene = orbLake(R, lod);
        farScene = orbLake(exitRay, max(0., lod - .65));
    }
    if (room > 0.) {
        frontScene = mix(frontScene, orbStudio(R), room);
        farScene = mix(farScene, orbStudio(exitRay), room);
    }
    vec3 transmission = farScene * mix(vec3(1.), glassDye, .68 * dyed) * 3.0;
#ifdef MEMORY_STILL
    // A frame can expose the inside of the orb, never the scene behind it.
    // Blend straight colour here before reflections and highlights are added.
    if (stillPixel.a < 1.) {
        vec3 lining = mix(vec3(.055,.085,.145), .24 * glassDye, .5 * dyed);
        lining *= .68 + .65 * light + .22 * (1. - thickness);
        body = mix(lining, body, stillPixel.a);
    }
#endif
    body = mix(body, transmission, shell * (.89 - .15 * dyed) * accent.a);
    float farLight = clamp(dot(farScene, vec3(1.,2.,.55)), .0, .82);
    vec3 glow = glassDye * strength * knobs.z *
        (.109 + thickness * (.18 + .4 * light) + shell * (.135 + .68 * farLight));
    // Light entering from above exits through a narrow, decentered caustic
    // on the far surface. Broader coloured shoulders frame the white focus.
    float pool = dot(exitRay, normalize(vec3(-.305, .698, -.646)));
    float soft = smoothstep(.61, .982, pool);
    float focus = smoothstep(.908, .999, pool);
    float left = dot(exitRay, normalize(vec3(.46, .641, -.612)));
    float spark = smoothstep(.972, .9999, left);
    float arc = smoothstep(.60, .964, r) * (.075 + 1.21 * top + .59 * lower);
    vec3 fire = (.135 + 1.29 * dyed) * glassDye * (arc + .81 * soft * thickness);
    fire += hot * ((.52 + .56 * dyed) * focus + .63 * spark) * (.23 + .77 * shell);
    // Roll off bright *emission* before adding specular reflections. The
    // brightest part of a coloured ball should still register a white glint.
    vec3 energy = glow + knobs.w * fire;
    float peak = max(energy.r, max(energy.g, energy.b));
    body += energy / (1.0 + .61 * max(0.0, peak - .45));
    // A narrow, angled return from the internal interface. The reflection
    // follows the bent ray rather than tracing a fixed circle around the image.
    float band = abs(exitRay.y + .18 * exitRay.x - .725);
    float caustic = 1.0 - smoothstep(.006, .062 + 1.5 * pixel, band);
    caustic *= smoothstep(.68, .98, pool) * shell * smoothstep(.0, .28, -exitRay.z);
    body += knobs.w * (hot * .73 + .23) * caustic;
    body *= (1.0 - F) * (1.0 - .33 * horizon * thickness * accent.a);

    // Area lights live in world space. A crisp, split reflection on the
    // front face and a displaced, inverted return in the back of the sphere
    // change separately when the viewer leans or the ball moves.
    vec3 axis = normalize(vec3(-.205, .965, .154));
    vec3 across = normalize(vec3(.965, .205, 0.0));
    vec3 up = cross(across, axis);
    vec2 plane = vec2(dot(R, across), dot(R, up));
    vec2 area = abs(plane);
    float rect = max(area.x - .425, area.y - .117);
    float gate = smoothstep(.54, .83, dot(R,axis));
    float softness = .018 + pixel * .86;
    float window = (1.0 - smoothstep(-softness, softness, rect)) * gate;
    float split = smoothstep(.018, .029 + softness, abs(plane.x - .208));
    float wash = (1.0 - smoothstep(-.018, .275, rect)) * gate;
    float dotKey = dot(R, normalize(vec3(-.769, .121, .627)));
    float point = smoothstep(.9978 - .038 * pixel, .99981, dotKey);
    float blaze = .0028 / (1.0028 - min(1.0, dotKey));

    // Shelves flank the open centre of the theatre. These narrow softbox
    // returns have a dark adjacent side, like flags in glass photography.
    float sideGate = smoothstep(.18, .48, -R.z) * smoothstep(.52,.74,abs(R.x));
    float stripe = abs(R.x + .085 * R.y - .79);
    float flag = 1.0 - smoothstep(.018, .19, stripe);
    float strip = (1.0 - smoothstep(.015, .041 + softness, stripe)) *
                  smoothstep(-.36, -.09, R.y) * (1.0 - smoothstep(.24, .64, R.y));
    float flank = (1.0 - smoothstep(.0, .027 + softness, abs(R.x + .815))) *
                  smoothstep(-.49, -.11, R.y) * (1.0 - smoothstep(.25, .61, R.y));
    // A slanted dark flag gives the edge of the reflected window contrast
    // against bright scenes. It remains tied to the light, not the video.
    float shade = gate * smoothstep(.09,.175,plane.y) *
                  (1.0 - smoothstep(.185,.46,plane.y)) * (1.0 - smoothstep(.32,.62,area.x));
    body *= 1.0 - (.56 * flag * sideGate + .46 * shade) * accent.a;
    vec3 white = mix(vec3(1.0, .982, .925), vec3(1.0, .997, .986), room);
    vec3 reflected = white * (window * (.11 + .52 * split) + .13 * wash + 1.04 * point + .68 * blaze)
                   + sideGate * (vec3(.74,.91,1.) * strip * .69 + white * flank * .36);
    // One bounce on the inner rear surface, exiting again at the front.
    // The point light returns at a different disparity to the front glint.
    vec3 bounced = insideRay - (2.0 * cosT) * back;
    vec3 secondExit = back + (2.0 * cosT) * bounced;
    vec3 ghostRay = 1.47 * bounced + (mu - 1.47 * cosT) * secondExit;
    float ghostKey = dot(ghostRay, normalize(vec3(-.769, .121, .627)));
    float ghost = .0019 / (1.0019 - min(1., ghostKey));
    reflected += hot * (.49 * ghost + .12 * smoothstep(.987, 1., ghostKey)) * thickness;
    // An uncoloured Fresnel return is essential for reading the surface
    // over a luminous core. Remove the blue sky gradient along with the lake.
    float sky = smoothstep(-.24, .87, R.y);
    vec3 skylight = mix(vec3(.062,.087,.135),vec3(.48,.66,.92),sky);
    vec3 environment = frontScene * 3.15 + mix(skylight, vec3(.108 + .44 * sky), room);
    environment += hot * (.19 + .99 * top + .62 * lower + .26 * dyed) * knobs.w;
    rgb = body + F * (.24 + .76 * accent.a) * environment + accent.a * reflected;

    // Projector light catches the curved sides. Keep the clear aperture
    // unchanged, including dark frames and the disparity in each eye.
    if (touch.y < 0.) {
        float scatter = thickness * (1. - smoothstep(.90, 1., r));
        float caustic = max(0., dot(N, normalize(vec3(.48, -.78, .4))));
        vec3 spill = mix(hot, white, .28) * (.065 + .21 * caustic * caustic);
        rgb += (-touch.y * scatter) * spill * max(vec3(0.), 1. - rgb);
    }

    // A pair of inclined, broken paths on the curved surface. Their tips
    // disappear behind the sphere. No billboard or luminous outer mesh.
    if (touch.y > 0.001) {
        float phase = touch.x * 2.15;
        vec2 axis = vec2(cos(phase), sin(phase));
        float a = dot(n.xz, axis);
        float b = dot(n.xz, vec2(-axis.y, axis.x));
        float ribbon = n.y + 0.32 * a + 0.12 * (a*a - b*b);
        float mist = 1.0 - smoothstep(0.0, 0.14, abs(ribbon));
        float silk = 1.0 - smoothstep(0.0, 0.024, abs(ribbon));
        float wisp = 1.0 - smoothstep(0.0, 0.014, abs(ribbon - 0.09 * b));
        float tail = smoothstep(-0.6, 0.95, b) * (0.16 + 0.84 * thickness);
        float tip = smoothstep(0.925, 1.0, b) * mist;
        float ice = (1.0 - smoothstep(0.04, 1.0, touch.z));
        float sweep = 1.0 - smoothstep(0.0, 0.22, abs(n.y + 1.1 - 2.3 * touch.z));
        vec3 crystal = vec3(0.48, 0.89, 1.0);
        vec3 iridescent = mix(tint, crystal, 0.14 + 0.74 * ice);
        rgb += touch.y * (tail * (iridescent * (0.42 * mist + 0.7 * silk) + vec3(0.55) * wisp)
            + vec3(1.0, 0.97, 0.88) * tip
            + crystal * ice * (0.24 + 0.72 * touch.w) * (sweep + 0.43 * thickness));
    }

    // Transmit the refracted environment inside the glass, never the room
    // behind the framebuffer. Reuse the far-side ray for both media paths.
    // Only antialiasing at the physical silhouette and exterior glow use alpha.
    float glint = max(reflected.b, reflected.r) * accent.a;
    float coverage = .98 - (.31 - .145 * dyed) * shell + .38 * F + .68 * glint;
    rgb = mix(farScene, rgb, clamp(coverage, 0., 1.));
    // Roll into the existing highlights without clipping the specular peaks.
    rgb += min(bloom, vec3(1.)) * max(vec3(0.), 1. - rgb);
    alpha = mix(emission, 1., smoothstep(0., max(.006, pixel*.62), 1.0-r));
}

#if !defined(MEMORY_WEB) && !defined(MEMORY_STILL) && !defined(MEMORY_DOCK)
void memoryMovie(vec2 uv, vec4 sharp, vec4 knobs, vec4 accent, vec2 fit,
                 vec3 pObject, vec3 vWorld, vec4 touch, sampler2D poster,
                 vec2 transition, sampler2D lake, float roomMix, out vec3 rgb, out float alpha) {
    memoryOrb(uv, sharp, knobs, accent, fit, pObject, vWorld, touch, rgb, alpha);
}
#endif
