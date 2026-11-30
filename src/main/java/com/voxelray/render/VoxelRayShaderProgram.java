package com.voxelray.render;

import com.voxelray.VoxelRayMod;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * Manages GLSL 330 core shader programs, RGBA8 shadow FBO, 1x1 smooth shadow-adaptation FBOs,
 * and scene copy FBO for VoxelRay (OpenLTW / Mali-G615 safe).
 */
public final class VoxelRayShaderProgram {
    public static final int MAX_MODEL_PARTS = 80;

    private static final String FULLSCREEN_VERT = """
            #version 330 core
            layout(location = 0) in vec2 aPos;
            out vec2 vUv;
            void main() {
                vUv = aPos * 0.5 + 0.5;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
            """;

    private static final String RAY_SHADOW_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outShadow;

            uniform highp sampler2D u_SceneDepth;
            uniform highp sampler2D u_VoxelTree;
            uniform sampler2D u_SubVoxelGrid;
            uniform int u_EnableSubBlockVoxels;
            uniform ivec3 u_SubGridMin;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform vec2 u_DepthTexelSize;
            uniform vec3 u_SunDir;
            uniform int u_PerAreaSun;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;
            uniform int u_MaxSteps;
            uniform int u_EnableDistanceFog;
            uniform float u_FogDistanceBlocks;
            uniform int u_IsNight;
            uniform int u_EarlyRayStop;
            uniform sampler2D u_RayGlassGrid;
            uniform int u_HasRayGlassGrid;
            uniform ivec3 u_RayGlassMin;

            // Experimental: Sun-targeted 3D posed model parts & per-item collision shapes
            uniform int u_ModelPartCount;
            uniform vec3 u_ModelCenter[80];
            uniform vec3 u_ModelHalf[80];
            uniform vec2 u_ModelRot[80]; // (cosYaw, sinYaw)
            // Debug mode uniforms
            uniform int u_EnableLightPriority;
            uniform int u_DebugVoxelView;
            uniform int u_RayLockActive;
            uniform vec3 u_LockedCamPos;
            uniform mat4 u_LockedProjView;

