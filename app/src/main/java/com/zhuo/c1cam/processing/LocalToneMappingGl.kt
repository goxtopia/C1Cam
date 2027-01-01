package com.zhuo.c1cam.processing

import android.opengl.GLES30 as G
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Three GPU passes, no CPU readback. Context and resources belong to CaptureGlRenderer.
 *
 * Uses GL_NEAREST + texelFetch on the 16-bit packed guide/base textures so hardware
 * bilinear filtering can never corrupt MSB/LSB carry boundaries on mobile GPUs.
 */
internal class LocalToneMappingGl {
    private val textures = IntArray(3)
    private val programs = IntArray(3)
    private val uniforms = Array(3) { PassUniforms() }
    private var framebuffer = 0
    private var width = 0
    private var height = 0
    private var guideWidth = 0
    private var guideHeight = 0

    fun render(
        w: Int,
        h: Int,
        rgb: Boolean,
        source: IntArray,
        params: ToneMappingParams = ToneMappingParams.DEFAULT
    ): Int {
        if (programs[0] == 0) initialize()
        if (w != width || h != height) {
            width = w; height = h
            val scale = min(1f, LocalToneMapping.GUIDE_SIZE.toFloat() / max(w, h))
            guideWidth = (w * scale).roundToInt().coerceAtLeast(1)
            guideHeight = (h * scale).roundToInt().coerceAtLeast(1)
            G.glActiveTexture(G.GL_TEXTURE0)
            for (i in textures.indices) {
                G.glBindTexture(G.GL_TEXTURE_2D, textures[i])
                G.glTexImage2D(
                    G.GL_TEXTURE_2D, 0, G.GL_RGBA8,
                    if (i == 2) w else guideWidth, if (i == 2) h else guideHeight,
                    0, G.GL_RGBA, G.GL_UNSIGNED_BYTE, null
                )
            }
        }
        G.glBindFramebuffer(G.GL_FRAMEBUFFER, framebuffer)
        for (pass in 0..2) {
            val p = programs[pass]
            val u = uniforms[pass]
            G.glUseProgram(p)
            G.glFramebufferTexture2D(
                G.GL_FRAMEBUFFER, G.GL_COLOR_ATTACHMENT0,
                G.GL_TEXTURE_2D, textures[pass], 0
            )
            check(G.glCheckFramebufferStatus(G.GL_FRAMEBUFFER) == G.GL_FRAMEBUFFER_COMPLETE) {
                "WDR framebuffer incomplete"
            }
            G.glViewport(0, 0, if (pass == 2) w else guideWidth, if (pass == 2) h else guideHeight)
            // All samplers use distinct units; no texture is sampled while attached for output.
            bind(u.y, 0, source[0])
            bind(u.u, 1, source[1])
            bind(u.v, 2, source[2])
            if (u.rgb >= 0) G.glUniform1i(u.rgb, if (rgb) 1 else 0)
            if (u.guideSize >= 0) G.glUniform2f(u.guideSize, guideWidth.toFloat(), guideHeight.toFloat())
            if (pass > 0) bind(u.guide, 4, textures[0])
            if (pass == 2) {
                bind(u.base, 5, textures[1])
                G.glUniform1f(u.recoveryEv, params.exposureRecoveryEv.coerceIn(0f, 2f))
                G.glUniform1f(u.shadowLift, params.shadowLiftStops)
                G.glUniform1f(u.whiteCeiling, params.whiteCeiling)
                G.glUniform1f(u.shoulderKnee, params.shoulderKnee)
                G.glUniform1f(u.ambientGuard, params.ambientGuardStrength)
                G.glUniform1f(u.detailGain, params.detailGain)
                G.glUniform1f(u.shadowChromaMod, params.shadowChromaModeration)
            }
            G.glDrawArrays(G.GL_TRIANGLES, 0, 3)
            check(G.glGetError() == G.GL_NO_ERROR) { "WDR draw failed, pass=$pass" }
        }
        // Leave auxiliary 2D units clean and restore unit 0 for downstream shaders.
        G.glActiveTexture(G.GL_TEXTURE4)
        G.glBindTexture(G.GL_TEXTURE_2D, 0)
        G.glActiveTexture(G.GL_TEXTURE5)
        G.glBindTexture(G.GL_TEXTURE_2D, 0)
        G.glActiveTexture(G.GL_TEXTURE0)
        return textures[2]
    }

