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
            uniform float u_CloudHeight;
            uniform int u_EnableCloudShadows;
            uniform sampler2D u_CloudShadowGrid;
            uniform vec2 u_CloudGridMinXZ;
            uniform float u_CloudCellSize;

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

            bool testVoxelTree(ivec3 worldBlock, int wordOff) {
                ivec3 rel = worldBlock - u_GridMinBlock;
                ivec3 sec = rel >> 4;
                if (sec.x < 0 || sec.x >= u_GridDiameter ||
                    sec.z < 0 || sec.z >= u_GridDiameter ||
                    sec.y < 0 || sec.y >= u_SectionHeight) {
                    return false;
                }
                int dirIdx = (sec.y * u_GridDiameter + sec.z) * u_GridDiameter + sec.x;
                uint leafBase = fetchU32((dirIdx << 1) + wordOff);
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

            bool isVoxelOccupied(ivec3 worldBlock) {
                return testVoxelTree(worldBlock, 0);
            }

            bool isFoliageVoxel(ivec3 worldBlock) {
                return testVoxelTree(worldBlock, 1);
            }

            float sampleCloudShadow(vec3 pos, vec3 sunDir) {
                if (u_EnableCloudShadows == 0 || u_CloudHeight < -1000.0 || sunDir.y <= 0.08 || pos.y >= u_CloudHeight) {
                    return 0.0;
                }
                float tCloud = (u_CloudHeight - pos.y) / sunDir.y;
                vec2 hitXZ = pos.xz + sunDir.xz * tCloud;
                vec2 gridUV = (hitXZ - u_CloudGridMinXZ) / (64.0 * u_CloudCellSize);
                if (gridUV.x < 0.0 || gridUV.x > 1.0 || gridUV.y < 0.0 || gridUV.y > 1.0) {
                    return 0.0;
                }
                float edgeFade = smoothstep(0.0, 0.08, min(min(gridUV.x, 1.0 - gridUV.x), min(gridUV.y, 1.0 - gridUV.y)));
                float occ = texture(u_CloudShadowGrid, gridUV).r;
                return occ * edgeFade;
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

                vec3 dpdx = dFdx(worldPos);
                vec3 dpdy = dFdy(worldPos);
                float camDist = length(worldRel.xyz);
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);

                // Detect Minecraft clouds (before fog cutoff) so ALL clouds receive a single, non-stacking light tint
                ivec3 rawCenterBlk = ivec3(floor(worldPos));
                ivec3 rawBehindBlk = ivec3(floor(worldPos + viewDir * 0.04));
                if (u_CloudHeight > -1000.0
                        && worldPos.y >= u_CloudHeight - 1.5
                        && worldPos.y <= u_CloudHeight + 6.5
                        && !isVoxelOccupied(rawCenterBlk)
                        && !isVoxelOccupied(rawBehindBlk)
                        && !isFoliageVoxel(rawCenterBlk)
                        && !isFoliageVoxel(rawBehindBlk)) {
                    // Real-life upper-side vs underside cloud factor (no light raytracing needed; never stacks)
                    float cloudTopFactor = clamp((worldPos.y - u_CloudHeight) / 4.0, 0.0, 1.0);
                    vec3 cRawN = cross(dpdx, dpdy);
                    float cNLen = length(cRawN);
                    if (cNLen > 1e-5) {
                        vec3 cN = cRawN / cNLen;
                        if (dot(cN, -worldRel.xyz) < 0.0) cN = -cN;
                        if (cN.y > 0.5) cloudTopFactor = 1.0;
                        else if (cN.y < -0.5) cloudTopFactor = 0.0;
                    }
                    // Dedicated surfMask = 0.35 for clouds; alpha stores upper-side (1.0) vs underside (0.0)
                    outShadow = vec4(1.0, 0.35, clamp(depth, 0.0, 1.0), cloudTopFactor);
                    return;
                }

                // Ignore anything deep inside the fog (zero shadow work + zero far flickering!)
                float fogFade = 1.0;
                if (u_EnableDistanceFog == 1) {
                    if (camDist >= u_FogDistanceBlocks * 0.96) {
                        outShadow = vec4(1.0, 0.0, clamp(depth, 0.0, 1.0), 0.0);
                        return;
                    }
                    fogFade = 1.0 - smoothstep(u_FogDistanceBlocks * 0.78, u_FogDistanceBlocks * 0.98, camDist);
                }

                // Hybrid normal reconstruction:
                // 1) Exact integer-plane snapping via fract(worldPos) + isVoxelOccupied -> ZERO diagonal stripes on flat ground/walls!
                // 2) Clean v1.3.3 dFdx/dFdy fallback for slabs, stairs, paths, farmland, and modded blocks!
                float planeEps = clamp(0.03 + camDist * 0.0022, 0.03, 0.28);
                bool foundSolidPlane = false;
                float bestPlaneDist = 1e9;
                vec3 normal = vec3(0.0, 1.0, 0.0);
                vec3 snappedPos = worldPos;
                ivec3 hitBlock = ivec3(floor(worldPos));

                {
                    float py = floor(worldPos.y + 0.5);
                    float dy = abs(worldPos.y - py);
                    if (dy <= planeEps && abs(viewDir.y) > 1e-4) {
                        float sy = (viewDir.y > 0.0) ? -1.0 : 1.0;
                        vec3 sp = vec3(worldPos.x, py, worldPos.z);
                        ivec3 sCell = ivec3(floor(sp - vec3(0.0, sy * 0.5, 0.0)));
                        ivec3 aCell = ivec3(floor(sp + vec3(0.0, sy * 0.5, 0.0)));
                        if (isVoxelOccupied(sCell) && !isVoxelOccupied(aCell) && dy < bestPlaneDist) {
                            bestPlaneDist = dy; normal = vec3(0.0, sy, 0.0); snappedPos = sp; hitBlock = sCell; foundSolidPlane = true;
                        }
                    }
                }
                {
                    float px = floor(worldPos.x + 0.5);
                    float dx = abs(worldPos.x - px);
                    if (dx <= planeEps && abs(viewDir.x) > 1e-4) {
                        float sx = (viewDir.x > 0.0) ? -1.0 : 1.0;
                        vec3 sp = vec3(px, worldPos.y, worldPos.z);
                        ivec3 sCell = ivec3(floor(sp - vec3(sx * 0.5, 0.0, 0.0)));
                        ivec3 aCell = ivec3(floor(sp + vec3(sx * 0.5, 0.0, 0.0)));
                        if (isVoxelOccupied(sCell) && !isVoxelOccupied(aCell) && dx < bestPlaneDist) {
                            bestPlaneDist = dx; normal = vec3(sx, 0.0, 0.0); snappedPos = sp; hitBlock = sCell; foundSolidPlane = true;
                        }
                    }
                }
                {
                    float pz = floor(worldPos.z + 0.5);
                    float dz = abs(worldPos.z - pz);
                    if (dz <= planeEps && abs(viewDir.z) > 1e-4) {
                        float sz = (viewDir.z > 0.0) ? -1.0 : 1.0;
                        vec3 sp = vec3(worldPos.x, worldPos.y, pz);
                        ivec3 sCell = ivec3(floor(sp - vec3(0.0, 0.0, sz * 0.5)));
                        ivec3 aCell = ivec3(floor(sp + vec3(0.0, 0.0, sz * 0.5)));
                        if (isVoxelOccupied(sCell) && !isVoxelOccupied(aCell) && dz < bestPlaneDist) {
                            bestPlaneDist = dz; normal = vec3(0.0, 0.0, sz); snappedPos = sp; hitBlock = sCell; foundSolidPlane = true;
                        }
                    }
                }

                bool isThinFoliage = false;
                if (!foundSolidPlane) {
                    float gradThreshold = 0.28 + camDist * 0.045;
                    isThinFoliage = (length(dpdx) > gradThreshold) || (length(dpdy) > gradThreshold);
                    if (!isThinFoliage) {
                        vec3 rawN = cross(dpdx, dpdy);
                        float nLen = length(rawN);
                        if (nLen > 1e-5) {
                            vec3 candN = rawN / nLen;
                            if (dot(candN, -worldRel.xyz) < 0.0) candN = -candN;
                            vec3 an = abs(candN);
                            float maxAxis = max(an.x, max(an.y, an.z));
                            if (maxAxis < 0.94) {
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
                }

                // Exact foliage check: ONLY the hit surface block (never the air/tall-grass above a grass block!)
                ivec3 behindBlock = ivec3(floor(worldPos + viewDir * 0.04));
                ivec3 centerBlock = ivec3(floor(worldPos));
                ivec3 folBlk = foundSolidPlane ? hitBlock : (isFoliageVoxel(behindBlock) ? behindBlock : centerBlock);
                bool isFoliageBlock = foundSolidPlane
                    ? isFoliageVoxel(hitBlock)
                    : (isFoliageVoxel(behindBlock) || isFoliageVoxel(centerBlock));
                if (isFoliageBlock) {
                    isThinFoliage = true;
                }
                bool isSolidLeafSelf = isFoliageBlock && isVoxelOccupied(folBlk);

                vec3 dir;
                if (u_PerAreaSun == 1) {
                    vec2 areaOriginXZ = floor(worldPos.xz / 512.0) * 512.0 + 256.0;
                    vec3 areaSunPos = vec3(areaOriginXZ.x, 64.0, areaOriginXZ.y) + normalize(u_SunDir) * 600.0;
                    dir = normalize(areaSunPos - worldPos);
                } else {
                    dir = normalize(u_SunDir);
                }
                float ndotl = dot(normal, dir);

                ivec3 selfBlock = foundSolidPlane ? hitBlock : ivec3(floor(worldPos - normal * 0.04));
                ivec3 frontBlock = ivec3(floor(worldPos - viewDir * 0.06));
                bool isSelfGlass = (u_HasRayGlassGrid == 1) && (
                    fetchRayGlass(selfBlock).a > 0.25 ||
                    fetchRayGlass(behindBlock).a > 0.25 ||
                    fetchRayGlass(frontBlock).a > 0.25
                );
                bool seenThroughGlass = false;
                if (isSelfGlass) {
                    // March primary view ray past the glass through the 64-tree so shadows behind glass remain visible!
                    ivec3 gMaxBlk = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);
                    vec3 vOrigin = worldPos + viewDir * 0.08;
                    ivec3 vCell = ivec3(floor(vOrigin));
                    ivec3 vStep = ivec3(greaterThanEqual(viewDir, vec3(0.0))) * 2 - 1;
                    vec3 vSafe = mix(viewDir, vec3(vStep) * 1e-5, lessThan(abs(viewDir), vec3(1e-5)));
                    vec3 vInv = 1.0 / vSafe;
                    vec3 vTMax = (vec3(vCell + max(vStep, ivec3(0))) - vOrigin) * vInv;
                    vec3 vTDelta = abs(vInv);
                    float vT = 0.0;
                    vec3 hitN = -viewDir;
                    bool hitBehind = false;
                    for (int vi = 0; vi < 64; vi++) {
                        if (any(lessThan(vCell, u_GridMinBlock)) || any(greaterThanEqual(vCell, gMaxBlk))) {
                            break;
                        }
                        if (vi > 0 && fetchRayGlass(vCell).a <= 0.25 && isVoxelOccupied(vCell)) {
                            hitBehind = true;
                            break;
                        }
                        if (vTMax.x < vTMax.y && vTMax.x < vTMax.z) {
                            vT = vTMax.x;
                            vCell.x += vStep.x;
                            vTMax.x += vTDelta.x;
                            hitN = vec3(-float(vStep.x), 0.0, 0.0);
                        } else if (vTMax.y < vTMax.z) {
                            vT = vTMax.y;
                            vCell.y += vStep.y;
                            vTMax.y += vTDelta.y;
                            hitN = vec3(0.0, -float(vStep.y), 0.0);
                        } else {
                            vT = vTMax.z;
                            vCell.z += vStep.z;
                            vTMax.z += vTDelta.z;
                            hitN = vec3(0.0, 0.0, -float(vStep.z));
                        }
                    }
                    if (!hitBehind) {
                        // Looking through glass into open sky -> keep sky untinted/lit
                        outShadow = vec4(1.0, 0.0, clamp(depth, 0.0, 1.0), 0.0);
                        return;
                    }
                    worldPos = vOrigin + viewDir * vT;
                    snappedPos = worldPos;
                    normal = hitN;
                    selfBlock = vCell;
                    hitBlock = vCell;
                    folBlk = vCell;
                    foundSolidPlane = true;
                    isFoliageBlock = isFoliageVoxel(vCell);
                    isSolidLeafSelf = isFoliageBlock && isVoxelOccupied(vCell);
                    isThinFoliage = isSolidLeafSelf;
                    ndotl = dot(normal, dir);
                    seenThroughGlass = true;
                }

                float shadowVal = 1.0;
                if (u_IsNight == 1) {
                    shadowVal = 1.0;
                } else if (!isThinFoliage && !isFoliageBlock && ndotl <= ((u_EnableLightPriority == 1) ? 0.065 : 0.04)) {
                    shadowVal = 0.0;
                } else {
                    float distBias = 0.05 + camDist * 0.0018;
                    ivec3 startCell = isFoliageBlock ? folBlk : selfBlock;
                    vec3 basePos = foundSolidPlane ? snappedPos : worldPos;
                    vec3 origRayPos = basePos + normal * 0.025 + dir * 0.015;
                    // For ground vegetation (grass/flowers/crops), trace from worldPos so overhead trees shadow them!
                    vec3 rayPos = isFoliageBlock
                        ? (worldPos + dir * 0.12)
                        : (isThinFoliage
                            ? (worldPos + dir * 0.12)
                            : (foundSolidPlane
                                ? (snappedPos + normal * 0.02 + dir * 0.015)
                                : (worldPos + normal * distBias + dir * distBias)));
                    ivec3 stepSign = ivec3(greaterThanEqual(dir, vec3(0.0))) * 2 - 1;
                    vec3 safeDir = mix(dir, vec3(stepSign) * 1e-5, lessThan(abs(dir), vec3(1e-5)));
                    vec3 invDir = 1.0 / safeDir;

                    // [VERY EXPERIMENTAL] Near-field 4x4x4 micro-voxel DDA (0.25-block resolution!)
                    bool hitMicro = false;
                    if (u_EnableSubBlockVoxels == 1 && !isThinFoliage && !isFoliageBlock) {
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
                        // Only leaf blocks skip their own immediate leaf neighbor (i <= 1) to avoid self-shadowing;
                        // ground vegetation (grass/flowers/crops) NEVER skips foliage so trees cast real shadows on it!
                        bool skipSelfLeaf = isSolidLeafSelf && (i <= 1) && isFoliageVoxel(cell);
                        if ((i > 0 || cell != startCell)
                                && !skipSelfLeaf
                                && isVoxelOccupied(cell)) {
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

                    // Low-FPS blocky cloud shadows projected from the cloud layer
                    if (shadowVal > 0.20) {
                        float cloudOcc = sampleCloudShadow(worldPos, dir);
                        if (cloudOcc > 0.01) {
                            shadowVal = min(shadowVal, 1.0 - cloudOcc * 0.85);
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

                // r = shadow, g = surfaceType (1.0 = solid/ground-veg, 0.80 = through-glass, 0.65 = leaves, 0.35 = clouds, 0.0 = sky/hand)
                shadowVal = mix(1.0, shadowVal, fogFade);
                float baseSurf = seenThroughGlass ? 0.80 : (isSolidLeafSelf ? 0.65 : 1.0);
                float surfMask = baseSurf * step(0.02, fogFade);
                float upMask = (u_DebugVoxelView == 1 || u_RayLockActive == 1) ? debugViz : ((isThinFoliage || seenThroughGlass) ? 0.0 : clamp(normal.y, 0.0, 1.0));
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

                float areaDist = length(worldRel.xz);
                float inArea = 1.0 - smoothstep(max(2.0, u_DynAreaHalfBlocks - 5.0), u_DynAreaHalfBlocks, areaDist);
                if (inArea <= 0.005) {
                    outDynLight = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }

                // Clamped open-air pull along -viewDir so distance never shifts ray origins across rooms
                float pull = min(0.05 + camDist * 0.0015, 0.14);
                vec3 safeOrigin = worldPos - viewDir * pull;
                for (int n = 0; n < 2; n++) {
                    if (!isVoxelOccupied(ivec3(floor(safeOrigin)))) break;
                    safeOrigin -= viewDir * 0.10;
                }
                ivec3 origCell = ivec3(floor(safeOrigin));
                ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);

                vec3 rayLight = vec3(0.0);

                for (int li = 0; li < 5; li++) {
                    if (li >= u_DynLightCount) break;
                    int tx = li * 4;
                    vec4 t0 = texelFetch(u_DynLightListTex, ivec2(tx, 0), 0);
                    vec4 t1 = texelFetch(u_DynLightListTex, ivec2(tx + 1, 0), 0);
                    vec3 lCol = texelFetch(u_DynLightListTex, ivec2(tx + 2, 0), 0).rgb;
                    vec3 lRel = vec3(
                        unpackS16(t0.r, t0.g, 128.0),
                        unpackS16(t0.b, t0.a, 128.0),
                        unpackS16(t1.r, t1.g, 128.0)
                    );
                    float lRad = unpackU16(t1.b, t1.a, 32.0);
                    vec3 lPos = lRel + u_CameraPos;
                    vec3 toLRaw = lPos - worldPos;
                    float dist = length(toLRaw);
                    if (dist >= lRad || dist < 0.05) continue;

                    float atten = clamp(1.0 - dist / lRad, 0.0, 1.0);
                    float falloff = pow(atten, 1.85);

                    vec3 toL = lPos - safeOrigin;
                    float traceDist = length(toL);
                    vec3 lDir = toL / max(traceDist, 1e-4);
                    ivec3 lightCell = ivec3(floor(lPos));
                    ivec3 cell = origCell;
                    ivec3 stepDir = ivec3(greaterThanEqual(lDir, vec3(0.0))) * 2 - 1;
                    vec3 safeDir = mix(lDir, vec3(stepDir) * 1e-5, lessThan(abs(lDir), vec3(1e-5)));
                    vec3 invDir = 1.0 / safeDir;
                    vec3 tMax = (vec3(cell + max(stepDir, ivec3(0))) - safeOrigin) * invDir;
                    vec3 tDelta = abs(invDir);

                    float vis = 1.0;
                    float tCur = 0.0;
                    float maxT = max(0.0, traceDist - 0.18);
                    int maxSt = min(36, int(ceil(traceDist * 1.8)) + 2);
                    for (int s = 0; s < maxSt; s++) {
                        if (cell == lightCell || tCur >= maxT) break;
                        if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMaxBlock))) break;
                        if (cell != origCell && tCur > 0.12 && isVoxelOccupied(cell)) {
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

                    // Smoothly fade voxel shadow-ray occlusion with distance so far lights stay round & clean
                    float occFade = 1.0 - smoothstep(14.0, 26.0, camDist);
                    float effVis = mix(1.0, vis, occFade);
                    if (effVis > 0.01) {
                        rayLight += lCol * (falloff * effVis);
                    }
                }

                vec3 compLight = (rayLight * 0.65) / (vec3(1.0) + rayLight * 0.45);
                outDynLight = vec4(clamp(compLight * inArea, 0.0, 1.0), 1.0);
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

            bool rayIntersectsBox(vec3 ro, vec3 invDir, vec3 bmin, vec3 bmax) {
                vec3 t0 = (bmin - ro) * invDir;
                vec3 t1 = (bmax - ro) * invDir;
                vec3 tmin = min(t0, t1);
                vec3 tmax = max(t0, t1);
                float tNear = max(max(tmin.x, tmin.y), tmin.z);
                float tFar = min(min(tmax.x, tmax.y), tmax.z);
                return tFar >= max(tNear, 0.0);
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

                // Distance-scaled self-glass skip so stained glass blocks never tint their own faces
                float glassEps = clamp(0.06 + camDist * 0.004, 0.06, 0.40);
                if (fetchColoredGlass(ivec3(floor(worldPos))).a > 0.25 ||
                    fetchColoredGlass(ivec3(floor(worldPos + viewDir * glassEps))).a > 0.25 ||
                    fetchColoredGlass(ivec3(floor(worldPos - viewDir * glassEps))).a > 0.25 ||
                    fetchColoredGlass(ivec3(floor(worldPos + viewDir * 0.02))).a > 0.25) {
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

                vec3 safeOrigin = worldPos - viewDir * clamp(0.05 + camDist * 0.002, 0.05, 0.22);
                for (int n = 0; n < 3; n++) {
                    if (!isVoxelOccupied(ivec3(floor(safeOrigin)))) break;
                    safeOrigin -= viewDir * 0.14;
                }
                ivec3 origCell = ivec3(floor(safeOrigin));
                ivec3 cell = origCell;
                ivec3 stepDir = ivec3(greaterThanEqual(dir, vec3(0.0))) * 2 - 1;
                vec3 safeDir = mix(dir, vec3(stepDir) * 1e-5, lessThan(abs(dir), vec3(1e-5)));
                vec3 invDir = 1.0 / safeDir;

                ivec3 cMax = u_ColoredMin + ivec3(64, 32, 64);
                if (!rayIntersectsBox(safeOrigin, invDir, vec3(u_ColoredMin), vec3(cMax))) {
                    outColoredSun = vec4(1.0, 1.0, 1.0, 0.0);
                    return;
                }

                ivec3 gridMaxBlock = u_GridMinBlock + ivec3(u_GridDiameter * 16, u_SectionHeight * 16, u_GridDiameter * 16);
                vec3 tMax = (vec3(cell + max(stepDir, ivec3(0))) - safeOrigin) * invDir;
                vec3 tDelta = abs(invDir);

                vec3 colorSum = vec3(0.0);
                float colorCount = 0.0;
                vec3 lastCol = vec3(-1.0);

                for (int s = 0; s < 64; s++) {
                    if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMaxBlock))) {
                        break;
                    }
                    if (cell != origCell && isVoxelOccupied(cell)) {
                        colorCount = 0.0;
                        break;
                    }
                    if (all(greaterThanEqual(cell, u_ColoredMin)) && all(lessThan(cell, cMax))) {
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
            uniform int u_WaterMaxSolidY;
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
            uniform vec3 u_DynamicLitTint;
            uniform vec3 u_DynamicShadowTint;
            uniform int u_FrameParity;
            uniform float u_CloudHeight;
            uniform sampler2D u_CloudShadowGrid;
            uniform vec2 u_CloudGridMinXZ;
            uniform float u_CloudCellSize;
            uniform vec3 u_CloudTopTint;
            uniform vec3 u_CloudBottomTint;
            uniform float u_CloudTintStrength;
            uniform sampler2D u_RayGlassGrid;
            uniform int u_HasRayGlassGrid;
            uniform ivec3 u_RayGlassMin;
            uniform highp sampler2D u_DynLightListTex;
            uniform int u_DynLightCount;
            uniform int u_EnableFullWaterReflect;
            uniform int u_ReflEntityCount;
            uniform vec3 u_ReflEntityMin[16];
            uniform vec3 u_ReflEntityMax[16];
            uniform vec3 u_ReflEntityCol[16];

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

            float wUnpackS16(float loNorm, float hiNorm, float rng) {
                float lo = floor(loNorm * 255.0 + 0.5);
                float hi = floor(hiNorm * 255.0 + 0.5);
                float iv = lo + hi * 256.0;
                return (iv / 65535.0) * (2.0 * rng) - rng;
            }

            float wUnpackU16(float loNorm, float hiNorm, float maxV) {
                float lo = floor(loNorm * 255.0 + 0.5);
                float hi = floor(hiNorm * 255.0 + 0.5);
                return ((lo + hi * 256.0) / 65535.0) * maxV;
            }

            vec4 fetchWaterRayGlass(ivec3 worldBlock) {
                if (u_HasRayGlassGrid == 0) return vec4(0.0);
                ivec3 rel = worldBlock - u_RayGlassMin;
                if (rel.x < 0 || rel.x >= 64 || rel.y < 0 || rel.y >= 32 || rel.z < 0 || rel.z >= 64) {
                    return vec4(0.0);
                }
                int idx = (rel.y * 64 + rel.z) * 64 + rel.x;
                return texelFetch(u_RayGlassGrid, ivec2(idx & 2047, idx >> 11), 0);
            }

            // Procedural 16x16 Minecraft-style block texture reconstruction (prevents flat/blocky reflections)
            float mcBlockTexDetail(vec3 p, int axis, vec3 baseCol, float dist) {
                vec2 uv2 = (axis == 1) ? fract(p.xz) : ((axis == 0) ? fract(p.zy) : fract(p.xy));
                vec2 px = floor(uv2 * 16.0);
                float h1 = fract(sin(dot(px, vec2(12.9898, 78.233))) * 43758.5453);
                float h2 = fract(sin(dot(floor(px * 0.5), vec2(39.346, 11.135))) * 24634.6345);
                float edgeBorder = (px.x < 1.0 || px.x > 14.0 || px.y < 1.0 || px.y > 14.0) ? -0.05 : 0.0;
                float isGreen = step(baseCol.r + 0.04, baseCol.g) * step(baseCol.b + 0.04, baseCol.g);
                float plankBand = (axis != 1 && mod(px.y, 4.0) < 0.5) ? -0.06 : 0.0;
                float pattern = mix((h1 - 0.5) * 0.16 + (h2 - 0.5) * 0.10 + edgeBorder + plankBand,
                                    (h1 - 0.5) * 0.24 + (h2 - 0.5) * 0.12, isGreen);
                return mix(1.0, clamp(1.0 + pattern, 0.76, 1.24), smoothstep(42.0, 4.0, dist));
            }

            float intersectRayAABBDist(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax, float maxT) {
                vec3 inv = 1.0 / mix(rd, vec3(1e-5), lessThan(abs(rd), vec3(1e-5)));
                vec3 t0 = (bmin - ro) * inv;
                vec3 t1 = (bmax - ro) * inv;
                vec3 tmin = min(t0, t1);
                vec3 tmax = max(t0, t1);
                float tNear = max(max(tmin.x, tmin.y), tmin.z);
                float tFar = min(min(tmax.x, tmax.y), tmax.z);
                if (tFar >= max(tNear, 0.02) && tNear < maxT) {
                    return max(tNear, 0.02);
                }
                return -1.0;
            }

            vec3 evalReflDynLights(vec3 worldPos) {
                vec3 acc = vec3(0.0);
                int cnt = min(u_DynLightCount, 5);
                for (int li = 0; li < 5; li++) {
                    if (li >= cnt) break;
                    int tx = li * 4;
                    vec4 t0 = texelFetch(u_DynLightListTex, ivec2(tx, 0), 0);
                    vec4 t1 = texelFetch(u_DynLightListTex, ivec2(tx + 1, 0), 0);
                    vec3 lCol = texelFetch(u_DynLightListTex, ivec2(tx + 2, 0), 0).rgb;
                    vec3 lRel = vec3(
                        wUnpackS16(t0.r, t0.g, 128.0),
                        wUnpackS16(t0.b, t0.a, 128.0),
                        wUnpackS16(t1.r, t1.g, 128.0)
                    );
                    float lRad = wUnpackU16(t1.b, t1.a, 32.0);
                    float d = length((lRel + u_CameraPos) - worldPos);
                    if (d < lRad) {
                        float att = clamp(1.0 - d / lRad, 0.0, 1.0);
                        acc += lCol * (att * att * 1.45);
                    }
                }
                return acc;
            }

            void main() {
                if (((int(gl_FragCoord.x) + int(gl_FragCoord.y) + u_FrameParity) & 1) != 0) {
                    discard;
                }
                float depth = texture(u_SceneDepth, vUv).r;
                if (depth >= 0.9999 || depth < 0.08) {
                    outRefl = vec4(0.0);
                    return;
                }
                vec4 ndc = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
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

                // Clean still-water detection (upward-only fallback so dirt banks above water never reflect)
                ivec3 blkA = ivec3(floor(worldPos + viewDir * 0.06));
                ivec3 blkB = ivec3(floor(worldPos - viewDir * 0.14));
                ivec3 waterBlk = blkA;
                bool onStillWater = isStillWaterCell(blkA);
                if (!onStillWater && isStillWaterCell(blkB)) {
                    onStillWater = true;
                    waterBlk = blkB;
                }
                if (!onStillWater) {
                    ivec3 baseBlk = ivec3(floor(worldPos));
                    for (int dy = 1; dy <= 12; dy++) {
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

                // Distance-tolerant exact water-plane intersection (y = waterBlk.y + 8/9) -> zero flickering water chunks or horizontal stripes!
                float surfY = float(waterBlk.y) + 0.8888889;
                if (u_CameraPos.y <= surfY + 0.02) {
                    outRefl = vec4(0.0);
                    return;
                }
                vec3 surfPos = vec3(worldPos.x, surfY, worldPos.z);
                float surfDist = camDist;
                float tPlane = (surfY - u_CameraPos.y) / viewDir.y;
                float tTol = 0.80 + camDist * 0.06;
                if (tPlane > 0.05 && tPlane <= camDist + tTol) {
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

                // Clean configurable N x N chunk square coverage in front of the player with soft 4-block outer border
                float halfGrid = float(u_WaterGridSize) * 0.5;
                vec2 gridCenter = vec2(u_WaterMin.xz) + vec2(halfGrid);
                vec2 edgeDist = vec2(halfGrid - 0.5) - abs(surfPos.xz - gridCenter);
                float gridFade = clamp(min(edgeDist.x, edgeDist.y) / 4.0, 0.0, 1.0);
                if (gridFade <= 0.005) {
                    outRefl = vec4(0.0);
                    return;
                }

                // Lively multi-octave animated water waves (expressive up close, smoothly calmed at distance -> zero horizontal stripes!)
                vec3 specNormal = vec3(0.0, 1.0, 0.0);
                vec3 rayNormal = vec3(0.0, 1.0, 0.0);
                float waveCrest = 0.0;
                if (u_EnableFancyWater == 1) {
                    float grazingDamp = clamp((-viewDir.y - 0.03) * 3.2, 0.0, 1.0);
                    float nearFade = smoothstep(46.0, 3.0, surfDist) * grazingDamp;
                    float w1 = sin(surfPos.x * 1.25 + u_TimeSec * 2.10) * cos(surfPos.z * 1.05 - u_TimeSec * 1.65);
                    float w2 = sin((surfPos.x * 0.78 - surfPos.z * 0.92) + u_TimeSec * 1.45);
                    float w3 = cos((surfPos.x * 2.10 + surfPos.z * 1.75) - u_TimeSec * 2.45);
                    float wx = (w1 * 0.052 + w2 * 0.030 + w3 * 0.016) * nearFade;
                    float wz = (w1 * 0.046 - w2 * 0.032 + w3 * 0.016) * nearFade;
                    specNormal = normalize(vec3(wx, 1.0, wz));
                    float rayWaveScale = mix(0.75, 0.15, smoothstep(8.0, 24.0, surfDist));
                    rayNormal = normalize(vec3(wx * rayWaveScale, 1.0, wz * rayWaveScale));
                    waveCrest = clamp((w1 * 0.5 + w3 * 0.5) * 0.5 + 0.5, 0.0, 1.0) * nearFade;
                }
                vec3 reflDir = normalize(reflect(viewDir, rayNormal));
                if (reflDir.y < 0.015) {
                    reflDir = normalize(vec3(reflDir.x, 0.015, reflDir.z));
                }
                vec3 specReflDir = normalize(reflect(viewDir, specNormal));
                vec3 rPos = vec3(surfPos.x, surfY + 0.03, surfPos.z);

                // Reflected sky gradient + reflected clouds + soft sun shimmer + wave crest glint
                float skyT = pow(clamp(reflDir.y, 0.0, 1.0), 0.55);
                vec3 reflCol = mix(u_SkyFogColor, u_SkyZenithColor, skyT);
                if (u_CloudHeight > -1000.0 && reflDir.y > 0.02 && rPos.y < u_CloudHeight) {
                    float tC = (u_CloudHeight - rPos.y) / reflDir.y;
                    vec2 cHitXZ = rPos.xz + reflDir.xz * tC;
                    vec2 cUv = (cHitXZ - u_CloudGridMinXZ) / (64.0 * u_CloudCellSize);
                    if (cUv.x >= 0.0 && cUv.x <= 1.0 && cUv.y >= 0.0 && cUv.y <= 1.0) {
                        float cOcc = texture(u_CloudShadowGrid, cUv).r;
                        if (cOcc > 0.5) {
                            float cEdge = smoothstep(0.0, 0.12, min(min(cUv.x, 1.0 - cUv.x), min(cUv.y, 1.0 - cUv.y)));
                            vec3 baseCloud = mix(u_CloudBottomTint, u_CloudTopTint, 0.35) * mix(0.32, 0.96, u_DayFactor);
                            vec3 tintedCloud = mix(reflCol, baseCloud, clamp(u_CloudTintStrength * 0.78, 0.35, 0.92));
                            reflCol = mix(reflCol, tintedCloud, cEdge * 0.85);
                        }
                    }
                }
                float sunDot = max(dot(specReflDir, normalize(u_SunDir)), 0.0);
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
                vec3 skyReflCol = reflCol;
                vec3 glassTintAcc = vec3(1.0);
                float glassCover = 0.0;

                float bestEntT = maxReflDist;
                vec3 bestEntCol = vec3(0.0);
                if (u_EnableFullWaterReflect == 1 && u_ReflEntityCount > 0) {
                    for (int ei = 0; ei < 16; ei++) {
                        if (ei >= u_ReflEntityCount) break;
                        float et = intersectRayAABBDist(rPos, reflDir, u_ReflEntityMin[ei], u_ReflEntityMax[ei], min(bestEntT, 16.0));
                        if (et > 0.0) {
                            bestEntT = et;
                            bestEntCol = u_ReflEntityCol[ei];
                        }
                    }
                }

                bool hitAnyBlock = false;
                for (int s = 0; s < 96; s++) {
                    if (s >= u_WaterReflectSteps) break;
                    if (tCur >= bestEntT) break;
                    if (cell.y > u_WaterMaxSolidY && reflDir.y >= 0.0 && glassCover <= 0.01) break;
                    if (any(lessThan(cell, u_GridMinBlock)) || any(greaterThanEqual(cell, gridMaxBlock))) break;

                    bool hitSolid = (s > 0) && isVoxelOccupied(cell);
                    vec4 bInfo = vec4(0.0);
                    bool hitFullFoliage = false;
                    if (!hitSolid && s > 0 && u_EnableFullWaterReflect == 1 && tCur <= 16.0) {
                        bInfo = fetchWaterGrid(cell);
                        if (bInfo.a > 0.25 && bInfo.a < 0.45) {
                            hitFullFoliage = true;
                        }
                    }
                    if (!hitSolid && !hitFullFoliage && s > 0) {
                        vec4 rg = fetchWaterRayGlass(cell);
                        if (rg.a > 0.25) {
                            if (rg.a > 0.75) {
                                glassTintAcc *= mix(vec3(1.0), rg.rgb, 0.55);
                            } else {
                                glassTintAcc *= vec3(0.92, 0.96, 1.0);
                            }
                            glassCover = max(glassCover, 0.35);
                        }
                    }

                    if (hitSolid || hitFullFoliage) {
                        if (!hitFullFoliage) bInfo = fetchWaterGrid(cell);
                        vec3 baseCol = (bInfo.a > 0.25) ? bInfo.rgb : mix(u_SkyFogColor, vec3(0.32, 0.40, 0.34), 0.55);
                        vec3 hitPos = rPos + reflDir * tCur;
                        float texGrain = mcBlockTexDetail(hitPos, hitAxis, baseCol, tCur);
                        float faceShade = (hitAxis == 1) ? 1.0 : ((hitAxis == 0) ? 0.84 : 0.74);
                        float dayBright = mix(0.36, 1.0, u_DayFactor);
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
                            vec3 shdCol = u_DynamicShadowTint * 0.52;
                            reflLightMult = mix(shdCol, litCol, reflLit * u_DayFactor);
                        }
                        vec3 dynRefl = evalReflDynLights(hitPos);
                        vec3 blockRefl = baseCol * (reflLightMult * dayBright + dynRefl) * (texGrain * faceShade);
                        if (glassCover > 0.01) {
                            blockRefl *= glassTintAcc;
                        }
                        float distFade = clamp(tCur / maxReflDist, 0.0, 1.0);
                        float farCalm = smoothstep(22.0, 42.0, surfDist);
                        reflCol = mix(blockRefl, skyReflCol * glassTintAcc, max(distFade * 0.42, farCalm));
                        hitAnyBlock = true;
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

                if (!hitAnyBlock && bestEntT < maxReflDist) {
                    vec3 entHit = rPos + reflDir * bestEntT;
                    vec3 entLight = evalReflDynLights(entHit) + mix(u_DynamicShadowTint * 0.42, u_DynamicLitTint, u_DayFactor);
                    reflCol = bestEntCol * entLight * glassTintAcc;
                } else if (!hitAnyBlock && glassCover > 0.01) {
                    reflCol = skyReflCol * glassTintAcc;
                }

                float ndotv = clamp(-viewDir.y, 0.0, 1.0);
                if (u_EnableFancyWater == 1) {
                    vec3 waterTint = mix(vec3(0.06, 0.24, 0.34), vec3(0.10, 0.34, 0.44), u_DayFactor);
                    reflCol = mix(reflCol, mix(reflCol, waterTint, 0.20), ndotv * 0.55);
                }
                float fresnel = mix(0.18, 0.74, pow(1.0 - ndotv, 2.8)) * gridFade;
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
            uniform float u_RainLevel;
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

            float ggxD(float ndoth, float alpha) {
                float a2 = alpha * alpha;
                float denom = ndoth * ndoth * (a2 - 1.0) + 1.0;
                return a2 / max(3.14159265 * denom * denom, 1e-4);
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
                if (length(worldRel.xz) > 16.0 || camDist > 24.0) {
                    outMetal = vec4(0.0);
                    return;
                }
                vec3 viewDir = worldRel.xyz / max(camDist, 1e-4);
                vec3 V = -viewDir;
                vec3 worldPos = worldRel.xyz + u_CameraPos;

                // Plane-snapped normal (eliminates jagged block edges & rain specks!)
                float planeEps = clamp(0.03 + camDist * 0.0022, 0.03, 0.25);
                bool foundPlane = false;
                float bestDist = 1e9;
                vec3 normal = vec3(0.0, 1.0, 0.0);
                vec3 snappedPos = worldPos;
                ivec3 metalBlk = ivec3(floor(worldPos));
                int planeAxis = 1;

                {
                    float py = floor(worldPos.y + 0.5);
                    float dy = abs(worldPos.y - py);
                    if (dy <= planeEps && abs(viewDir.y) > 1e-4) {
                        float sy = (viewDir.y > 0.0) ? -1.0 : 1.0;
                        vec3 sp = vec3(worldPos.x, py, worldPos.z);
                        ivec3 sCell = ivec3(floor(sp - vec3(0.0, sy * 0.5, 0.0)));
                        ivec3 aCell = ivec3(floor(sp + vec3(0.0, sy * 0.5, 0.0)));
                        if (isVoxelOccupied(sCell) && !isVoxelOccupied(aCell) && dy < bestDist) {
                            bestDist = dy; normal = vec3(0.0, sy, 0.0); snappedPos = sp; metalBlk = sCell; planeAxis = 1; foundPlane = true;
                        }
                    }
                }
                {
                    float px = floor(worldPos.x + 0.5);
                    float dx = abs(worldPos.x - px);
                    if (dx <= planeEps && abs(viewDir.x) > 1e-4) {
                        float sx = (viewDir.x > 0.0) ? -1.0 : 1.0;
                        vec3 sp = vec3(px, worldPos.y, worldPos.z);
                        ivec3 sCell = ivec3(floor(sp - vec3(sx * 0.5, 0.0, 0.0)));
                        ivec3 aCell = ivec3(floor(sp + vec3(sx * 0.5, 0.0, 0.0)));
                        if (isVoxelOccupied(sCell) && !isVoxelOccupied(aCell) && dx < bestDist) {
                            bestDist = dx; normal = vec3(sx, 0.0, 0.0); snappedPos = sp; metalBlk = sCell; planeAxis = 0; foundPlane = true;
                        }
                    }
                }
                {
                    float pz = floor(worldPos.z + 0.5);
                    float dz = abs(worldPos.z - pz);
                    if (dz <= planeEps && abs(viewDir.z) > 1e-4) {
                        float sz = (viewDir.z > 0.0) ? -1.0 : 1.0;
                        vec3 sp = vec3(worldPos.x, worldPos.y, pz);
                        ivec3 sCell = ivec3(floor(sp - vec3(0.0, 0.0, sz * 0.5)));
                        ivec3 aCell = ivec3(floor(sp + vec3(0.0, 0.0, sz * 0.5)));
                        if (isVoxelOccupied(sCell) && !isVoxelOccupied(aCell) && dz < bestDist) {
                            bestDist = dz; normal = vec3(0.0, 0.0, sz); snappedPos = sp; metalBlk = sCell; planeAxis = 2; foundPlane = true;
                        }
                    }
                }

                vec4 metalInfo = foundPlane ? fetchGrid(metalBlk) : vec4(0.0);
                if (!isMetalCell(metalInfo)) {
                    ivec3 blkA = ivec3(floor(worldPos + viewDir * 0.04));
                    ivec3 blkB = ivec3(floor(worldPos - viewDir * 0.04));
                    vec4 gA = fetchGrid(blkA);
                    vec4 gB = fetchGrid(blkB);
                    if (isMetalCell(gA)) {
                        metalBlk = blkA; metalInfo = gA;
                    } else if (isMetalCell(gB)) {
                        metalBlk = blkB; metalInfo = gB;
                    } else {
                        outMetal = vec4(0.0);
                        return;
                    }
                }

                vec3 fPos = fract(snappedPos);
                float edgeDist = (planeAxis == 1)
                    ? min(min(fPos.x, 1.0 - fPos.x), min(fPos.z, 1.0 - fPos.z))
                    : ((planeAxis == 0)
                        ? min(min(fPos.y, 1.0 - fPos.y), min(fPos.z, 1.0 - fPos.z))
                        : min(min(fPos.x, 1.0 - fPos.x), min(fPos.y, 1.0 - fPos.y)));
                float edgeFeather = foundPlane ? smoothstep(0.0, 0.04, edgeDist) : 0.75;

                float roughCore = mix(0.24, 0.14, u_RainLevel);
                float roughSheen = 0.52;
                float ndotv = max(dot(normal, V), 0.001);
                vec3 F0 = mix(vec3(0.04), metalInfo.rgb, 0.85);
                vec3 fresnel = F0 + (vec3(1.0) - F0) * pow(1.0 - ndotv, 5.0);
                vec3 accum = vec3(0.0);

                if (u_DayFactor > 0.05) {
                    vec3 sDir = normalize(u_SunDir);
                    float ndotl = dot(normal, sDir);
                    if (ndotl > 0.02) {
                        vec3 H = normalize(sDir + V);
                        float ndoth = max(dot(normal, H), 0.0);
                        float spec = (ggxD(ndoth, roughCore) * 0.18 + ggxD(ndoth, roughSheen) * 0.12) * ndotl;
                        if (spec > 0.015 && hasLineOfSight(snappedPos + normal * 0.08, sDir, 24.0, metalBlk)) {
                            accum += u_DynamicLitTint * fresnel * (spec * u_DayFactor * 0.55);
                        }
                    }
                }

                for (int i = 0; i < 5; i++) {
                    if (i >= u_DynLightCount) break;
                    int tx = i * 4;
                    vec4 t0 = texelFetch(u_DynLightListTex, ivec2(tx, 0), 0);
                    vec4 t1 = texelFetch(u_DynLightListTex, ivec2(tx + 1, 0), 0);
                    vec4 t2 = texelFetch(u_DynLightListTex, ivec2(tx + 2, 0), 0);
                    vec3 lRel = vec3(
                        unpackS16(t0.r, t0.g, 128.0),
                        unpackS16(t0.b, t0.a, 128.0),
                        unpackS16(t1.r, t1.g, 128.0)
                    );
                    float lRad = unpackU16(t1.b, t1.a, 32.0);
                    vec3 lPos = u_CameraPos + lRel;
                    vec3 toL = lPos - snappedPos;
                    float dist = length(toL);
                    float maxR = lRad * 1.45;
                    if (dist < 0.08 || dist > maxR) continue;
                    vec3 lDir = toL / dist;
                    float ndotl = dot(normal, lDir);
                    if (ndotl <= 0.02) continue;
                    bool visible = (dist < 1.35 && ndotl > 0.15)
                        || hasLineOfSight(snappedPos + normal * 0.08, lDir, max(0.0, dist - 0.55), metalBlk);
                    if (!visible) continue;
                    vec3 H = normalize(lDir + V);
                    float ndoth = max(dot(normal, H), 0.0);
                    float spec = (ggxD(ndoth, roughCore) * 0.22 + ggxD(ndoth, roughSheen) * 0.16) * ndotl;
                    float att = (1.0 / (1.0 + 0.22 * dist * dist)) * clamp(1.0 - dist / maxR, 0.0, 1.0);
                    float intensity = clamp(lRad / 14.0, 0.35, 1.15);
                    accum += t2.rgb * fresnel * (spec * att * intensity * 0.68);
                }

                float peak = max(accum.r, max(accum.g, accum.b));
                if (peak > 1e-4) {
                    float comp = (peak / (1.0 + peak * 1.45)) * 0.62;
                    accum *= (comp / peak);
                }

                float distFade = 1.0 - smoothstep(34.0, 46.0, camDist);
                outMetal = vec4(clamp(accum * distFade * edgeFeather, 0.0, 1.0), 1.0);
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
            uniform float u_FogDistanceBlocks;
            const vec2 VOGEL_DISK[12] = vec2[12](
                vec2( 0.2041,  0.0000), vec2(-0.2635,  0.2422),
                vec2( 0.0402, -0.4547), vec2( 0.3669,  0.3957),
                vec2(-0.6066, -0.0792), vec2( 0.5109, -0.4596),
                vec2(-0.0976,  0.7321), vec2(-0.4802, -0.6271),
                vec2( 0.8195,  0.1450), vec2(-0.6845,  0.5432),
                vec2( 0.1458, -0.9056), vec2( 0.5542,  0.7810)
            );
            uniform sampler2D u_DynLightTex;
            uniform int u_EnableDynamicLights;
            uniform sampler2D u_ColoredSunTex;
            uniform int u_HasColoredSun;
            uniform sampler2D u_WaterReflectTex;
            uniform int u_EnableWaterReflect;
            uniform int u_EnableReflectionBlur;
            uniform int u_EnableFancyWater;
            uniform float u_TimeSec;
            uniform sampler2D u_MetalReflectTex;
            uniform int u_EnableMetalReflect;
            uniform vec2 u_ShadowTexelSize;
            uniform vec2 u_ScreenTexelSize;
            uniform float u_FarPlane;
            uniform int u_EnableShadowGradient;
            uniform float u_ShadowGradBlocks;
            uniform float u_ShadowGradNearPx;
            uniform float u_ShadowGradFarPx;
            uniform int u_EnableSmallShadowSoften;
            uniform int u_EnableLightPriority;

            // Dynamic biome + weather + time-of-day atmosphere
            uniform float u_ShadowStrength;
            uniform float u_ShadowSaturation;
            uniform float u_AmbientBrightness;
            uniform float u_DayFactor;
            uniform float u_RainLevel;
            uniform vec3 u_DynamicLitTint;
            uniform vec3 u_DynamicShadowTint;
            uniform vec3 u_DynamicHazeColor;
            uniform vec3 u_CloudTopTint;
            uniform vec3 u_CloudBottomTint;
            uniform float u_CloudTintStrength;
            uniform vec2 u_SunScreenPos;
            uniform float u_SunVisible;

            // Fancy shader toggles
            uniform int u_EnableGodRays;
            uniform int u_EnableContactAo;
            uniform int u_EnableBloom;
            uniform int u_EnableEmissiveGlow;
            uniform int u_EnableAtmoHaze;
            uniform int u_EnableWetSheen;
            uniform int u_EnableSubtleDof;
            uniform int u_EnableVignette;
            uniform int u_EnableAces;
            uniform int u_DebugOverlayMode;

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

                float zNdc = centerMask.b * 2.0 - 1.0;
                float linDist = (2.0 * 0.05 * u_FarPlane) / max(u_FarPlane + 0.05 - zNdc * (u_FarPlane - 0.05), 1e-4);

                // Optional subtle distant horizon DOF softening (anchored to actual linear fog boundary!)
                if (u_EnableSubtleDof == 1 && centerMask.g > 0.85 && linDist > u_FogDistanceBlocks * 0.65) {
                    float dofAmt = smoothstep(u_FogDistanceBlocks * 0.65, u_FogDistanceBlocks * 0.95, linDist) * 0.40;
                    vec2 dStep = u_ScreenTexelSize * 1.5;
                    vec3 blurCol = (
                        texture(u_SceneColor, clamp(vUv + vec2( dStep.x,  dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2(-dStep.x,  dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2( dStep.x, -dStep.y), vec2(0.001), vec2(0.999))).rgb +
                        texture(u_SceneColor, clamp(vUv + vec2(-dStep.x, -dStep.y), vec2(0.001), vec2(0.999))).rgb
                    ) * 0.25;
                    color = mix(color, blurCol, dofAmt);
                }

                float shadowWeight = 0.0;
                if (centerMask.g > 0.5) {
                    float adaptEnable = u_SkyAdapt;
                    // Overcast rain softens direct sun shadows naturally
                    float weatherShadowMult = 1.0 - u_RainLevel * 0.60;
                    float effStrength = clamp(u_ShadowStrength * adaptEnable * weatherShadowMult, 0.0, 0.85);

                    vec2 offsets[4] = vec2[4](
                        vec2(-0.5, -0.5), vec2(0.5, -0.5),
                        vec2(-0.5,  0.5), vec2(0.5,  0.5)
                    );
                    float sumW = 0.0;
                    float sumS = 0.0;
                    float depthDiffSum = 0.0;
                    vec4 bilatW = vec4(0.0);
                    for (int i = 0; i < 4; i++) {
                        vec2 suv = clamp(vUv + offsets[i] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                        vec4 m = texture(u_ShadowMask, suv);
                        float dd = centerMask.b - m.b;
                        if (dd > 0.0025 && dd < 0.018 && m.g > 0.85) {
                            depthDiffSum += (dd - 0.0025);
                        }
                        float w = m.g * exp(-abs(dd) * 180.0);
                        bilatW[i] = w;
                        sumS += m.r * w;
                        sumW += w;
                    }
                    // Translucent leaves (g ~= 0.65) soften shadows slightly; through-glass (0.80) and solid/ground-veg (1.0) keep full strength
                    if (centerMask.g < 0.72) {
                        effStrength *= 0.68;
                    }
                    float shadow = (sumW > 0.0001) ? (sumS / sumW) : centerMask.r;

                    // Non-stackable contact AO in solid block corners/crevices (skips glass and thin leaves)
                    float litMask = mix(1.0, shadow, u_DayFactor);
                    if (u_EnableContactAo == 1 && centerMask.g > 0.85) {
                        float ao = clamp(depthDiffSum * 16.0, 0.0, 0.24);
                        litMask = min(litMask, 1.0 - ao);
                    }

                    // Exponential 12-tap Vogel shadow gradient: 13 px max up close -> ~3 px at 4 chunks (64m) -> 1 px after 5 chunks (80m)
                    bool wantGrad = (u_EnableShadowGradient == 1) && centerMask.g > 0.75 && u_DayFactor > 0.05 && linDist < 82.0;
                    bool wantSmall = (u_EnableSmallShadowSoften == 1) && centerMask.g > 0.85 && u_DayFactor > 0.05;
                    if (wantGrad || wantSmall) {
                        float expDecay = exp(-0.028 * max(linDist - 2.0, 0.0));
                        float tailFade = 1.0 - smoothstep(64.0, 80.0, linDist);
                        float gradPx = mix(u_ShadowGradFarPx, u_ShadowGradNearPx, expDecay * tailFade);
                        vec2 radUv = u_ScreenTexelSize * gradPx;
                        float vSumS = shadow * 1.15;
                        float vSumW = 1.15;
                        float shdFrac = (shadow < 0.5) ? 1.0 : 0.0;
                        float validN = 1.0;
                        for (int k = 0; k < 12; k++) {
                            vec2 guv = clamp(vUv + VOGEL_DISK[k] * radUv, vec2(0.001), vec2(0.999));
                            vec4 gm = texture(u_ShadowMask, guv);
                            float dd = centerMask.b - gm.b;
                            float dw = step(0.5, gm.g) * exp(-abs(dd) * 140.0);
                            vSumS += gm.r * dw;
                            vSumW += dw;
                            if (gm.g > 0.5) {
                                validN += 1.0;
                                if (gm.r < 0.5) shdFrac += 1.0;
                            }
                        }
                        if (wantGrad && vSumW > 0.001) {
                            shadow = mix(shadow, vSumS / vSumW, 0.82);
                            litMask = mix(1.0, shadow, u_DayFactor);
                        }
                        if (wantSmall && litMask < 0.55) {
                            float density = shdFrac / max(validN, 1.0);
                            effStrength *= mix(0.50, 1.0, smoothstep(0.42, 0.72, density));
                        }
                    }

                    // Soften sand & sandstone saturation by 25% normally so warm tinting never makes sand look neon/weird
                    float rawLuma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                    float sandWarmOrder = smoothstep(0.0, 0.035, color.r - color.g) * smoothstep(0.05, 0.14, color.g - color.b);
                    float sandNotRed = 1.0 - smoothstep(0.14, 0.24, color.r - color.g);
                    float sandBright = smoothstep(0.54, 0.66, rawLuma);
                    float sandMask = sandWarmOrder * sandNotRed * sandBright;
                    color = mix(color, mix(vec3(rawLuma), color, 0.75), sandMask);

                    // Saturated Painterly Warm-Sun / Rich-Shadow art style:
                    // Boost shadow chroma using u_ShadowSaturation so shaded areas stay vivid instead of grey
                    vec3 shaded = color * u_DynamicShadowTint * (1.0 - effStrength);
                    float shdLuma = dot(shaded, vec3(0.2126, 0.7152, 0.0722));
                    shaded = max(mix(vec3(shdLuma), shaded, u_ShadowSaturation), vec3(0.0));
                    float sunBoost = mix(1.0, u_SunlitBrightness, u_DayFactor * (1.0 - u_RainLevel * 0.7));
                    vec3 lit = color * u_DynamicLitTint * sunBoost;
                    // v1.3: Deterministic Light Priority (Anti Z-Fight): Shadow > Colored Glass > Sun (Dynamic Lights still mix!)
                    bool allowColored = (u_EnableLightPriority == 0) || (litMask >= 0.35);
                    if (allowColored && u_HasColoredSun == 1 && u_DayFactor > 0.05 && texture(u_ColoredSunTex, vUv).a > 0.01) {
                        vec3 csAcc = vec3(0.0);
                        float csA = 0.0;
                        float csW = 0.0;
                        for (int ci = 0; ci < 4; ci++) {
                            vec2 cuv = clamp(vUv + offsets[ci] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                            vec4 cm = texture(u_ShadowMask, cuv);
                            float cw = cm.g * exp(-abs(centerMask.b - cm.b) * 220.0);
                            vec4 cTap = texture(u_ColoredSunTex, cuv);
                            csAcc += cTap.rgb * (cTap.a * cw);
                            csA += cTap.a * cw;
                            csW += cw;
                        }
                        if (csW > 0.0001 && csA > 0.001) {
                            vec3 cTint = csAcc / csA;
                            float cBlend = clamp(csA / csW, 0.0, 1.0);
                            if (u_EnableLightPriority == 1) {
                                cBlend = smoothstep(0.12, 0.28, cBlend);
                            }
                            lit = mix(lit, lit * cTint, cBlend);
                        }
                    }
                    shadowWeight = (1.0 - litMask) * u_DayFactor;
                    color = mix(shaded, lit, litMask);

                    // Fast 4-tap golden bloom on sunlit areas (50% fewer texture reads!)
                    if (u_EnableBloom == 1 && u_DayFactor > 0.05) {
                        vec3 bAcc = vec3(0.0);
                        vec2 b1 = u_ScreenTexelSize * 2.2;
                        vec2 bOffs[4] = vec2[4](
                            vec2( b1.x,  b1.y), vec2(-b1.x,  b1.y), vec2( b1.x, -b1.y), vec2(-b1.x, -b1.y)
                        );
                        for (int bi = 0; bi < 4; bi++) {
                            vec2 buv = clamp(vUv + bOffs[bi], vec2(0.001), vec2(0.999));
                            vec4 bm = texture(u_ShadowMask, buv);
                            float tapLit = (bm.g > 0.5) ? smoothstep(0.35, 0.85, bm.r) : 0.25;
                            vec3 sc = texture(u_SceneColor, buv).rgb;
                            float lum = dot(sc, vec3(0.2126, 0.7152, 0.0722));
                            float hi = smoothstep(0.42, 0.92, lum);
                            bAcc += sc * (hi * tapLit);
                        }
                        float litBloomGate = mix(0.25, 1.0, litMask) * u_DayFactor * (1.0 - u_RainLevel * 0.65);
                        color += (bAcc * 0.25) * u_DynamicLitTint * (0.24 * litBloomGate);
                    }

                    // [BETA] Depth-aware 4-tap bilateral Dynamic Light upsample (eliminates blocky distant shapes!)
                    if (u_EnableDynamicLights == 1) {
                        vec3 dlAcc = vec3(0.0);
                        for (int di = 0; di < 4; di++) {
                            vec2 duv = clamp(vUv + offsets[di] * u_ShadowTexelSize, vec2(0.001), vec2(0.999));
                            dlAcc += texture(u_DynLightTex, duv).rgb * bilatW[di];
                        }
                        vec3 dlRgb = (sumW > 0.0001) ? (dlAcc / sumW) : texture(u_DynLightTex, vUv).rgb;
                        vec3 dynLight = min(dlRgb * 1.15, vec3(1.15));
                        float sunInView = u_DayFactor * adaptEnable;
                        float sunInViewDim = mix(1.0, 0.16, sunInView);
                        float pixelSunDim = mix(1.0, 0.35, litMask * u_DayFactor);
                        color += (color * 0.42 + vec3(0.035)) * dynLight * (sunInViewDim * pixelSunDim);
                    }

                    // Fancy: Rain wetness specular sheen on upward-facing ground surfaces (linear distance fade)
                    if (u_EnableWetSheen == 1 && u_RainLevel > 0.05) {
                        float sheen = centerMask.a * u_RainLevel * 0.16 * (1.0 - smoothstep(24.0, 56.0, linDist));
                        color = mix(color, u_DynamicHazeColor * 1.15, sheen);
                    }
                } else if (centerMask.g > 0.20) {
                    // Mutually exclusive non-stackable cloud shading: real-life upper-side & underside tinting
                    // driven purely by time, weather, biome, and Feel preset (no light calculation needed)
                    float topFrac = clamp(centerMask.a, 0.0, 1.0);
                    vec3 cloudTint = mix(u_CloudBottomTint, u_CloudTopTint, smoothstep(0.0, 1.0, topFrac));
                    color *= mix(vec3(1.0), cloudTint, clamp(u_CloudTintStrength, 0.0, 1.4));
                }

                if (u_EnableWaterReflect == 1) {
                    vec2 wUv = vUv;
                    if (u_EnableFancyWater == 1) {
                        float ripX = sin(vUv.y * 140.0 + u_TimeSec * 2.3) * 0.0014;
                        float ripY = cos(vUv.x * 110.0 - u_TimeSec * 1.9) * 0.0011;
                        wUv = clamp(vUv + vec2(ripX, ripY), vec2(0.002), vec2(0.998));
                    }
                    vec4 wRefl = texture(u_WaterReflectTex, wUv);
                    if (wRefl.a > 0.005) {
                        if (u_EnableReflectionBlur == 1) {
                            vec2 rb = vec2(0.0026, 0.0038);
                            vec4 b0 = texture(u_WaterReflectTex, clamp(wUv + vec2( rb.x,  0.0), vec2(0.001), vec2(0.999)));
                            vec4 b1 = texture(u_WaterReflectTex, clamp(wUv + vec2(-rb.x,  0.0), vec2(0.001), vec2(0.999)));
                            vec4 b2 = texture(u_WaterReflectTex, clamp(wUv + vec2( 0.0,  rb.y), vec2(0.001), vec2(0.999)));
                            vec4 b3 = texture(u_WaterReflectTex, clamp(wUv + vec2( 0.0, -rb.y), vec2(0.001), vec2(0.999)));
                            vec3 bSum = wRefl.rgb * wRefl.a + b0.rgb * b0.a + b1.rgb * b1.a + b2.rgb * b2.a + b3.rgb * b3.a;
                            float aSum = wRefl.a + b0.a + b1.a + b2.a + b3.a;
                            if (aSum > 0.01) {
                                wRefl.rgb = bSum / aSum;
                            }
                        }
                        color = mix(color, wRefl.rgb, clamp(wRefl.a, 0.0, 0.78));
                    }
                }
                if (u_EnableMetalReflect == 1 && centerMask.g > 0.85) {
                    vec3 mRefl = texture(u_MetalReflectTex, vUv).rgb;
                    color += mRefl * max(vec3(1.0) - color * 0.72, vec3(0.18));
                }

                // Fancy: Volumetric screen-space sun shafts (God Rays)
                if (u_EnableGodRays == 1 && u_SunVisible > 0.01 && u_RainLevel < 0.85) {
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

                // Subtle specular sky-glare bloom on ultra-bright sky/sun pixels (excludes clouds so cloud tint never stacks)
                if (u_EnableBloom == 1 && centerMask.g <= 0.20) {
                    vec2 bStep = u_ScreenTexelSize * 2.0;
                    vec3 bAcc = max(texture(u_SceneColor, clamp(vUv + bStep, vec2(0.001), vec2(0.999))).rgb - vec3(0.86), vec3(0.0))
                              + max(texture(u_SceneColor, clamp(vUv - bStep, vec2(0.001), vec2(0.999))).rgb - vec3(0.86), vec3(0.0));
                    color += bAcc * 0.12;
                }

                // Cheap toggleable Emissive & Solar Glow (torches, lanterns, glowing ores, lava, and the sun)
                if (u_EnableEmissiveGlow == 1) {
                    vec2 gInner = u_ScreenTexelSize * 2.2;
                    vec2 gOuter = u_ScreenTexelSize * 5.5;
                    vec2 gOffs[8] = vec2[8](
                        vec2( gInner.x,  0.0), vec2(-gInner.x,  0.0), vec2(0.0,  gInner.y), vec2(0.0, -gInner.y),
                        vec2( gOuter.x,  gOuter.y), vec2(-gOuter.x,  gOuter.y), vec2( gOuter.x, -gOuter.y), vec2(-gOuter.x, -gOuter.y)
                    );
                    vec3 glowAcc = vec3(0.0);
                    for (int gi = 0; gi < 8; gi++) {
                        vec2 guv = clamp(vUv + gOffs[gi], vec2(0.001), vec2(0.999));
                        vec4 gm = texture(u_ShadowMask, guv);
                        if (gm.g < 0.5) continue; // Only glow terrain/blocks (torches, ores, lava, lanterns), never clouds/sky
                        vec3 gc = texture(u_SceneColor, guv).rgb;
                        float gMax = max(gc.r, max(gc.g, gc.b));
                        float gMin = min(gc.r, min(gc.g, gc.b));
                        float gChroma = gMax - gMin;
                        float gLuma = dot(gc, vec3(0.2126, 0.7152, 0.0722));
                        // Extracts bright torches/lanterns/lava AND vivid glowing ores/amethyst/redstone
                        float hotEmit = smoothstep(0.76, 0.98, gLuma);
                        float coloredEmit = smoothstep(0.46, 0.85, gMax) * smoothstep(0.32, 0.62, gChroma);
                        float w = (gi < 4) ? 0.16 : 0.09;
                        glowAcc += gc * max(hotEmit, coloredEmit * 0.85) * w;
                    }
                    // Stronger in dark/night/caves, subtle in direct daylight so sunlit stone never glows
                    float darkBoost = mix(1.0, 0.42, u_DayFactor * u_SkyAdapt);
                    color += glowAcc * (0.68 * darkBoost);

                    // Soft radial glow halo around the sun (only when sun is visible on screen)
                    if (u_SunVisible > 0.01 && u_RainLevel < 0.80) {
                        float dSun = length((vUv - u_SunScreenPos) * vec2(1.0, 0.65));
                        float sunHalo = exp(-dSun * 8.5) * u_SunVisible * (1.0 - u_RainLevel);
                        // Gate softly so solid blocks in front of the sun don't get washed out
                        float haloGate = (centerMask.g <= 0.20) ? 1.0 : ((centerMask.g < 0.5) ? 0.45 : 0.18);
                        color += u_DynamicLitTint * (sunHalo * 0.28 * haloGate);
                    }
                }

                // v1.6: Far-only atmospheric haze anchored to actual linear fogDistanceChunks (78%..98%)!
                if (u_EnableAtmoHaze == 1 && centerMask.g > 0.5) {
                    float distFactor = smoothstep(u_FogDistanceBlocks * 0.78, u_FogDistanceBlocks * 0.98, linDist);
                    float hazeAmt = (0.14 + u_RainLevel * 0.16) * distFactor;
                    color = mix(color, u_DynamicHazeColor, hazeAmt);
                }

                color *= u_AmbientBrightness * u_Exposure;
                color = mix(color, max((color - 0.5) * u_Contrast + 0.5, vec3(0.0)), 0.65);

                if (u_EnableAces == 1) {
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
                float satAmount = clamp(mix(1.0, u_Saturation, 0.85) + u_Vibrance * 0.55 * (1.0 - (maxC - minC)) + shadowWeight * 0.18, 0.90, 1.60);
                color = mix(vec3(luma), color, satAmount);

                if (u_EnableVignette == 1) {
                    vec2 vc = vUv - vec2(0.5);
                    float vig = 1.0 - dot(vc, vc) * 0.55;
                    color *= clamp(vig, 0.72, 1.0);
                }

                // Debug Voxelization / Locked Frustum visual overlay
                if (u_DebugOverlayMode == 1 && centerMask.g > 0.5 && centerMask.a > 0.05) {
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
    private int waterReflectFbo = 0;
    private int waterReflectTex = 0;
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

    public void ensureInitialized(int width, int height, int downscale, int waterReflW) {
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

        int rw = Math.max(96, Math.min(512, waterReflW));
        int rh = Math.max(64, rw / 2);
        if (waterReflectFbo == 0 || rw != cachedWaterW || rh != cachedWaterH) {
            if (waterReflectFbo != 0) GL30.glDeleteFramebuffers(waterReflectFbo);
            if (waterReflectTex != 0) GL11.glDeleteTextures(waterReflectTex);
            waterReflectTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterReflectTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, rw, rh, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            waterReflectFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, waterReflectFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                    GL11.GL_TEXTURE_2D, waterReflectTex, 0);
            GL11.glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            cachedWaterW = rw;
            cachedWaterH = rh;
        }

        // metalReflectFbo is allocated dynamically at shadow resolution (sw x sh) below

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

            if (metalReflectFbo != 0) GL30.glDeleteFramebuffers(metalReflectFbo);
            if (metalReflectTex != 0) GL11.glDeleteTextures(metalReflectTex);
            metalReflectTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, metalReflectTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, sw, sh, 0,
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
    public int getWaterReflectFbo() { return waterReflectFbo; }
    public int getWaterReflectTex() { return waterReflectTex; }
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
        if (waterReflectFbo != 0) { GL30.glDeleteFramebuffers(waterReflectFbo); waterReflectFbo = 0; }
        if (waterReflectTex != 0) { GL11.glDeleteTextures(waterReflectTex); waterReflectTex = 0; }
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