            uint fetchU32(int idx32) {
                vec4 t = texelFetch(u_VoxelTree, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            uvec2 fetchNode(int index) {
                int base = index << 1;
                return uvec2(fetchU32(base), fetchU32(base + 1));
            }

            uint fetchSubU32(int idx32) {
                vec4 t = texelFetch(u_SubVoxelGrid, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            bool isSubVoxelOccupied(ivec3 microCell) {
                ivec3 blk = microCell >> 2;
                ivec3 rel = blk - u_SubGridMin;
                if (rel.x < 0 || rel.x >= 32 || rel.y < 0 || rel.y >= 20 || rel.z < 0 || rel.z >= 32) {
                    return false;
                }
                int bIdx = (rel.y * 32 + rel.z) * 32 + rel.x;
                int base = bIdx << 1;
                uvec2 mask = uvec2(fetchSubU32(base), fetchSubU32(base + 1));
                if (mask.x == 0u && mask.y == 0u) return false;
                ivec3 sub = microCell & 3;
                int bit = (sub.y << 4) | (sub.z << 2) | sub.x;
                return (bit < 32) ? (((mask.x >> uint(bit)) & 1u) != 0u)
                                  : (((mask.y >> uint(bit - 32)) & 1u) != 0u);
            }

            bool testBit64(uvec2 mask, int bit) {
                if (bit < 32) {
                    return ((mask.x >> uint(bit)) & 1u) != 0u;
                }
                return ((mask.y >> uint(bit - 32)) & 1u) != 0u;
            }

            int popcount32(uint v) {
                v = v - ((v >> 1u) & 0x55555555u);
                v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
                return int((((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u);
            }

            int popcountBelow(uvec2 mask, int bit) {
                if (bit == 0) return 0;
                if (bit < 32) {
                    uint m = (1u << uint(bit)) - 1u;
                    return popcount32(mask.x & m);
                }
                int low = popcount32(mask.x);
                int hiBit = bit - 32;
                uint m = (hiBit == 32) ? 0xFFFFFFFFu : ((1u << uint(hiBit)) - 1u);
                return low + popcount32(mask.y & m);
            }

            vec4 fetchRayGlass(ivec3 worldBlock) {
                if (u_HasRayGlassGrid == 0) return vec4(0.0);
                ivec3 rel = worldBlock - u_RayGlassMin;
                if (rel.x < 0 || rel.x >= 64 || rel.y < 0 || rel.y >= 32 || rel.z < 0 || rel.z >= 64) {
                    return vec4(0.0);
                }
                int idx = (rel.y * 64 + rel.z) * 64 + rel.x;
                return texelFetch(u_RayGlassGrid, ivec2(idx & 2047, idx >> 11), 0);
            }

            bool isVoxelOccupied(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchU32(dirIdx << 1);
                if (leafBase == 0xFFFFFFFFu) {
                    return false;
                }

                ivec3 local = rel & 15;
                ivec3 c = local >> 2;
                int cBit = (c.y << 4) | (c.z << 2) | c.x;
                uvec2 coarse = fetchNode(int(leafBase));
                if (!testBit64(coarse, cBit)) {
                    return false;
                }

                int leafSlot = int(leafBase) + 1 + popcountBelow(coarse, cBit);
                uvec2 leaf = fetchNode(leafSlot);
                ivec3 l = local & 3;
                int lBit = (l.y << 4) | (l.z << 2) | l.x;
                return testBit64(leaf, lBit);
            }

            bool intersectAABB(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax, float maxDist) {
                vec3 inv = 1.0 / mix(rd, vec3(1e-5), lessThan(abs(rd), vec3(1e-5)));
                vec3 t0 = (bmin - ro) * inv;
                vec3 t1 = (bmax - ro) * inv;
                vec3 tmin = min(t0, t1);
                vec3 tmax = max(t0, t1);
                float tNear = max(max(tmin.x, tmin.y), tmin.z);
                float tFar = min(min(tmax.x, tmax.y), tmax.z);
                return tFar >= max(tNear, 0.001) && tNear < maxDist;
            }

            // Tests if a sun ray passes through an oriented 3D model part (yaw-rotated box)
            bool intersectOrientedModelPart(vec3 ro, vec3 rd, vec3 center, vec3 halfExt, vec2 rot) {
                vec3 rel = ro - center;
                float c = rot.x;
                float s = rot.y;
                // Rotate ray origin & direction into the model part's local space
                vec3 lro = vec3(rel.x * c + rel.z * s, rel.y, -rel.x * s + rel.z * c);
                vec3 lrd = vec3(rd.x * c + rd.z * s, rd.y, -rd.x * s + rd.z * c);
                return intersectAABB(lro, lrd, -halfExt, halfExt, 28.0);
            }

            void main() {
                float depth = texture(u_SceneDepth, vUv).r;
                // Skip sky (depth >= 0.9999) AND first-person hand / held items (depth < 0.08)
                if (depth >= 0.9999 || depth < 0.08) {
                    outShadow = vec4(1.0, 0.0, 1.0, 1.0);
                    return;
                }

                vec4 ndc = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 worldRel = u_InvProjView * ndc;
                if (abs(worldRel.w) < 1e-5) {
                    outShadow = vec4(1.0, 0.0, clamp(depth, 0.0, 1.0), 0.0);
                    return;
                }
                worldRel.xyz /= worldRel.w;
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                float camDist = length(worldRel.xyz);

                // Ignore anything deep inside the fog (zero shadow work + zero far flickering!)
                float fogFade = 1.0;
                if (u_EnableDistanceFog == 1) {
                    if (camDist >= u_FogDistanceBlocks * 0.96) {
                        outShadow = vec4(1.0, 0.0, clamp(depth, 0.0, 1.0), 0.0);
                        return;
                    }
                    fogFade = 1.0 - smoothstep(u_FogDistanceBlocks * 0.78, u_FogDistanceBlocks * 0.98, camDist);
                }

                // v1.4: 4-tap Min-Diff Cross-Pattern Normal Reconstruction on full-res u_SceneDepth!
                // Eliminates downscaled 2x2 dFdx/dFdy quad cross-edge corruption that caused daytime leaf/grass flickering.
                vec2 tx = u_DepthTexelSize;
                float dL = texture(u_SceneDepth, clamp(vUv - vec2(tx.x, 0.0), vec2(0.001), vec2(0.999))).r;
                float dR = texture(u_SceneDepth, clamp(vUv + vec2(tx.x, 0.0), vec2(0.001), vec2(0.999))).r;
                float dD = texture(u_SceneDepth, clamp(vUv - vec2(0.0, tx.y), vec2(0.001), vec2(0.999))).r;
                float dU = texture(u_SceneDepth, clamp(vUv + vec2(0.0, tx.y), vec2(0.001), vec2(0.999))).r;

                bool useL = abs(dL - depth) < abs(dR - depth);
                bool useD = abs(dD - depth) < abs(dU - depth);
                vec2 uvH = clamp(vUv + vec2(useL ? -tx.x : tx.x, 0.0), vec2(0.001), vec2(0.999));
                vec2 uvV = clamp(vUv + vec2(0.0, useD ? -tx.y : tx.y), vec2(0.001), vec2(0.999));
                vec4 wH = u_InvProjView * vec4(uvH * 2.0 - 1.0, (useL ? dL : dR) * 2.0 - 1.0, 1.0);
                vec4 wV = u_InvProjView * vec4(uvV * 2.0 - 1.0, (useD ? dD : dU) * 2.0 - 1.0, 1.0);
                vec3 pH = wH.xyz / max(abs(wH.w), 1e-5);
                vec3 pV = wV.xyz / max(abs(wV.w), 1e-5);
                vec3 dpdx = useL ? (worldRel.xyz - pH) : (pH - worldRel.xyz);
                vec3 dpdy = useD ? (worldRel.xyz - pV) : (pV - worldRel.xyz);

                float gradThreshold = 0.22 + camDist * 0.032;
                bool isThinFoliage = (length(dpdx) > gradThreshold) || (length(dpdy) > gradThreshold);
                vec3 normal = vec3(0.0, 1.0, 0.0);
                if (!isThinFoliage) {
                    vec3 rawN = cross(dpdx, dpdy);
                    float nLen = length(rawN);
                    if (nLen > 1e-5) {
                        vec3 candN = rawN / nLen;
                        if (dot(candN, -worldRel.xyz) < 0.0) candN = -candN;
                        vec3 an = abs(candN);
                        float maxAxis = max(an.x, max(an.y, an.z));
                        if (maxAxis < 0.92) {
                            isThinFoliage = true;
                        } else if (an.x >= an.y && an.x >= an.z) {
                            normal = vec3(sign(candN.x), 0.0, 0.0);
                        } else if (an.y >= an.x && an.y >= an.z) {
                            normal = vec3(0.0, sign(candN.y), 0.0);
                        } else {
                            normal = vec3(0.0, 0.0, sign(candN.z));
                        }
                    } else {
                        isThinFoliage = true;
                    }
                }

                vec3 dir;
                if (u_PerAreaSun == 1) {
                    vec2 areaOriginXZ = floor(worldPos.xz / 512.0) * 512.0 + 256.0;
                    vec3 areaSunPos = vec3(areaOriginXZ.x, 64.0, areaOriginXZ.y) + normalize(u_SunDir) * 600.0;
                    dir = normalize(areaSunPos - worldPos);
                } else {
                    dir = normalize(u_SunDir);
                }
                float ndotl = dot(normal, dir);

                // Ray state: 1.0 = unobstructed sunlight, 0.0 = attenuated/shadowed (non-stackable)
                // Thin non-block foliage (grass/ferns/vines) skips back-face cutoff so cross-quads never turn dark/blurry
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                ivec3 selfBlock = ivec3(floor(worldPos - normal * 0.04));
                ivec3 behindBlock = ivec3(floor(worldPos + viewDir * 0.06));
                ivec3 frontBlock = ivec3(floor(worldPos - viewDir * 0.06));
                bool isSelfGlass = (u_HasRayGlassGrid == 1) && (
                    fetchRayGlass(selfBlock).a > 0.25 ||
                    fetchRayGlass(behindBlock).a > 0.25 ||
                    fetchRayGlass(frontBlock).a > 0.25
                );
                if (isSelfGlass) {
                    if (fetchRayGlass(behindBlock).a > 0.25) selfBlock = behindBlock;
                    else if (fetchRayGlass(frontBlock).a > 0.25) selfBlock = frontBlock;
                }

                float shadowVal = 1.0;
                if (u_IsNight == 1) {
                    // Nighttime: no sun, skip sun shadow tracing completely!
                    shadowVal = 1.0;
                } else if (!isThinFoliage && !isSelfGlass && ndotl <= ((u_EnableLightPriority == 1) ? 0.065 : 0.04)) {
                    shadowVal = 0.0;
                } else {
                    float distBias = 0.06 + camDist * 0.002;
                    ivec3 startCell = selfBlock;
                    vec3 origRayPos = worldPos + normal * 0.025 + dir * 0.015;
                    // For glass OR thin foliage/bushes/cutout leaves, trace cleanly from block center pushed toward the sun
                    // so grass/bushes/leaves NEVER self-shadow or flicker at grazing angles while still catching tree/cliff shadows!
                    // Top-of-block biased ray origin for thin foliage/grass/leaves: never self-shadows into adjacent leaf/dirt,
                    // while accurately receiving overhead canopy & cliff shadows!
                    vec3 rayPos = isSelfGlass
                        ? (vec3(selfBlock) + vec3(0.5) + dir * 0.65)
                        : (isThinFoliage
                            ? (vec3(floor(worldPos)) + vec3(0.5, 0.92, 0.5) + dir * 0.18)
                            : (worldPos + normal * distBias + dir * distBias));
                    ivec3 stepSign = ivec3(greaterThanEqual(dir, vec3(0.0))) * 2 - 1;
                    vec3 safeDir = mix(dir, vec3(stepSign) * 1e-5, lessThan(abs(dir), vec3(1e-5)));
                    vec3 invDir = 1.0 / safeDir;

                    // [VERY EXPERIMENTAL] Near-field 4x4x4 micro-voxel DDA (0.25-block resolution!)
                    bool hitMicro = false;
                    if (u_EnableSubBlockVoxels == 1) {
                        vec3 mPos = (worldPos + normal * 0.08 + dir * 0.06) * 4.0;
                        ivec3 mStart = ivec3(floor((worldPos - normal * 0.03) * 4.0));
                        ivec3 mCell = ivec3(floor(mPos));
                        ivec3 mMin = u_SubGridMin * 4;
                        ivec3 mMax = (u_SubGridMin + ivec3(32, 20, 32)) * 4;
                        bool startedInMicro = all(greaterThanEqual(mCell, mMin)) && all(lessThan(mCell, mMax));

                        if (startedInMicro) {
                            ivec3 mStep = stepSign;
                            vec3 mNext = vec3(mCell + max(mStep, ivec3(0)));
                            vec3 mTMax = (mNext - mPos) * invDir;
                            vec3 mTDelta = abs(invDir);

                            for (int mi = 0; mi < 96; mi++) {
                                if (any(lessThan(mCell, mMin)) || any(greaterThanEqual(mCell, mMax))) {
                                    break;
                                }
                                if ((mi > 0 || mCell != mStart) && isSubVoxelOccupied(mCell)) {
                                    shadowVal = 0.0;
                                    hitMicro = true;
                                    break;
                                }
                                if (mTMax.x < mTMax.y && mTMax.x < mTMax.z) {
                                    mCell.x += mStep.x;
                                    mTMax.x += mTDelta.x;
                                } else if (mTMax.y < mTMax.z) {
                                    mCell.y += mStep.y;
                                    mTMax.y += mTDelta.y;
                                } else {
                                    mCell.z += mStep.z;
                                    mTMax.z += mTDelta.z;
                                }
                            }
                            if (!hitMicro) {
                                rayPos = vec3(mCell) * 0.25 + vec3(0.125);
                                startCell = ivec3(floor(rayPos));
                            }
                        }
                    }

                    ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);

                    ivec3 cell = ivec3(floor(rayPos));
                    ivec3 stepDir = stepSign;
                    vec3 nextBoundary = vec3(cell + max(stepDir, ivec3(0)));
                    vec3 tMax = (nextBoundary - rayPos) * invDir;
                    vec3 tDelta = abs(invDir);

                    for (int i = 0; !hitMicro && i < u_MaxSteps; i++) {
                        if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMaxBlock))) {
                            break;
                        }
                        if ((i > 0 || cell != startCell) && isVoxelOccupied(cell)) {
                            shadowVal = 0.0;
                            break;
                        }
                        if (tMax.x < tMax.y && tMax.x < tMax.z) {
                            cell.x += stepDir.x;
                            tMax.x += tDelta.x;
                        } else if (tMax.y < tMax.z) {
                            cell.y += stepDir.y;
                            tMax.y += tDelta.y;
                        } else {
                            cell.z += stepDir.z;
                            tMax.z += tDelta.z;
                        }
                    }

                    // Experimental: Sun rays passing through posed 3D player/entity model parts & held items
                    if ((u_EarlyRayStop == 0 || shadowVal > 0.5) && u_ModelPartCount > 0) {
                        for (int m = 0; m < u_ModelPartCount; m++) {
                            if (intersectOrientedModelPart(origRayPos, dir, u_ModelCenter[m], u_ModelHalf[m], u_ModelRot[m])) {
                                if (u_EarlyRayStop == 1) {
                                    shadowVal = 0.0;
                                    break;
                                } else {
                                    shadowVal *= 0.25;
                                }
                            }
                        }
                    }


                }
                // If /debug ray lock is active, only apply shadows inside the locked 2nd camera's frustum!
                float debugViz = 0.0;
                if (u_RayLockActive == 1) {
                    vec4 lc = u_LockedProjView * vec4(worldPos - u_LockedCamPos, 1.0);
                    bool inLock = (lc.w > 0.05)
                        && (abs(lc.x) <= lc.w)
                        && (abs(lc.y) <= lc.w)
                        && (lc.z >= -lc.w && lc.z <= lc.w);
                    if (!inLock) {
                        shadowVal = 1.0;
                    } else {
                        vec2 lndc = abs(lc.xy / lc.w);
                        if (max(lndc.x, lndc.y) > 0.96) {
                            debugViz = 0.85; // Cyan frustum border of locked camera
                        }
                    }
                }

                // Debug Voxelization Overlay: show 1x1 64-tree voxel cells & 4x4x4 micro-voxel cells in world space!
                if (u_DebugVoxelView == 1) {
                    ivec3 curBlk = ivec3(floor(worldPos - normal * 0.03));
                    bool occ = isVoxelOccupied(curBlk);
                    vec3 f1 = fract(worldPos);
                    float edge1 = min(min(min(f1.x, 1.0 - f1.x), min(f1.y, 1.0 - f1.y)), min(f1.z, 1.0 - f1.z));
                    if (occ) {
                        debugViz = (edge1 < 0.06) ? 1.0 : 0.45;
                    }
                    if (u_EnableSubBlockVoxels == 1) {
                        ivec3 curMicro = ivec3(floor((worldPos - normal * 0.02) * 4.0));
                        if (isSubVoxelOccupied(curMicro)) {
                            vec3 f4 = fract(worldPos * 4.0);
                            float edge4 = min(min(min(f4.x, 1.0 - f4.x), min(f4.y, 1.0 - f4.y)), min(f4.z, 1.0 - f4.z));
                            debugViz = (edge4 < 0.12) ? 0.95 : 0.65;
                        }
                    }
                }

                // r = shadow, g = surfaceType (1.0 = solid, 0.6 = thin foliage, 0.0 = sky/hand), b = depth,
                // a = upwardNormal (normal mode) OR debugViz (when debug voxel/raylock active)
                shadowVal = mix(1.0, shadowVal, fogFade);
                float surfMask = (isThinFoliage ? 0.6 : 1.0) * step(0.02, fogFade);
                float upMask = (u_DebugVoxelView == 1 || u_RayLockActive == 1) ? debugViz : (isThinFoliage ? 0.0 : clamp(normal.y, 0.0, 1.0));
                outShadow = vec4(shadowVal, surfMask, clamp(depth, 0.0, 1.0), upMask);
            }
            """;

    // [BETA / EXPERIMENTAL] Clean from-scratch raytraced dynamic lighting:
    // Uses camera-pulled safeOrigin (worldPos - viewDir * eps) -> ZERO dFdx/dFdy oscillation, ZERO horizontal stripes!
    // Outputs RGB = raytraced stacked light, A = occluded shadow ratio (cancels vanilla light ONLY behind real occluders!).
    private static final String DYN_LIGHT_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outDynLight;

            uniform highp sampler2D u_SceneDepth;
            uniform highp sampler2D u_VoxelTree;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;
            uniform int u_EarlyRayStop;

            uniform highp sampler2D u_DynLightListTex;
            uniform int u_DynLightCount;
            uniform float u_DynAreaHalfBlocks;

            float unpackS16(float loNorm, float hiNorm, float rng) {
                float lo = floor(loNorm * 255.0 + 0.5);
                float hi = floor(hiNorm * 255.0 + 0.5);
                float iv = lo + hi * 256.0;
                return (iv / 65535.0) * (2.0 * rng) - rng;
            }

            float unpackU16(float loNorm, float hiNorm, float maxV) {
                float lo = floor(loNorm * 255.0 + 0.5);
                float hi = floor(hiNorm * 255.0 + 0.5);
                float iv = lo + hi * 256.0;
                return (iv / 65535.0) * maxV;
            }

            uint fetchU32(int idx32) {
                vec4 t = texelFetch(u_VoxelTree, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            uvec2 fetchNode(int index) {
                int base = index << 1;
                return uvec2(fetchU32(base), fetchU32(base + 1));
            }

            bool testBit64(uvec2 mask, int bit) {
                if (bit < 32) return ((mask.x >> uint(bit)) & 1u) != 0u;
                return ((mask.y >> uint(bit - 32)) & 1u) != 0u;
            }

            int popcount32(uint v) {
                v = v - ((v >> 1u) & 0x55555555u);
                v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
                return int((((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u);
            }

            int popcountBelow(uvec2 mask, int bit) {
                if (bit == 0) return 0;
                if (bit < 32) {
                    uint m = (1u << uint(bit)) - 1u;
                    return popcount32(mask.x & m);
                }
                int low = popcount32(mask.x);
                int hiBit = bit - 32;
                uint m = (hiBit == 32) ? 0xFFFFFFFFu : ((1u << uint(hiBit)) - 1u);
                return low + popcount32(mask.y & m);
            }

            bool isVoxelOccupied(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchU32(dirIdx << 1);
                if (leafBase == 0xFFFFFFFFu) return false;
                ivec3 local = rel & 15;
                ivec3 c = local >> 2;
                int cBit = (c.y << 4) | (c.z << 2) | c.x;
                uvec2 coarse = fetchNode(int(leafBase));
                if (!testBit64(coarse, cBit)) return false;
                int leafSlot = int(leafBase) + 1 + popcountBelow(coarse, cBit);
                uvec2 leaf = fetchNode(leafSlot);
                ivec3 l = local & 3;
                int lBit = (l.y << 4) | (l.z << 2) | l.x;
                return testBit64(leaf, lBit);
            }

            void main() {
                float depth = texture(u_SceneDepth, vUv).r;
                if (depth >= 0.9999 || depth < 0.08 || u_DynLightCount <= 0) {
                    outDynLight = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }
                vec4 ndc = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 worldRel = u_InvProjView * ndc;
                if (abs(worldRel.w) < 1e-5) {
                    outDynLight = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }
                worldRel.xyz /= worldRel.w;
                float camDist = length(worldRel.xyz);
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                float areaDist = max(abs(worldRel.x), abs(worldRel.z));
                float inArea = 1.0 - smoothstep(max(2.0, u_DynAreaHalfBlocks - 5.0), u_DynAreaHalfBlocks, areaDist);
                if (inArea <= 0.005) {
                    outDynLight = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }

                // Pull ray origin strictly into OPEN AIR toward camera!
                // If Mali/OpenLTW depth quantization dips worldPos into the solid floor (y=63), nudge out along -viewDir
                // until guaranteed in open air — completely eliminates horizontal sawtooth floor-clipping stripes!
                vec3 safeOrigin = worldPos - viewDir * (0.06 + camDist * 0.002);
                for (int n = 0; n < 4; n++) {
                    if (!isVoxelOccupied(ivec3(floor(safeOrigin)))) break;
                    safeOrigin -= viewDir * 0.22;
                }
                ivec3 origCell = ivec3(floor(safeOrigin));
                if (isVoxelOccupied(origCell - ivec3(0, 1, 0)) && fract(safeOrigin.y) < 0.16) {
                    safeOrigin.y = floor(safeOrigin.y) + 0.16;
                }
                ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);

                vec3 rayLight = vec3(0.0);
                float rawStrength = 0.0;
                float visStrength = 0.0;

                for (int li = 0; li < 24; li++) {
                    if (li >= u_DynLightCount) break;
                    int tx = li * 4;
                    vec4 t0 = texelFetch(u_DynLightListTex, ivec2(tx, 0), 0);
                    vec4 t1 = texelFetch(u_DynLightListTex, ivec2(tx + 1, 0), 0);
                    vec3 lCol = texelFetch(u_DynLightListTex, ivec2(tx + 2, 0), 0).rgb;
                    vec3 lRel = vec3(
                        unpackS16(t0.r, t0.g, 64.0),
                        unpackS16(t0.b, t0.a, 64.0),
                        unpackS16(t1.r, t1.g, 64.0)
                    );
                    float lRad = unpackU16(t1.b, t1.a, 32.0);
                    vec3 lPos = lRel + u_CameraPos;
                    vec3 toL = lPos - safeOrigin;
                    float dist = length(toL);
                    if (dist >= lRad || dist < 0.05) continue;

                    float atten = clamp(1.0 - dist / lRad, 0.0, 1.0);
                    float falloff = pow(atten, 1.85);
                    rawStrength += falloff;

                    vec3 lDir = toL / dist;
                    ivec3 lightCell = ivec3(floor(lPos));
                    ivec3 cell = ivec3(floor(safeOrigin));
                    ivec3 stepDir = ivec3(greaterThanEqual(lDir, vec3(0.0))) * 2 - 1;
                    vec3 safeDir = mix(lDir, vec3(stepDir) * 1e-5, lessThan(abs(lDir), vec3(1e-5)));
                    vec3 invDir = 1.0 / safeDir;
                    vec3 tMax = (vec3(cell + max(stepDir, ivec3(0))) - safeOrigin) * invDir;
                    vec3 tDelta = abs(invDir);

                    float vis = 1.0;
                    float tCur = 0.0;
                    float maxT = dist - 0.18;
                    int maxSt = min(36, int(ceil(dist * 1.8)) + 2);
                    for (int s = 0; s < maxSt; s++) {
                        if (cell == lightCell || tCur >= maxT) break;
                        if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMaxBlock))) break;
                        if (tCur > 0.14 && isVoxelOccupied(cell)) {
                            if (u_EarlyRayStop == 1) {
                                vis = 0.0;
                                break;
                            } else {
                                vis *= 0.25;
                                if (vis < 0.05) { vis = 0.0; break; }
                            }
                        }
                        if (tMax.x < tMax.y && tMax.x < tMax.z) {
                            tCur = tMax.x;
                            cell.x += stepDir.x;
                            tMax.x += tDelta.x;
                        } else if (tMax.y < tMax.z) {
                            tCur = tMax.y;
                            cell.y += stepDir.y;
                            tMax.y += tDelta.y;
                        } else {
                            tCur = tMax.z;
                            cell.z += stepDir.z;
                            tMax.z += tDelta.z;
                        }
                    }

                    visStrength += falloff * vis;
                    if (vis > 0.01) {
                        rayLight += lCol * (falloff * vis);
                    }
                }

                // Occluded ratio: 0.0 outside light radii or when unobstructed; 1.0 ONLY when blocked by a real wall/block!
                float occluded = (rawStrength > 0.01)
                    ? clamp((rawStrength - visStrength) / rawStrength, 0.0, 1.0) * smoothstep(0.02, 0.18, rawStrength)
                    : 0.0;
                outDynLight = vec4(clamp(rayLight * 0.55 * inArea, 0.0, 1.0), occluded * inArea);
            }
            """;

    // Colored sunlight pass: tints & slightly dims sunlight rays passing through colored transparent blocks within 4 chunks
    private static final String COLORED_SUN_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outColoredSun;

            uniform highp sampler2D u_SceneDepth;
            uniform highp sampler2D u_VoxelTree;
            uniform highp sampler2D u_ColoredGlassGrid;
            uniform ivec3 u_ColoredMin;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform vec3 u_SunDir;
            uniform int u_PerAreaSun;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;

            uint fetchU32(int idx32) {
                vec4 t = texelFetch(u_VoxelTree, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            uvec2 fetchNode(int index) {
                int base = index << 1;
                return uvec2(fetchU32(base), fetchU32(base + 1));
            }

            bool testBit64(uvec2 mask, int bit) {
                if (bit < 32) return ((mask.x >> uint(bit)) & 1u) != 0u;
                return ((mask.y >> uint(bit - 32)) & 1u) != 0u;
            }

            int popcount32(uint v) {
                v = v - ((v >> 1u) & 0x55555555u);
                v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
                return int((((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u);
            }

            int popcountBelow(uvec2 mask, int bit) {
                if (bit == 0) return 0;
                if (bit < 32) {
                    uint m = (1u << uint(bit)) - 1u;
                    return popcount32(mask.x & m);
                }
                int low = popcount32(mask.x);
                int hiBit = bit - 32;
                uint m = (hiBit == 32) ? 0xFFFFFFFFu : ((1u << uint(hiBit)) - 1u);
                return low + popcount32(mask.y & m);
            }

            bool isVoxelOccupied(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchU32(dirIdx << 1);
                if (leafBase == 0xFFFFFFFFu) return false;
                ivec3 local = rel & 15;
                ivec3 c = local >> 2;
                int cBit = (c.y << 4) | (c.z << 2) | c.x;
                uvec2 coarse = fetchNode(int(leafBase));
                if (!testBit64(coarse, cBit)) return false;
                int leafSlot = int(leafBase) + 1 + popcountBelow(coarse, cBit);
                uvec2 leaf = fetchNode(leafSlot);
                ivec3 l = local & 3;
                int lBit = (l.y << 4) | (l.z << 2) | l.x;
                return testBit64(leaf, lBit);
            }

            vec4 fetchColoredGlass(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_ColoredMin;
                if (rel.x < 0 || rel.x >= 64 || rel.y < 0 || rel.y >= 32 || rel.z < 0 || rel.z >= 64) {
                    return vec4(0.0);
                }
                int idx = (rel.y * 64 + rel.z) * 64 + rel.x;
                return texelFetch(u_ColoredGlassGrid, ivec2(idx & 2047, idx >> 11), 0);
            }

            void main() {
                float depth = texture(u_SceneDepth, vUv).r;
                if (depth >= 0.9999 || depth < 0.08) {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                    return;
                }
                vec4 ndc = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 worldRel = u_InvProjView * ndc;
                if (abs(worldRel.w) < 1e-5) {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                    return;
                }
                worldRel.xyz /= worldRel.w;
                float camDist = length(worldRel.xyz);
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                // Never tint front or back faces of transparent glass blocks with their own emitted light!
                if (fetchColoredGlass(ivec3(floor(worldPos + viewDir * 0.05))).a > 0.25 ||
                    fetchColoredGlass(ivec3(floor(worldPos - viewDir * 0.05))).a > 0.25 ||
                    fetchColoredGlass(ivec3(floor(worldPos + viewDir * 0.16))).a > 0.25 ||
                    fetchColoredGlass(ivec3(floor(worldPos - viewDir * 0.16))).a > 0.25) {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                    return;
                }

                vec3 dir;
                if (u_PerAreaSun == 1) {
                    vec2 areaOriginXZ = floor(worldPos.xz / 512.0) * 512.0 + 256.0;
                    vec3 areaSunPos = vec3(areaOriginXZ.x, 64.0, areaOriginXZ.y) + normalize(u_SunDir) * 600.0;
                    dir = normalize(areaSunPos - worldPos);
                } else {
                    dir = normalize(u_SunDir);
                }

                // Strictly view-independent ray origin along sun direction + open-air guard against depth quantization
                vec3 rPos = worldPos + vec3(0.0, 0.04, 0.0) + dir * 0.05;
                for (int n = 0; n < 4; n++) {
                    if (!isVoxelOccupied(ivec3(floor(rPos)))) break;
                    rPos += dir * 0.25;
                }
                ivec3 cell = ivec3(floor(rPos));
                ivec3 origCell = cell;
                ivec3 stepDir = ivec3(greaterThanEqual(dir, vec3(0.0))) * 2 - 1;
                vec3 safeDir = mix(dir, vec3(stepDir) * 1e-5, lessThan(abs(dir), vec3(1e-5)));
                vec3 invDir = 1.0 / safeDir;
                vec3 tMax = (vec3(cell + max(stepDir, ivec3(0))) - rPos) * invDir;
                vec3 tDelta = abs(invDir);

                ivec3 cMax = u_ColoredMin + ivec3(64, 32, 64);
                vec3 colorSum = vec3(0.0);
                float colorCount = 0.0;
                vec3 lastCol = vec3(-1.0);
                float tCur = 0.0;

                for (int s = 0; s < 56; s++) {
                    if (any(lessThan(cell, u_ColoredMin)) || any(greaterThanEqual(cell, cMax))) {
                        if (s > 0) break;
                    } else {
                        // Because safeOrigin is guaranteed in open air (origCell), ANY occupied voxel along the ray
                        // (including the block's own body when viewed from its back side!) immediately blocks the light!
                        if (cell != origCell && isVoxelOccupied(cell)) {
                            colorCount = 0.0;
                            break;
                        }
                        vec4 cg = fetchColoredGlass(cell);
                        if (cg.a > 0.75) {
                            if (colorCount < 0.5 || length(cg.rgb - lastCol) > 0.12) {
                                colorSum += cg.rgb;
                                colorCount += 1.0;
                                lastCol = cg.rgb;
                            }
                        }
                    }
                    if (tMax.x < tMax.y && tMax.x < tMax.z) {
                        tCur = tMax.x;
                        cell.x += stepDir.x;
                        tMax.x += tDelta.x;
                    } else if (tMax.y < tMax.z) {
                        tCur = tMax.y;
                        cell.y += stepDir.y;
                        tMax.y += tDelta.y;
                    } else {
                        tCur = tMax.z;
                        cell.z += stepDir.z;
                        tMax.z += tDelta.z;
                    }
                }

                if (colorCount > 0.5) {
                    vec3 avgCol = colorSum / colorCount;
                    // 30% softer, more natural stained-glass tint intensity
                    vec3 finalTint = mix(vec3(1.0), avgCol * 1.10, 0.54) * 0.88;
                    outColoredSun = vec4(clamp(finalTint, 0.0, 1.0), 1.0);
                } else {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                }
            }
            """;

    // v1.1: Very faint voxel-bounced sky + textured forest/block reflections on still (non-moving) water
    private static final String WATER_REFLECT_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outRefl;

            uniform highp sampler2D u_SceneDepth;
            uniform highp sampler2D u_VoxelTree;
            uniform highp sampler2D u_WaterGrid;
            uniform ivec3 u_WaterMin;
            uniform int u_WaterGridSize;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform vec3 u_SunDir;
            uniform float u_DayFactor;
            uniform vec3 u_SkyFogColor;
            uniform vec3 u_SkyZenithColor;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;
            uniform int u_EnableReflectedLighting;
            uniform int u_WaterReflectSteps;
            uniform int u_EnableFancyWater;
            uniform float u_TimeSec;
            uniform float u_InterlaceOffsetX;
            uniform vec3 u_DynamicLitTint;
            uniform vec3 u_DynamicShadowTint;

            uint fetchU32(int idx32) {
                vec4 t = texelFetch(u_VoxelTree, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            uvec2 fetchNode(int index) {
                int base = index << 1;
                return uvec2(fetchU32(base), fetchU32(base + 1));
            }

            bool testBit64(uvec2 mask, int bit) {
                if (bit < 32) return ((mask.x >> uint(bit)) & 1u) != 0u;
                return ((mask.y >> uint(bit - 32)) & 1u) != 0u;
            }

            int popcount32(uint v) {
                v = v - ((v >> 1u) & 0x55555555u);
                v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
                return int((((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u);
            }

            int popcountBelow(uvec2 mask, int bit) {
                if (bit == 0) return 0;
                if (bit < 32) {
                    uint m = (1u << uint(bit)) - 1u;
                    return popcount32(mask.x & m);
                }
                int low = popcount32(mask.x);
                int hiBit = bit - 32;
                uint m = (hiBit == 32) ? 0xFFFFFFFFu : ((1u << uint(hiBit)) - 1u);
                return low + popcount32(mask.y & m);
            }

            bool isVoxelOccupied(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchU32(dirIdx << 1);
                if (leafBase == 0xFFFFFFFFu) return false;
                ivec3 local = rel & 15;
                ivec3 c = local >> 2;
                int cBit = (c.y << 4) | (c.z << 2) | c.x;
                uvec2 coarse = fetchNode(int(leafBase));
                if (!testBit64(coarse, cBit)) return false;
                int leafSlot = int(leafBase) + 1 + popcountBelow(coarse, cBit);
                uvec2 leaf = fetchNode(leafSlot);
                ivec3 l = local & 3;
                int lBit = (l.y << 4) | (l.z << 2) | l.x;
                return testBit64(leaf, lBit);
            }

            vec4 fetchWaterGrid(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_WaterMin;
                int sz = u_WaterGridSize;
                if (rel.x < 0 || rel.x >= sz || rel.y < 0 || rel.y >= 48 || rel.z < 0 || rel.z >= sz) {
                    return vec4(0.0);
                }
                int idx = (rel.y * sz + rel.z) * sz + rel.x;
                return texelFetch(u_WaterGrid, ivec2(idx & 2047, idx >> 11), 0);
            }

            bool isStillWaterCell(ivec3 blk) {
                float a = fetchWaterGrid(blk).a;
                return (a > 0.30 && a < 0.70);
            }

            // Clean, Mali-safe block-local subtle texel variation (uses fract(p) so large world coords NEVER cause weird static!)
            float blockTexelShade(vec3 p, float dist) {
                vec3 q = floor(fract(p) * 4.0);
                float h = fract(dot(q, vec3(0.3183099, 0.3678794, 0.2718281)));
                float grain = 0.94 + h * 0.12;
                return mix(1.0, grain, smoothstep(22.0, 3.0, dist));
            }

            void main() {
                vec2 sUv = clamp(vUv + vec2(u_InterlaceOffsetX, 0.0), vec2(0.001), vec2(0.999));
                float depth = texture(u_SceneDepth, sUv).r;
                if (depth >= 0.9999 || depth < 0.08) {
                    outRefl = vec4(0.0);
                    return;
                }
                vec4 ndc = vec4(sUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 worldRel = u_InvProjView * ndc;
                if (abs(worldRel.w) < 1e-5) {
                    outRefl = vec4(0.0);
                    return;
                }
                worldRel.xyz /= worldRel.w;
                float camDist = length(worldRel.xyz);
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                if (viewDir.y >= -0.008) {
                    outRefl = vec4(0.0);
                    return;
                }

                // Robust still-water detection across near & far distances (handles shallow grazing angles & depth quantization)
                float stepEps = clamp(0.05 + camDist * 0.005, 0.05, 0.45);
                ivec3 blkA = ivec3(floor(worldPos + viewDir * stepEps));
                ivec3 blkB = ivec3(floor(worldPos - viewDir * stepEps));
                ivec3 waterBlk = blkA;
                bool onStillWater = isStillWaterCell(blkA);
                if (!onStillWater && isStillWaterCell(blkB)) {
                    onStillWater = true;
                    waterBlk = blkB;
                }
                if (!onStillWater) {
                    ivec3 baseBlk = ivec3(floor(worldPos));
                    for (int dy = -2; dy <= 12; dy++) {
                        if (dy == 0) continue;
                        ivec3 cand = baseBlk + ivec3(0, dy, 0);
                        if (isStillWaterCell(cand)) {
                            onStillWater = true;
                            waterBlk = cand;
                            break;
                        }
                    }
                }
                if (!onStillWater) {
                    outRefl = vec4(0.0);
                    return;
                }

                // Climb to the true top water surface block
                for (int up = 0; up < 12; up++) {
                    if (isStillWaterCell(waterBlk + ivec3(0, 1, 0))) {
                        waterBlk.y += 1;
                    } else {
                        break;
                    }
                }

                // Exact water-plane intersection (y = waterBlk.y + 0.88) so reflections NEVER break or detach at distance
                float surfY = float(waterBlk.y) + 0.88;
                vec3 surfPos = worldPos;
                float surfDist = camDist;
                if (u_CameraPos.y > surfY + 0.02) {
                    float tPlane = (surfY - u_CameraPos.y) / viewDir.y;
                    if (tPlane > 0.05 && tPlane <= camDist + 6.0) {
                        vec3 planeHit = u_CameraPos + viewDir * tPlane;
                        ivec3 pBlk = ivec3(floor(planeHit.x), waterBlk.y, floor(planeHit.z));
                        if (isStillWaterCell(pBlk)
                                || isStillWaterCell(pBlk + ivec3(1, 0, 0))
                                || isStillWaterCell(pBlk + ivec3(-1, 0, 0))
                                || isStillWaterCell(pBlk + ivec3(0, 0, 1))
                                || isStillWaterCell(pBlk + ivec3(0, 0, -1))) {
                            surfPos = planeHit;
                            surfDist = tPlane;
                        }
                    }
                }

                // Clean configurable N x N chunk square coverage in front of the player with soft 4-block outer border
                float halfGrid = float(u_WaterGridSize) * 0.5;
                vec2 gridCenter = vec2(u_WaterMin.xz) + vec2(halfGrid);
                vec2 edgeDist = vec2(halfGrid - 0.5) - abs(surfPos.xz - gridCenter);
                float gridFade = clamp(min(edgeDist.x, edgeDist.y) / 4.0, 0.0, 1.0);
                if (gridFade <= 0.005) {
                    outRefl = vec4(0.0);
                    return;
                }

                // Bounce camera ray off water plane (wavey when Fancy Water is ON, damped at grazing angles so it NEVER flickers!)
                vec3 wNormal = vec3(0.0, 1.0, 0.0);
                float waveCrest = 0.0;
                if (u_EnableFancyWater == 1) {
                    float grazingDamp = clamp((-viewDir.y - 0.04) * 3.5, 0.0, 1.0);
                    float nearFade = smoothstep(52.0, 4.0, surfDist) * grazingDamp;
                    float w1 = sin(surfPos.x * 1.15 + u_TimeSec * 1.75) * cos(surfPos.z * 0.95 - u_TimeSec * 1.35);
                    float w2 = sin((surfPos.x * 0.72 - surfPos.z * 0.88) + u_TimeSec * 1.25);
                    float w3 = cos((surfPos.x * 1.85 + surfPos.z * 1.55) - u_TimeSec * 2.15);
                    float wx = (w1 * 0.036 + w2 * 0.022 + w3 * 0.012) * nearFade;
                    float wz = (w1 * 0.032 - w2 * 0.024 + w3 * 0.012) * nearFade;
                    wNormal = normalize(vec3(wx, 1.0, wz));
                    waveCrest = clamp((w1 * 0.5 + w3 * 0.5) * 0.5 + 0.5, 0.0, 1.0) * nearFade;
                }
                vec3 reflDir = normalize(reflect(viewDir, wNormal));
                if (reflDir.y < 0.015) {
                    reflDir = normalize(vec3(reflDir.x, 0.015, reflDir.z));
                }
                // Start bounced ray directly on the water surface so banks, shorelines, and trees connect cleanly!
                vec3 rPos = vec3(surfPos.x, surfY + 0.03, surfPos.z);

                // Reflected sky gradient + soft sun shimmer + wave crest glint
                float skyT = pow(clamp(reflDir.y, 0.0, 1.0), 0.55);
                vec3 reflCol = mix(u_SkyFogColor, u_SkyZenithColor, skyT);
                float sunDot = max(dot(reflDir, normalize(u_SunDir)), 0.0);
                float sunSpec = pow(sunDot, 26.0) * u_DayFactor;
                reflCol += vec3(1.0, 0.94, 0.78) * (sunSpec * 0.48);
                if (u_EnableFancyWater == 1) {
                    float glint = pow(sunDot, 72.0) * u_DayFactor * smoothstep(54.0, 4.0, surfDist);
                    reflCol += vec3(1.0, 0.97, 0.88) * (glint * (0.65 + 0.45 * waveCrest));
                }

                // March bounced ray through 64-tree voxelized chunks to reflect forests, hills & structures
                ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);
                ivec3 cell = ivec3(floor(rPos));
                ivec3 stepDir = ivec3(greaterThanEqual(reflDir, vec3(0.0))) * 2 - 1;
                vec3 safeDir = mix(reflDir, vec3(stepDir) * 1e-5, lessThan(abs(reflDir), vec3(1e-5)));
                vec3 invDir = 1.0 / safeDir;
                vec3 tMax = (vec3(cell + max(stepDir, ivec3(0))) - rPos) * invDir;
                vec3 tDelta = abs(invDir);

                float tCur = 0.0;
                int hitAxis = 1;
                float maxReflDist = max(20.0, float(u_WaterReflectSteps) * 0.92);
                for (int s = 0; s < 96; s++) {
                    if (s >= u_WaterReflectSteps) break;
                    if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMaxBlock))) break;
                    if (s > 0 && isVoxelOccupied(cell)) {
                        vec4 bInfo = fetchWaterGrid(cell);
                        vec3 baseCol = (bInfo.a > 0.68) ? bInfo.rgb : mix(u_SkyFogColor, vec3(0.32, 0.40, 0.34), 0.55);
                        vec3 hitPos = rPos + reflDir * tCur;
                        float texGrain = blockTexelShade(hitPos, tCur);
                        float faceShade = (hitAxis == 1) ? 1.0 : ((hitAxis == 0) ? 0.84 : 0.74);
                        float dayBright = mix(0.28, 1.0, u_DayFactor);
                        vec3 reflLightMult = vec3(1.0);
                        if (u_EnableReflectedLighting == 1) {
                            vec3 sDir = normalize(u_SunDir);
                            vec3 nOff = vec3(
                                    (hitAxis == 0) ? -float(stepDir.x) : 0.0,
                                    (hitAxis == 1) ? -float(stepDir.y) : 0.0,
                                    (hitAxis == 2) ? -float(stepDir.z) : 0.0
                            );
                            float ndl = dot(nOff, sDir);
                            float reflLit = 0.0;
                            if (ndl > 0.02 && u_DayFactor > 0.02) {
                                reflLit = 1.0;
                                vec3 sPos = hitPos + nOff * 0.14;
                                ivec3 sCell = ivec3(floor(sPos));
                                ivec3 sStep = ivec3(greaterThanEqual(sDir, vec3(0.0))) * 2 - 1;
                                vec3 sSafe = mix(sDir, vec3(sStep) * 1e-5, lessThan(abs(sDir), vec3(1e-5)));
                                vec3 sInv = 1.0 / sSafe;
                                vec3 sTMax = (vec3(sCell + max(sStep, ivec3(0))) - sPos) * sInv;
                                vec3 sTDelta = abs(sInv);
                                for (int k = 0; k < 36; k++) {
                                    if (any(lessThan(sCell, u_GridMinBlock)) || any(greaterThanEqual(sCell, gridMaxBlock))) break;
                                    if (sCell != cell && isVoxelOccupied(sCell)) {
                                        reflLit = 0.0;
                                        break;
                                    }
                                    if (sTMax.x < sTMax.y && sTMax.x < sTMax.z) {
                                        sCell.x += sStep.x;
                                        sTMax.x += sTDelta.x;
                                    } else if (sTMax.y < sTMax.z) {
                                        sCell.y += sStep.y;
                                        sTMax.y += sTDelta.y;
                                    } else {
                                        sCell.z += sStep.z;
                                        sTMax.z += sTDelta.z;
                                    }
                                }
                            }
                            vec3 litCol = u_DynamicLitTint * (1.06 + 0.28 * max(ndl, 0.0));
                            vec3 shdCol = u_DynamicShadowTint * 0.30;
                            reflLightMult = mix(shdCol, litCol, reflLit * u_DayFactor);
                        }
                        vec3 blockRefl = baseCol * reflLightMult * (texGrain * faceShade * dayBright);
                        float distFade = clamp(tCur / maxReflDist, 0.0, 1.0);
                        reflCol = mix(blockRefl, reflCol, distFade * 0.48);
                        break;
                    }
                    if (tMax.x < tMax.y && tMax.x < tMax.z) {
                        tCur = tMax.x;
                        cell.x += stepDir.x;
                        tMax.x += tDelta.x;
                        hitAxis = 0;
                    } else if (tMax.y < tMax.z) {
                        tCur = tMax.y;
                        cell.y += stepDir.y;
                        tMax.y += tDelta.y;
                        hitAxis = 1;
                    } else {
                        tCur = tMax.z;
                        cell.z += stepDir.z;
                        tMax.z += tDelta.z;
                        hitAxis = 2;
                    }
                }

                // v1.2.2: 30% less transparent Fresnel reflection with smooth edge fade (zero hard strips!)
                float ndotv = clamp(-viewDir.y, 0.0, 1.0);
                if (u_EnableFancyWater == 1) {
                    // Subtle rich teal depth tint when looking steeply down into water, fading to pure sky/forest reflection at grazing angles
                    vec3 waterTint = mix(vec3(0.06, 0.24, 0.34), vec3(0.10, 0.34, 0.44), u_DayFactor);
                    reflCol = mix(reflCol, mix(reflCol, waterTint, 0.24), ndotv * 0.65);
                }
                // v1.4: 65% lower reflection opacity (11% straight down -> 20% grazing angle)
                float fresnel = mix(0.11, 0.20, pow(1.0 - ndotv, 2.2)) * gridFade;
                outRefl = vec4(clamp(reflCol, 0.0, 1.0), fresnel);
            }
            """;

    // v1.3: Metallic / glossy light-source reflection pass (iron, gold, copper, diamond, quartz, etc.)
    // Triggers only when dayFactor > 0.05 OR nearby light sources exist; reflects colored specular light blobs based on player POV bounce.
    private static final String METAL_REFLECT_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outMetal;

            uniform highp sampler2D u_SceneDepth;
            uniform highp sampler2D u_VoxelTree;
            uniform highp sampler2D u_WaterGrid;
            uniform ivec3 u_WaterMin;
            uniform int u_WaterGridSize;
            uniform highp sampler2D u_DynLightListTex;
            uniform int u_DynLightCount;
            uniform mat4 u_InvProjView;
            uniform vec3 u_CameraPos;
            uniform vec3 u_SunDir;
            uniform float u_DayFactor;
            uniform vec3 u_DynamicLitTint;
            uniform ivec3 u_GridMinBlock;
            uniform int u_GridDiameter;
            uniform int u_SectionHeight;

            float unpackS16(float loNorm, float hiNorm, float rng) {
                float lo = floor(loNorm * 255.0 + 0.5);
                float hi = floor(hiNorm * 255.0 + 0.5);
                float iv = lo + hi * 256.0;
                return (iv / 65535.0) * (2.0 * rng) - rng;
            }

            float unpackU16(float loNorm, float hiNorm, float maxV) {
                float lo = floor(loNorm * 255.0 + 0.5);
                float hi = floor(hiNorm * 255.0 + 0.5);
                float iv = lo + hi * 256.0;
                return (iv / 65535.0) * maxV;
            }

            uint fetchU32(int idx32) {
                vec4 t = texelFetch(u_VoxelTree, ivec2(idx32 & 2047, idx32 >> 11), 0);
                uvec4 b = uvec4(t * 255.0 + 0.5);
                return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
            }

            uvec2 fetchNode(int index) {
                int base = index << 1;
                return uvec2(fetchU32(base), fetchU32(base + 1));
            }

            bool testBit64(uvec2 mask, int bit) {
                if (bit < 32) return ((mask.x >> uint(bit)) & 1u) != 0u;
                return ((mask.y >> uint(bit - 32)) & 1u) != 0u;
            }

            int popcount32(uint v) {
                v = v - ((v >> 1u) & 0x55555555u);
                v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
                return int((((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u);
            }

            int popcountBelow(uvec2 mask, int bit) {
                if (bit == 0) return 0;
                if (bit < 32) {
                    uint m = (1u << uint(bit)) - 1u;
                    return popcount32(mask.x & m);
                }
                int low = popcount32(mask.x);
                int hiBit = bit - 32;
                uint m = (hiBit == 32) ? 0xFFFFFFFFu : ((1u << uint(hiBit)) - 1u);
                return low + popcount32(mask.y & m);
            }

            bool isVoxelOccupied(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchU32(dirIdx << 1);
                if (leafBase == 0xFFFFFFFFu) return false;
                ivec3 local = rel & 15;
                ivec3 c = local >> 2;
                int cBit = (c.y << 4) | (c.z << 2) | c.x;
                uvec2 coarse = fetchNode(int(leafBase));
                if (!testBit64(coarse, cBit)) return false;
                int leafSlot = int(leafBase) + 1 + popcountBelow(coarse, cBit);
                uvec2 leaf = fetchNode(leafSlot);
                ivec3 l = local & 3;
                int lBit = (l.y << 4) | (l.z << 2) | l.x;
                return testBit64(leaf, lBit);
            }

            vec4 fetchGrid(ivec3 worldBlock) {
                ivec3 rel = worldBlock - u_WaterMin;
                int sz = u_WaterGridSize;
                if (rel.x < 0 || rel.x >= sz || rel.y < 0 || rel.y >= 48 || rel.z < 0 || rel.z >= sz) {
                    return vec4(0.0);
                }
                int idx = (rel.y * sz + rel.z) * sz + rel.x;
                return texelFetch(u_WaterGrid, ivec2(idx & 2047, idx >> 11), 0);
            }

            bool isMetalCell(vec4 g) {
                return (g.a > 0.65 && g.a < 0.85);
            }

            bool hasLineOfSight(vec3 startPos, vec3 dir, float maxDist, ivec3 ignoreCell) {
                ivec3 gridMax = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);
                ivec3 cell = ivec3(floor(startPos));
                ivec3 stepD = ivec3(greaterThanEqual(dir, vec3(0.0))) * 2 - 1;
                vec3 safeD = mix(dir, vec3(stepD) * 1e-5, lessThan(abs(dir), vec3(1e-5)));
                vec3 invD = 1.0 / safeD;
                vec3 tMax = (vec3(cell + max(stepD, ivec3(0))) - startPos) * invD;
                vec3 tDelta = abs(invD);
                float tCur = 0.0;
                for (int k = 0; k < 20; k++) {
                    if (tCur >= maxDist) break;
                    if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMax))) break;
                    if (cell != ignoreCell && isVoxelOccupied(cell)) return false;
                    if (tMax.x < tMax.y && tMax.x < tMax.z) {
                        tCur = tMax.x; cell.x += stepD.x; tMax.x += tDelta.x;
                    } else if (tMax.y < tMax.z) {
                        tCur = tMax.y; cell.y += stepD.y; tMax.y += tDelta.y;
                    } else {
                        tCur = tMax.z; cell.z += stepD.z; tMax.z += tDelta.z;
                    }
                }
                return true;
            }

            void main() {
                float depth = texture(u_SceneDepth, vUv).r;
                if (depth >= 0.9999 || depth < 0.08) {
                    outMetal = vec4(0.0);
                    return;
                }
                vec4 ndc = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                vec4 worldRel = u_InvProjView * ndc;
                if (abs(worldRel.w) < 1e-5) {
                    outMetal = vec4(0.0);
                    return;
                }
                worldRel.xyz /= worldRel.w;
                float camDist = length(worldRel.xyz);
                if (camDist > 46.0) {
                    outMetal = vec4(0.0);
                    return;
                }
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                ivec3 blkA = ivec3(floor(worldPos + viewDir * 0.04));
                ivec3 blkB = ivec3(floor(worldPos - viewDir * 0.04));
                vec4 gA = fetchGrid(blkA);
                vec4 gB = fetchGrid(blkB);
                ivec3 metalBlk = blkA;
                vec4 metalInfo = gA;
                if (!isMetalCell(gA)) {
                    if (isMetalCell(gB)) {
                        metalBlk = blkB;
                        metalInfo = gB;
                    } else {
                        outMetal = vec4(0.0);
                        return;
                    }
                }

                // Reconstruct crisp cardinal face normal from screen-space worldPos derivatives
                vec3 dpdx = dFdx(worldPos);
                vec3 dpdy = dFdy(worldPos);
                vec3 rawN = cross(dpdx, dpdy);
                float nLen = length(rawN);
                vec3 normal = vec3(0.0, 1.0, 0.0);
                if (nLen > 1e-5) {
                    vec3 cn = rawN / nLen;
                    if (dot(cn, -viewDir) < 0.0) cn = -cn;
                    vec3 an = abs(cn);
                    if (an.x >= an.y && an.x >= an.z) normal = vec3(sign(cn.x), 0.0, 0.0);
                    else if (an.y >= an.x && an.y >= an.z) normal = vec3(0.0, sign(cn.y), 0.0);
                    else normal = vec3(0.0, 0.0, sign(cn.z));
                }

                vec3 reflDir = reflect(viewDir, normal);
                vec3 metalTint = mix(vec3(1.0), metalInfo.rgb, 0.42);
                vec3 accum = vec3(0.0);

                // Trigger 1: Daytime sun reflection blob when bounce aligns with player POV
                if (u_DayFactor > 0.05) {
                    vec3 sDir = normalize(u_SunDir);
                    if (dot(normal, sDir) > 0.02) {
                        float sunAlign = max(dot(reflDir, sDir), 0.0);
                        if (sunAlign > 0.65) {
                            if (hasLineOfSight(worldPos + normal * 0.10, sDir, 24.0, metalBlk)) {
                                float blob = pow(sunAlign, 20.0) * u_DayFactor;
                                accum += u_DynamicLitTint * metalTint * (blob * 0.72);
                            }
                        }
                    }
                }

                // Trigger 2: Nearby light sources in radius reflect as colored metallic blobs matching original color & intensity
                for (int i = 0; i < 24; i++) {
                    if (i >= u_DynLightCount) break;
                    int tx = i * 4;
                    vec4 t0 = texelFetch(u_DynLightListTex, ivec2(tx, 0), 0);
                    vec4 t1 = texelFetch(u_DynLightListTex, ivec2(tx + 1, 0), 0);
                    vec4 t2 = texelFetch(u_DynLightListTex, ivec2(tx + 2, 0), 0);
                    vec3 lRel = vec3(
                        unpackS16(t0.r, t0.g, 64.0),
                        unpackS16(t0.b, t0.a, 64.0),
                        unpackS16(t1.r, t1.g, 64.0)
                    );
                    float lRad = unpackU16(t1.b, t1.a, 32.0);
                    vec3 lPos = u_CameraPos + lRel;
                    vec3 toL = lPos - worldPos;
                    float dist = length(toL);
                    float maxR = lRad * 1.45;
                    if (dist < 0.08 || dist > maxR) continue;
                    vec3 lDir = toL / dist;
                    if (dot(normal, lDir) <= 0.02) continue;
                    float align = max(dot(reflDir, lDir), 0.0);
                    if (align <= 0.55) continue;
                    if (!hasLineOfSight(worldPos + normal * 0.08, lDir, max(0.0, dist - 0.55), metalBlk)) continue;
                    float att = clamp(1.0 - dist / maxR, 0.0, 1.0);
                    att = att * att;
                    float intensity = clamp(lRad / 14.0, 0.35, 1.35);
                    float blob = pow(align, 16.0) * att * intensity;
                    accum += t2.rgb * metalTint * (blob * 0.85);
                }

                float distFade = 1.0 - smoothstep(34.0, 46.0, camDist);
                outMetal = vec4(clamp(accum * distFade, 0.0, 1.0), 1.0);
            }
            """;

    private static final String ADAPT_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 outAdapt;

            uniform highp sampler2D u_ShadowMask;
            uniform sampler2D u_PrevAdapt;
            uniform int u_FirstFrame;

            void main() {
                float litCount = 0.0;
                float groundCount = 0.0;
                for (int y = 0; y < 6; y++) {
                    float fy = 0.08 + float(y) * (0.84 / 5.0);
                    for (int x = 0; x < 6; x++) {
                        float fx = 0.08 + float(x) * (0.84 / 5.0);
                        vec4 m = texture(u_ShadowMask, vec2(fx, fy));
                        if (m.g > 0.5) {
                            groundCount += 1.0;
                            if (m.r > 0.5) {
                                litCount += 1.0;
                            }
                        }
                    }
                }
                float litRatio = (groundCount > 0.5) ? (litCount / groundCount) : 1.0;
                float target = smoothstep(0.005, 0.08, litRatio);
                float prev = (u_FirstFrame == 1) ? target : texture(u_PrevAdapt, vec2(0.5)).r;
                float adapted = mix(prev, target, 0.06);
                outAdapt = vec4(adapted, litRatio, 0.0, 1.0);
            }
            """;

    private static final String COMPOSITE_GRADE_FRAG = """
            #version 330 core
            precision highp float;
            precision highp int;
            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D u_SceneColor;
            uniform highp sampler2D u_ShadowMask;
            uniform float u_SkyAdapt;
            uniform sampler2D u_DynLightTex;
            uniform sampler2D u_ColoredSunTex;
            uniform sampler2D u_WaterReflectTex;
            uniform sampler2D u_WaterReflectPrevTex;
            uniform sampler2D u_MetalReflectTex;
            uniform vec2 u_ShadowTexelSize;
            uniform vec2 u_ScreenTexelSize;
            uniform float u_ReflectTexelX;
            uniform float u_FarPlane;
            uniform float u_ShadowGradBlocks;
            uniform float u_ShadowGradPixels;
            uniform int u_CompFlags;

            // Global const arrays (prevent Valhall/Mali thread-local stack spilling!)
            const vec2 BILAT_OFFS[4] = vec2[4](
                vec2(-0.5, -0.5), vec2(0.5, -0.5), vec2(-0.5, 0.5), vec2(0.5, 0.5)
            );
            const vec2 VOGEL_DISK[8] = vec2[8](
                vec2( 0.2500,  0.0000), vec2(-0.3227,  0.2966),
                vec2( 0.0493, -0.5568), vec2( 0.4494,  0.4847),
                vec2(-0.7429, -0.0970), vec2( 0.6257, -0.5629),
                vec2(-0.1195,  0.8966), vec2(-0.5881, -0.7681)
            );
            const vec2 BLOOM_OFFS[4] = vec2[4](
                vec2( 2.2,  2.2), vec2(-2.2,  2.2), vec2( 2.2, -2.2), vec2(-2.2, -2.2)
            );

            // Dynamic biome + weather + time-of-day atmosphere
            uniform float u_ShadowStrength;
            uniform float u_AmbientBrightness;
            uniform float u_DayFactor;
            uniform float u_RainLevel;
            uniform vec3 u_DynamicLitTint;
            uniform vec3 u_DynamicShadowTint;
            uniform vec3 u_DynamicHazeColor;
            uniform vec2 u_SunScreenPos;
            uniform float u_SunVisible;

            // Bitfield flags packed into u_CompFlags:
            // 0:DynLights 1:ColoredSun 2:WaterRefl 3:MetalRefl 4:Interlaced 5:ShadowGrad 6:SmallShadows
            // 7:LightPriority 8:GodRays 9:ContactAO 10:Bloom 11:AtmoHaze 12:WetSheen 13:SubtleDof 14:Vignette 15:ACES 16:Debug
            bool hasFlag(int bit) { return ((u_CompFlags >> bit) & 1) != 0; }

            uniform float u_Exposure;
            uniform float u_Contrast;
            uniform float u_Saturation;
            uniform float u_Vibrance;
            uniform float u_SunlitBrightness;
            uniform float u_ColorWarmth;

            vec3 acesFilmic(vec3 x) {
                return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
            }

            void main() {
                vec4 scene = texture(u_SceneColor, vUv);
                vec4 centerMask = texture(u_ShadowMask, vUv);
                vec3 color = scene.rgb;

                // Optional subtle distant horizon DOF softening (uses full-res screen texel size, never scales blurry!)
                if (hasFlag(13) && centerMask.g > 0.85 && centerMask.b > 0.96) {
                    float dofAmt = smoothstep(0.96, 0.996, centerMask.b) * 0.40;
                    vec2 dStep = u_ScreenTexelSize * 1.5;
                    vec3 blurCol = (
                        texture(u_SceneColor, clamp(vUv + vec2( dStep.x,  dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2(-dStep.x,  dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2( dStep.x, -dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2(-dStep.x, -dStep.y), vec2(0.001), vec2(0.999))).rgb
                    ) * 0.25;
                    color = mix(color, blurCol, dofAmt);
                }

                if (centerMask.g > 0.5) {
                    float effStrength = clamp(u_ShadowStrength * u_SkyAdapt * (1.0 - u_RainLevel * 0.60), 0.0, 0.85);

                    float sumW = 0.0;
                    float sumS = 0.0;
                    float depthDiffSum = 0.0;
                    vec4 bilatW = vec4(0.0);
                    for (int i = 0; i < 4; i++) {
                        vec2 suv = clamp(vUv + BILAT_OFFS[i] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                        vec4 m = texture(u_ShadowMask, suv);
                        float dd = centerMask.b - m.b;
                        if (dd > 0.0025 && dd < 0.018 && m.g > 0.85) depthDiffSum += (dd - 0.0025);
                        float w = m.g / (1.0 + dd * dd * 24000.0);
                        bilatW[i] = w;
                        sumS += m.r * w;
                        sumW += w;
                    }
                    float shadow = (sumW > 0.0001) ? (sumS / sumW) : centerMask.r;

                    // v1.4: Single-pass 8-tap IGN-Rotated Vogel Disk (replaces 32-tap gradient + 25-tap small-shadow = 7x fewer taps!)
                    bool wantGrad = hasFlag(5) && u_DayFactor > 0.05 && u_ShadowGradPixels >= 1.0;
                    bool wantSmall = hasFlag(6) && u_DayFactor > 0.05;
                    if (wantGrad || wantSmall) {
                        float zNdc = centerMask.b * 2.0 - 1.0;
                        float linDist = (2.0 * 0.05 * u_FarPlane) / max(u_FarPlane + 0.05 - zNdc * (u_FarPlane - 0.05), 1e-4);
                        float rangeFade = wantGrad ? (1.0 - smoothstep(u_ShadowGradBlocks * 0.65, u_ShadowGradBlocks, linDist)) : 0.0;
                        if (rangeFade > 0.01 || (wantSmall && shadow < 0.55)) {
                            float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
                            float phi = ign * 6.2831853;
                            float cPhi = cos(phi), sPhi = sin(phi);
                            mat2 rot = mat2(cPhi, -sPhi, sPhi, cPhi);
                            vec2 radUv = max(u_ScreenTexelSize * u_ShadowGradPixels, u_ShadowTexelSize * 2.0);
                            float vSumS = shadow * 1.25;
                            float vSumW = 1.25;
                            float shdFrac = (shadow < 0.5) ? 1.0 : 0.0;
                            float validN = 1.0;
                            for (int k = 0; k < 8; k++) {
                                vec2 guv = clamp(vUv + (rot * VOGEL_DISK[k]) * radUv, vec2(0.001), vec2(0.999));
                                vec4 gm = texture(u_ShadowMask, guv);
                                float dd = centerMask.b - gm.b;
                                float dw = gm.g / (1.0 + dd * dd * 28000.0);
                                vSumS += gm.r * dw;
                                vSumW += dw;
                                if (gm.g > 0.5) {
                                    validN += 1.0;
                                    if (gm.r < 0.5) shdFrac += 1.0;
                                }
                            }
                            if (rangeFade > 0.01 && vSumW > 0.001) {
                                shadow = mix(shadow, vSumS / vSumW, rangeFade * 0.85);
                            }
                            if (wantSmall && shadow < 0.55) {
                                float density = shdFrac / max(validN, 1.0);
                                effStrength *= mix(0.50, 1.0, smoothstep(0.42, 0.72, density));
                            }
                        }
                    }

                    // Non-stackable contact AO in solid block corners/crevices (never on thin foliage/grass!)
                    float litMask = mix(1.0, shadow, u_DayFactor);
                    if (hasFlag(9) && centerMask.g > 0.85) {
                        litMask = min(litMask, 1.0 - clamp(depthDiffSum * 16.0, 0.0, 0.24));
                    }

                    vec3 shaded = color * u_DynamicShadowTint * (1.0 - effStrength);
                    float sunBoost = mix(1.0, u_SunlitBrightness, u_DayFactor * (1.0 - u_RainLevel * 0.7));
                    vec3 lit = color * u_DynamicLitTint * sunBoost;

                    // Deterministic Light Priority (Anti Z-Fight): Shadow > Colored Glass > Sun (Dynamic Lights still mix!)
                    bool prioOn = hasFlag(7);
                    bool allowColored = (!prioOn) || (litMask >= 0.35);
                    if (allowColored && hasFlag(1) && u_DayFactor > 0.05 && texture(u_ColoredSunTex, vUv).a > 0.01) {
                        vec3 csAcc = vec3(0.0);
                        float csA = 0.0;
                        for (int ci = 0; ci < 4; ci++) {
                            vec2 cuv = clamp(vUv + BILAT_OFFS[ci] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                            vec4 cTap = texture(u_ColoredSunTex, cuv);
                            float cw = bilatW[ci];
                            csAcc += cTap.rgb * (cTap.a * cw);
                            csA += cTap.a * cw;
                        }
                        if (sumW > 0.0001 && csA > 0.001) {
                            float cBlend = clamp(csA / sumW, 0.0, 1.0);
                            if (prioOn) cBlend = smoothstep(0.12, 0.28, cBlend);
                            lit = mix(lit, lit * (csAcc / csA), cBlend);
                        }
                    }
                    color = mix(shaded, lit, litMask);

                    // Fast 4-tap sunlit golden bloom (50% fewer texture reads!)
                    if (hasFlag(10) && u_DayFactor > 0.05) {
                        vec3 bAcc = vec3(0.0);
                        for (int bi = 0; bi < 4; bi++) {
                            vec2 buv = clamp(vUv + BLOOM_OFFS[bi] * u_ScreenTexelSize, vec2(0.001), vec2(0.999));
                            vec4 bm = texture(u_ShadowMask, buv);
                            float tapLit = (bm.g > 0.5) ? smoothstep(0.35, 0.85, bm.r) : 0.25;
                            vec3 sc = texture(u_SceneColor, buv).rgb;
                            float hi = smoothstep(0.42, 0.92, dot(sc, vec3(0.2126, 0.7152, 0.0722)));
                            bAcc += sc * (hi * tapLit);
                        }
                        float litBloomGate = mix(0.25, 1.0, litMask) * u_DayFactor * (1.0 - u_RainLevel * 0.65);
                        color += (bAcc * 0.25) * u_DynamicLitTint * (0.24 * litBloomGate);
                    }

                    // Raytraced Dynamic Light (always mixes additively!)
                    if (hasFlag(0)) {
                        vec3 dynLight = min(texture(u_DynLightTex, vUv).rgb * 1.15, vec3(1.15));
                        float sunInViewDim = mix(1.0, 0.16, u_DayFactor * u_SkyAdapt);
                        float pixelSunDim = mix(1.0, 0.35, litMask * u_DayFactor);
                        color += (color * 0.42 + vec3(0.035)) * dynLight * (sunInViewDim * pixelSunDim);
                    }

                    // Rain wetness sheen
                    if (hasFlag(12) && u_RainLevel > 0.05) {
                        float sheen = centerMask.a * u_RainLevel * 0.16 * (1.0 - smoothstep(0.85, 0.99, centerMask.b));
                        color = mix(color, u_DynamicHazeColor * 1.15, sheen);
                    }
                }

                // v1.4: Interlaced (half-frame ping-pong woven) OR full-frame water reflections (65% lower opacity, ignores fog!)
                if (hasFlag(2)) {
                    vec4 wCurr = texture(u_WaterReflectTex, vUv);
                    vec4 wRefl = wCurr;
                    if (hasFlag(4)) {
                        vec4 wPrev = texture(u_WaterReflectPrevTex, vUv);
                        vec4 wL = texture(u_WaterReflectTex, clamp(vUv - vec2(u_ReflectTexelX, 0.0), vec2(0.001), vec2(0.999)));
                        vec4 wR = texture(u_WaterReflectTex, clamp(vUv + vec2(u_ReflectTexelX, 0.0), vec2(0.001), vec2(0.999)));
                        vec4 nMin = min(wCurr, min(wL, wR));
                        vec4 nMax = max(wCurr, max(wL, wR));
                        wRefl = mix(wCurr, clamp(wPrev, nMin, nMax), 0.50);
                    }
                    if (wRefl.a > 0.005) {
                        color = mix(color, wRefl.rgb, clamp(wRefl.a, 0.0, 0.22));
                    }
                }
                if (hasFlag(3)) {
                    color += texture(u_MetalReflectTex, vUv).rgb;
                }

                // Fancy: Volumetric screen-space sun shafts (God Rays)
                if (hasFlag(8) && u_SunVisible > 0.01 && u_RainLevel < 0.85) {
                    vec2 delta = (vUv - u_SunScreenPos) * (1.0 / 6.0);
                    vec2 rayUv = vUv;
                    float shaft = 0.0;
                    float decay = 1.0;
                    for (int i = 0; i < 6; i++) {
                        rayUv -= delta;
                        if (rayUv.x < 0.0 || rayUv.x > 1.0 || rayUv.y < 0.0 || rayUv.y > 1.0) break;
                        vec4 sm = texture(u_ShadowMask, rayUv);
                        // Sky pixels (g < 0.5) emit strong sun shafts; sunlit air emits mild scatter
                        float sampleEmit = (sm.g < 0.5) ? 1.0 : (sm.r * 0.12);
                        shaft += sampleEmit * decay;
                        decay *= 0.82;
                    }
                    float distToSun = length(vUv - u_SunScreenPos);
                    float radial = exp(-distToSun * 2.4) * u_SunVisible * (1.0 - u_RainLevel);
                    color += u_DynamicLitTint * (shaft * 0.045 * radial);
                }

                // Subtle specular sky-glare bloom on ultra-bright sky/sun/torch pixels
                if (hasFlag(10) && centerMask.g <= 0.5) {
                    vec2 bStep = u_ScreenTexelSize * 2.0;
                    vec3 bAcc = max(texture(u_SceneColor, clamp(vUv + bStep, vec2(0.001), vec2(0.999))).rgb - vec3(0.86), vec3(0.0))
                              + max(texture(u_SceneColor, clamp(vUv - bStep, vec2(0.001), vec2(0.999))).rgb - vec3(0.86), vec3(0.0));
                    color += bAcc * 0.12;
                }

                // Subtle far-only atmospheric haze (never washes out near/mid terrain!)
                if (hasFlag(11) && centerMask.g > 0.5) {
                    float distFactor = smoothstep(0.985, 0.996, centerMask.b);
                    float hazeAmt = (0.14 + u_RainLevel * 0.16) * distFactor;
                    color = mix(color, u_DynamicHazeColor, hazeAmt);
                }

                color *= u_AmbientBrightness * u_Exposure;
                color = mix(color, max((color - 0.5) * u_Contrast + 0.5, vec3(0.0)), 0.65);

                if (hasFlag(15)) {
                    color = mix(color, acesFilmic(color * 1.08), 0.34);
                }
                // Subtle painterly split-tone: crisp warm golden highlights & cool luminous shadows
                float splitLuma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                vec3 splitTint = mix(vec3(0.97, 0.99, 1.03), vec3(1.03, 1.01, 0.96), smoothstep(0.25, 0.75, splitLuma));
                color *= splitTint;
                // Feel Color Temperature shift (-0.40 cool/horror -> +0.40 warm/golden)
                vec3 tempShift = vec3(1.0 + u_ColorWarmth * 0.35, 1.0 + u_ColorWarmth * 0.06, 1.0 - u_ColorWarmth * 0.38);
                color *= clamp(tempShift, vec3(0.65), vec3(1.35));

                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(color.r, max(color.g, color.b));
                float minC = min(color.r, min(color.g, color.b));
                float satAmount = clamp(mix(1.0, u_Saturation, 0.85) + u_Vibrance * 0.55 * (1.0 - (maxC - minC)), 0.90, 1.45);
                color = mix(vec3(luma), color, satAmount);

                if (hasFlag(14)) {
                    vec2 vc = vUv - vec2(0.5);
                    float vig = 1.0 - dot(vc, vc) * 0.55;
                    color *= clamp(vig, 0.72, 1.0);
                }

                // Debug Voxelization / Locked Frustum visual overlay
                if (hasFlag(16) && centerMask.g > 0.5 && centerMask.a > 0.05) {
                    vec3 voxCol = (centerMask.a > 0.90) ? vec3(0.15, 1.0, 0.85)
                                : (centerMask.a > 0.75) ? vec3(0.10, 0.90, 1.0)
                                : (centerMask.a > 0.55) ? vec3(1.0, 0.35, 0.85)
                                : vec3(0.10, 0.75, 0.45);
                    color = mix(color, voxCol, (centerMask.a > 0.80) ? 0.72 : 0.32);
                }

                fragColor = vec4(clamp(color, 0.0, 1.0), scene.a);
            }
            """;


    private static final String DEBUG_LINE_VERT = """
            #version 330 core
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aColor;
            uniform mat4 u_ProjView;
            out vec3 vColor;
            void main() {
                vColor = aColor;
                gl_Position = u_ProjView * vec4(aPos, 1.0);
            }
            """;

    private static final String DEBUG_LINE_FRAG = """
            #version 330 core
            in vec3 vColor;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(vColor, 1.0);
            }
            """;

    private int emptyVao = 0;
    private int lineVao = 0;
    private int lineVbo = 0;
    private int lineProgram = 0;
    private int quadVbo = 0;
    private int rayProgram = 0;
    private int dynLightProgram = 0;
    private int coloredSunProgram = 0;
    private int waterReflectProgram = 0;
    private int metalReflectProgram = 0;
    private int adaptProgram = 0;
    private int compositeProgram = 0;

    private int shadowFbo = 0;
    private int shadowTex = 0;
    private int dynLightFbo = 0;
    private int dynLightTex = 0;
    private int coloredSunFbo = 0;
    private int coloredSunTex = 0;
    private final int[] waterReflectFbo = new int[2];
    private final int[] waterReflectTex = new int[2];
    private int waterReflectIndex = 0;
    private boolean cachedWaterInterlaced = false;
    private int metalReflectFbo = 0;
    private int metalReflectTex = 0;
    private int sceneCopyFbo = 0;
    private int sceneCopyTex = 0;

    private final int[] adaptFbo = new int[2];
    private final int[] adaptTex = new int[2];
    private int adaptIndex = 0;
    private boolean adaptInitialized = false;

    private int cachedWidth = -1;
    private int cachedHeight = -1;
    private int cachedShadowW = -1;
    private int cachedShadowH = -1;
    private int cachedWaterW = -1;
    private int cachedWaterH = -1;

    public void ensureInitialized(int width, int height, int downscale, int waterReflW, boolean interlacedRefl) {
        if (emptyVao == 0) {
            emptyVao = GL30.glGenVertexArrays();
            quadVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(emptyVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, quadVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, new float[]{
                    -1.0f, -1.0f,
                     3.0f, -1.0f,
                    -1.0f,  3.0f
            }, GL15.GL_STATIC_DRAW);
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, 0L);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GL30.glBindVertexArray(0);
        }
        if (waterReflectProgram == 0) {
            waterReflectProgram = linkProgram(FULLSCREEN_VERT, WATER_REFLECT_FRAG);
        }
        if (metalReflectProgram == 0) {
            metalReflectProgram = linkProgram(FULLSCREEN_VERT, METAL_REFLECT_FRAG);
        }
        if (coloredSunProgram == 0) {
            coloredSunProgram = linkProgram(FULLSCREEN_VERT, COLORED_SUN_FRAG);
        }
        if (dynLightProgram == 0) {
            dynLightProgram = linkProgram(FULLSCREEN_VERT, DYN_LIGHT_FRAG);
        }
        if (rayProgram == 0) {
            rayProgram = linkProgram(FULLSCREEN_VERT, RAY_SHADOW_FRAG);
        }
        if (adaptProgram == 0) {
            adaptProgram = linkProgram(FULLSCREEN_VERT, ADAPT_FRAG);
        }
        if (compositeProgram == 0) {
            compositeProgram = linkProgram(FULLSCREEN_VERT, COMPOSITE_GRADE_FRAG);
        }
        if (lineProgram == 0) {
            lineProgram = linkProgram(DEBUG_LINE_VERT, DEBUG_LINE_FRAG);
        }
        if (lineVao == 0) {
            lineVao = GL30.glGenVertexArrays();
            lineVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(lineVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, lineVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, 512L * 6L * 4L, GL15.GL_DYNAMIC_DRAW);
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 24, 0L);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 3, GL11.GL_FLOAT, false, 24, 12L);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GL30.glBindVertexArray(0);
        }

        int fullRw = Math.max(128, Math.min(640, waterReflW));
        int rw = interlacedRefl ? Math.max(64, fullRw / 2) : fullRw;
        int rh = Math.max(64, fullRw / 2);
        if (waterReflectFbo[0] == 0 || rw != cachedWaterW || rh != cachedWaterH || interlacedRefl != cachedWaterInterlaced) {
            for (int i = 0; i < 2; i++) {
                if (waterReflectFbo[i] != 0) GL30.glDeleteFramebuffers(waterReflectFbo[i]);
                if (waterReflectTex[i] != 0) GL11.glDeleteTextures(waterReflectTex[i]);
                waterReflectTex[i] = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterReflectTex[i]);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, rw, rh, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                waterReflectFbo[i] = GL30.glGenFramebuffers();
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, waterReflectFbo[i]);
                GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                        GL11.GL_TEXTURE_2D, waterReflectTex[i], 0);
            }
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            cachedWaterW = rw;
            cachedWaterH = rh;
            cachedWaterInterlaced = interlacedRefl;
        }

        if (metalReflectFbo == 0) {
            metalReflectTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, metalReflectTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, 384, 192, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            metalReflectFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, metalReflectFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, metalReflectTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        }

        if (adaptFbo[0] == 0) {
            for (int i = 0; i < 2; i++) {
                adaptTex[i] = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, adaptTex[i]);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, 1, 1, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);

                adaptFbo[i] = GL30.glGenFramebuffers();
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, adaptFbo[i]);
                GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                        GL11.GL_TEXTURE_2D, adaptTex[i], 0);
            }
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            adaptInitialized = false;
        }

        int sw = Math.max(1, (width + downscale - 1) / downscale);
        int sh = Math.max(1, (height + downscale - 1) / downscale);

        if (width != cachedWidth || height != cachedHeight) {
            if (sceneCopyFbo != 0) GL30.glDeleteFramebuffers(sceneCopyFbo);
            if (sceneCopyTex != 0) GL11.glDeleteTextures(sceneCopyTex);
            sceneCopyTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneCopyTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            sceneCopyFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, sceneCopyFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, sceneCopyTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            cachedWidth = width;
            cachedHeight = height;
        }

        if (sw != cachedShadowW || sh != cachedShadowH) {
            if (shadowFbo != 0) GL30.glDeleteFramebuffers(shadowFbo);
            if (shadowTex != 0) GL11.glDeleteTextures(shadowTex);

            shadowTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, sw, sh, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            shadowFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, shadowTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            if (dynLightFbo != 0) GL30.glDeleteFramebuffers(dynLightFbo);
            if (dynLightTex != 0) GL11.glDeleteTextures(dynLightTex);
            dynLightTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, dynLightTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, sw, sh, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            dynLightFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, dynLightFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, dynLightTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            if (coloredSunFbo != 0) GL30.glDeleteFramebuffers(coloredSunFbo);
            if (coloredSunTex != 0) GL11.glDeleteTextures(coloredSunTex);
            coloredSunTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, coloredSunTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, sw, sh, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            coloredSunFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, coloredSunFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, coloredSunTex, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

            cachedShadowW = sw;
            cachedShadowH = sh;
            adaptInitialized = false;
        }
    }

    public int getEmptyVao() { return emptyVao; }
    public int getRayProgram() { return rayProgram; }
    public int getDynLightProgram() { return dynLightProgram; }
    public int getDynLightFbo() { return dynLightFbo; }
    public int getDynLightTex() { return dynLightTex; }
    public int getColoredSunProgram() { return coloredSunProgram; }
    public int getColoredSunFbo() { return coloredSunFbo; }
    public int getColoredSunTex() { return coloredSunTex; }
    public int getWaterReflectProgram() { return waterReflectProgram; }
    public int getWaterReflectFbo() { return waterReflectFbo[waterReflectIndex]; }
    public int getWaterReflectTex() { return waterReflectTex[waterReflectIndex]; }
    public int getWaterReflectPrevTex() { return waterReflectTex[1 - waterReflectIndex]; }
    public int getWaterReflectParity() { return waterReflectIndex; }
    public void advanceWaterReflectParity() { waterReflectIndex = 1 - waterReflectIndex; }
    public int getWaterReflectWidth() { return cachedWaterW; }
    public int getWaterReflectHeight() { return cachedWaterH; }
    public int getMetalReflectProgram() { return metalReflectProgram; }
    public int getMetalReflectFbo() { return metalReflectFbo; }
    public int getMetalReflectTex() { return metalReflectTex; }
    public int getAdaptProgram() { return adaptProgram; }
    public int getCompositeProgram() { return compositeProgram; }
    public int getLineProgram() { return lineProgram; }
    public int getLineVao() { return lineVao; }
    public int getLineVbo() { return lineVbo; }
    public int getShadowFbo() { return shadowFbo; }
    public int getShadowTex() { return shadowTex; }
    public int getSceneCopyFbo() { return sceneCopyFbo; }
    public int getSceneCopyTex() { return sceneCopyTex; }
    public int getShadowWidth() { return cachedShadowW; }
    public int getShadowHeight() { return cachedShadowH; }

    public int getPrevAdaptTex() { return adaptTex[adaptIndex]; }
    public int getNextAdaptFbo() { return adaptFbo[1 - adaptIndex]; }
    public int getCurrentAdaptTex() { return adaptTex[1 - adaptIndex]; }
    public boolean isAdaptFirstFrame() { return !adaptInitialized; }
    public void advanceAdapt() {
        adaptIndex = 1 - adaptIndex;
        adaptInitialized = true;
    }

    private static int linkProgram(String vertSrc, String fragSrc) {
        int vs = compile(GL20.GL_VERTEX_SHADER, vertSrc);
        int fs = compile(GL20.GL_FRAGMENT_SHADER, fragSrc);
        if (vs == 0 || fs == 0) {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
            return 0;
        }
        int prog = GL20.glCreateProgram();
        GL20.glAttachShader(prog, vs);
        GL20.glAttachShader(prog, fs);
        GL20.glLinkProgram(prog);
        GL20.glDeleteShader(vs);
        GL20.glDeleteShader(fs);
        if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            VoxelRayMod.LOGGER.error("VoxelRay shader link error: {}", GL20.glGetProgramInfoLog(prog));
            GL20.glDeleteProgram(prog);
            return 0;
        }
        return prog;
    }

    private static int compile(int type, String src) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, src);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            VoxelRayMod.LOGGER.error("VoxelRay shader compile error: {}", GL20.glGetShaderInfoLog(id));
            GL20.glDeleteShader(id);
            return 0;
        }
        return id;
    }

    public void destroy() {
        if (emptyVao != 0) { GL30.glDeleteVertexArrays(emptyVao); emptyVao = 0; }
        if (quadVbo != 0) { GL15.glDeleteBuffers(quadVbo); quadVbo = 0; }
        if (rayProgram != 0) { GL20.glDeleteProgram(rayProgram); rayProgram = 0; }
        if (dynLightProgram != 0) { GL20.glDeleteProgram(dynLightProgram); dynLightProgram = 0; }
        if (dynLightFbo != 0) { GL30.glDeleteFramebuffers(dynLightFbo); dynLightFbo = 0; }
        if (dynLightTex != 0) { GL11.glDeleteTextures(dynLightTex); dynLightTex = 0; }
        if (coloredSunProgram != 0) { GL20.glDeleteProgram(coloredSunProgram); coloredSunProgram = 0; }
        if (coloredSunFbo != 0) { GL30.glDeleteFramebuffers(coloredSunFbo); coloredSunFbo = 0; }
        if (coloredSunTex != 0) { GL11.glDeleteTextures(coloredSunTex); coloredSunTex = 0; }
        if (waterReflectProgram != 0) { GL20.glDeleteProgram(waterReflectProgram); waterReflectProgram = 0; }
        for (int i = 0; i < 2; i++) {
            if (waterReflectFbo[i] != 0) { GL30.glDeleteFramebuffers(waterReflectFbo[i]); waterReflectFbo[i] = 0; }
            if (waterReflectTex[i] != 0) { GL11.glDeleteTextures(waterReflectTex[i]); waterReflectTex[i] = 0; }
        }
        if (metalReflectProgram != 0) { GL20.glDeleteProgram(metalReflectProgram); metalReflectProgram = 0; }
        if (metalReflectFbo != 0) { GL30.glDeleteFramebuffers(metalReflectFbo); metalReflectFbo = 0; }
        if (metalReflectTex != 0) { GL11.glDeleteTextures(metalReflectTex); metalReflectTex = 0; }
        cachedWaterW = cachedWaterH = -1;
        if (adaptProgram != 0) { GL20.glDeleteProgram(adaptProgram); adaptProgram = 0; }
        if (compositeProgram != 0) { GL20.glDeleteProgram(compositeProgram); compositeProgram = 0; }
        if (lineProgram != 0) { GL20.glDeleteProgram(lineProgram); lineProgram = 0; }
        if (lineVao != 0) { GL30.glDeleteVertexArrays(lineVao); lineVao = 0; }
        if (lineVbo != 0) { GL15.glDeleteBuffers(lineVbo); lineVbo = 0; }
        if (shadowFbo != 0) { GL30.glDeleteFramebuffers(shadowFbo); shadowFbo = 0; }
        if (shadowTex != 0) { GL11.glDeleteTextures(shadowTex); shadowTex = 0; }
        if (sceneCopyFbo != 0) { GL30.glDeleteFramebuffers(sceneCopyFbo); sceneCopyFbo = 0; }
        if (sceneCopyTex != 0) { GL11.glDeleteTextures(sceneCopyTex); sceneCopyTex = 0; }
        for (int i = 0; i < 2; i++) {
            if (adaptFbo[i] != 0) { GL30.glDeleteFramebuffers(adaptFbo[i]); adaptFbo[i] = 0; }
            if (adaptTex[i] != 0) { GL11.glDeleteTextures(adaptTex[i]); adaptTex[i] = 0; }
        }
        adaptInitialized = false;
        cachedWidth = cachedHeight = cachedShadowW = cachedShadowH = -1;
    }
}