    private fun bind(location: Int, unit: Int, texture: Int) {
        if (location < 0) return
        G.glActiveTexture(G.GL_TEXTURE0 + unit)
        G.glBindTexture(G.GL_TEXTURE_2D, texture)
        G.glUniform1i(location, unit)
    }

    fun release() {
        G.glDeleteTextures(3, textures, 0)
        if (framebuffer != 0) G.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
        programs.forEach { if (it != 0) G.glDeleteProgram(it) }
        textures.fill(0); programs.fill(0); framebuffer = 0; width = 0; height = 0
    }

    private fun initialize() {
        fun shader(type: Int, source: String): Int {
            val id = G.glCreateShader(type)
            G.glShaderSource(id, source); G.glCompileShader(id)
            val status = IntArray(1); G.glGetShaderiv(id, G.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = G.glGetShaderInfoLog(id); G.glDeleteShader(id)
                error("WDR shader: $log")
            }
            return id
        }
        val fragments = arrayOf(DOWNSAMPLE, BASE, RECOMBINE)
        for (i in 0..2) {
            val vs = shader(G.GL_VERTEX_SHADER, VERTEX)
            val fs = try {
                shader(G.GL_FRAGMENT_SHADER, HEADER + fragments[i])
            } catch (e: Exception) {
                G.glDeleteShader(vs); throw e
            }
            val p = G.glCreateProgram(); programs[i] = p
            G.glAttachShader(p, vs); G.glAttachShader(p, fs); G.glLinkProgram(p)
            G.glDeleteShader(vs); G.glDeleteShader(fs)
            val status = IntArray(1); G.glGetProgramiv(p, G.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { G.glGetProgramInfoLog(p) }
            uniforms[i] = PassUniforms(
                y = G.glGetUniformLocation(p, "uY"),
                u = G.glGetUniformLocation(p, "uU"),
                v = G.glGetUniformLocation(p, "uV"),
                rgb = G.glGetUniformLocation(p, "uRgb"),
                guideSize = G.glGetUniformLocation(p, "uGuideSize"),
                guide = G.glGetUniformLocation(p, "uGuide"),
                base = G.glGetUniformLocation(p, "uBase"),
                recoveryEv = G.glGetUniformLocation(p, "uRecoveryEv"),
                shadowLift = G.glGetUniformLocation(p, "uShadowLift"),
                whiteCeiling = G.glGetUniformLocation(p, "uWhiteCeiling"),
                shoulderKnee = G.glGetUniformLocation(p, "uShoulderKnee"),
                ambientGuard = G.glGetUniformLocation(p, "uAmbientGuard"),
                detailGain = G.glGetUniformLocation(p, "uDetailGain"),
                shadowChromaMod = G.glGetUniformLocation(p, "uShadowChromaMod")
            )
        }
        G.glGenTextures(3, textures, 0)
        G.glActiveTexture(G.GL_TEXTURE0)
        for (i in textures.indices) {
            G.glBindTexture(G.GL_TEXTURE_2D, textures[i])
            // Packed 16-bit log textures (0, 1) must use GL_NEAREST to prevent MSB/LSB
            // wrap-around artifacts; output RGB texture (2) keeps GL_LINEAR for smooth resampling.
            val filter = if (i < 2) G.GL_NEAREST else G.GL_LINEAR
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, filter)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, filter)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_S, G.GL_CLAMP_TO_EDGE)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_T, G.GL_CLAMP_TO_EDGE)
        }
        val ids = IntArray(1); G.glGenFramebuffers(1, ids, 0); framebuffer = ids[0]
    }

    private data class PassUniforms(
        val y: Int = -1,
        val u: Int = -1,
        val v: Int = -1,
        val rgb: Int = -1,
        val guideSize: Int = -1,
        val guide: Int = -1,
        val base: Int = -1,
        val recoveryEv: Int = -1,
        val shadowLift: Int = -1,
        val whiteCeiling: Int = -1,
        val shoulderKnee: Int = -1,
        val ambientGuard: Int = -1,
        val detailGain: Int = -1,
        val shadowChromaMod: Int = -1
    )

    private companion object {
        val VERTEX = """#version 300 es
            out vec2 vUv;
            void main() {
                vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                vUv = p; gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
        """.trimIndent()
        val HEADER = """#version 300 es
            precision highp float;
            precision highp sampler2D;
            uniform sampler2D uY, uU, uV, uGuide, uBase;
            uniform bool uRgb;
            uniform vec2 uGuideSize;
            uniform float uRecoveryEv;
            uniform float uShadowLift;
            uniform float uWhiteCeiling;
            uniform float uShoulderKnee;
            uniform float uAmbientGuard;
            uniform float uDetailGain;
            uniform float uShadowChromaMod;
            in vec2 vUv;
            out vec4 frag;
            vec3 linearRgb(vec3 c) {
                return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), c));
            }
            vec3 encoded(vec3 c) {
                return mix(12.92*c, 1.055*pow(max(c,vec3(0.0)),vec3(1.0/2.4))-0.055, step(vec3(0.0031308),c));
            }
            vec3 source(vec2 uv) {
                vec3 c;
                if (uRgb) c = texture(uY,uv).rgb;
                else {
                    float y=texture(uY,uv).r, u=texture(uU,uv).r-0.5, v=texture(uV,uv).r-0.5;
                    c=clamp(vec3(y+1.402*v,y-0.344136*u-0.714136*v,y+1.772*u),0.0,1.0);
                }
                return linearRgb(c);
            }
            float logLum(vec3 c) { return log2(max(dot(c,vec3(0.2126,0.7152,0.0722)),1.0/4096.0)); }
            // Two UNORM8 channels store a 16-bit log guide, avoiding float-FBO extensions.
            vec2 packLog(float v) {
                float n=floor(clamp((v+12.0)/12.0,0.0,1.0)*65535.0+0.5);
                return vec2(floor(n/256.0),mod(n,256.0))/255.0;
            }
            float unpackLog(vec2 v) { return dot(v,vec2(65280.0,255.0))/65535.0*12.0-12.0; }
        """.trimIndent() + "\n"
        val DOWNSAMPLE = """
            void main() {
                vec3 c=vec3(0.0);
                for(int y=0;y<4;y++) for(int x=0;x<4;x++)
                    c+=source(vUv+(vec2(x,y)-1.5)/(4.0*uGuideSize));
                frag=vec4(packLog(logLum(c/16.0)),0.0,1.0);
            }
        """
        val BASE = """
            void main() {
                ivec2 guideMax = ivec2(uGuideSize) - ivec2(1);
                ivec2 centerCoord = clamp(ivec2(floor(vUv * uGuideSize)), ivec2(0), guideMax);
                float center = unpackLog(texelFetch(uGuide, centerCoord, 0).rg);
                float localStep = max(1.0, min(uGuideSize.x, uGuideSize.y) * 0.035 / 3.0);
                float ambientStep = max(1.0, min(uGuideSize.x, uGuideSize.y) * 0.18 / 3.0);
                float total = 0.0, weights = 0.0, ambient = 0.0, ambientWeights = 0.0;
                vec2 centerPos = vec2(centerCoord);
                for(int y=-3;y<=3;y++) for(int x=-3;x<=3;x++) {
                    vec2 d = vec2(float(x), float(y));
                    float spatial = exp(-dot(d, d) / 8.0);
                    ivec2 localPos = clamp(ivec2(floor(centerPos + d * localStep + 0.5)), ivec2(0), guideMax);
                    float l = unpackLog(texelFetch(uGuide, localPos, 0).rg);
                    float delta = l - center;
                    float w = spatial * exp(-delta * delta / (2.0 * 0.9 * 0.9));
                    total += l * w; weights += w;
                    ivec2 ambPos = clamp(ivec2(floor(centerPos + d * ambientStep + 0.5)), ivec2(0), guideMax);
                    ambient += unpackLog(texelFetch(uGuide, ambPos, 0).rg) * spatial;
                    ambientWeights += spatial;
                }
                frag = vec4(packLog(total / weights), packLog(ambient / ambientWeights));
            }
        """
        val RECOMBINE = """
            void main() {
                vec3 c = source(vUv);
                float l = logLum(c);
                ivec2 guideMax = ivec2(uGuideSize) - ivec2(1);
                vec2 p = vUv * uGuideSize - 0.5;
                vec2 f = fract(p);
                ivec2 origin = ivec2(floor(p));
                float base = 0.0, weights = 0.0, ambient = 0.0;
                for(int y=0;y<=1;y++) for(int x=0;x<=1;x++) {
                    ivec2 tc = clamp(origin + ivec2(x, y), ivec2(0), guideMax);
                    float bilinear = (x==0 ? 1.0-f.x : f.x) * (y==0 ? 1.0-f.y : f.y);
                    float delta = l - unpackLog(texelFetch(uGuide, tc, 0).rg);
                    float w = bilinear * (exp(-delta * delta / 0.98) + 0.00001);
                    vec4 b = texelFetch(uBase, tc, 0);
                    base += unpackLog(b.rg) * w; weights += w;
                    ambient += unpackLog(b.ba) * bilinear;
                }
                base /= weights;

                float blackGate = smoothstep(log2(0.0006), log2(0.006), l);
                float materialGuard = 1.0 - uAmbientGuard * smoothstep(2.5, 4.3, ambient - base);
                float darkEnv = 1.0 - smoothstep(log2(0.12), log2(0.50), ambient);
                float shadow = uShadowLift * (1.0 - smoothstep(log2(0.01), log2(0.45), base)) * darkEnv;

                float baseLin = exp2(base);
                float sceneWhite = exp2(clamp(uRecoveryEv, 0.0, 2.0));
                float recoveredLin = baseLin * sceneWhite;
                float knee = clamp(uShoulderKnee, 0.10, 0.70);
                float ceiling = clamp(uWhiteCeiling, knee + 0.05, 0.995);
                float mappedLin = recoveredLin;
                if (recoveredLin > knee) {
                    float u = recoveredLin - knee;
                    float m = max(sceneWhite - knee, 0.0001);
                    float h = ceiling - knee;
                    float invHMax = max(0.0, (1.0 / h) - (1.0 / m));
                    mappedLin = knee + u / (1.0 + u * invHMax);
                }
                float recShoulderStops = log2(max(mappedLin, 1.0/4096.0)) - base;
                float positiveGain = max(0.0, shadow + max(0.0, recShoulderStops)) * materialGuard;
                float negativeGain = min(0.0, recShoulderStops);
                float stops = (positiveGain + negativeGain) * blackGate;

                float detail = (l - base) * uDetailGain;
                c *= exp2(base + stops + detail - l);

                if (uShadowChromaMod > 0.0 && stops > 0.6 && base < log2(0.08)) {
                    float liftT = smoothstep(0.6, 2.0, stops) * (1.0 - smoothstep(log2(0.01), log2(0.08), base));
                    float desat = clamp(uShadowChromaMod * liftT, 0.0, 0.25);
                    float mappedLuma = dot(c, vec3(0.2126, 0.7152, 0.0722));
                    c = mix(c, vec3(mappedLuma), desat);
                }

                float peak = max(c.r, max(c.g, c.b));
                if (peak > 0.92) {
                    float excess = peak - 0.92;
                    float softPeak = 0.92 + 0.08 * (excess / (excess + 0.08));
                    c *= softPeak / peak;
                }

                frag = vec4(clamp(encoded(c), 0.0, 1.0), 1.0);
            }
        """
    }
}
