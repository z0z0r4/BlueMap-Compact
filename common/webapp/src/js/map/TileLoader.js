/*
 * This file is part of BlueMap, licensed under the MIT License (MIT).
 *
 * Copyright (c) Blue (Lukas Rieger) <https://bluecolored.de>
 * Copyright (c) contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
import {pathFromCoords} from "../util/Utils";
import {BufferGeometryLoader, Mesh, Material} from "three";
import {PRBMLoader} from "./hires/PRBMLoader";
import {BMTLoader} from "./hires/BMTLoader";
import {RevalidatingFileLoader} from "../util/RevalidatingFileLoader";

const RANDOM_OFFSET_FLAG = 0x10;
const SUNLIGHT_MASK = 0x0f;

function hashToFloat(bx, bz, seed) {
    const h = (Math.imul(bx | 0, 73428767) ^ Math.imul(bz | 0, 4382893) ^ Math.imul(seed | 0, 457)) | 0;
    return (Math.imul(h, (h + 456149) | 0) & 0x00ffffff) / 16777216.0;
}

function applyRandomOffsets(geometry, anchorX, anchorZ) {
    const sunlightAttr = geometry.getAttribute('sunlight');
    const positionAttr = geometry.getAttribute('position');
    if (!sunlightAttr || !positionAttr) return;

    const sl = sunlightAttr.array;
    const pos = positionAttr.array;
    // PRBM v2 uses implicit per-quad indexing (4 verts/quad); PRBM v1 uses 3 verts/tri.
    const stride = geometry.index !== null ? 4 : 3;
    let modified = false;

    for (let i = 0; i + stride - 1 < sl.length; i += stride) {
        let hasFlag = false;
        for (let v = 0; v < stride; v++) {
            if ((sl[i + v] & RANDOM_OFFSET_FLAG) !== 0) {
                hasFlag = true;
                break;
            }
        }
        if (!hasFlag) continue;

        let cx = 0, cz = 0;
        for (let v = 0; v < stride; v++) {
            sl[i + v] &= SUNLIGHT_MASK;
            const p = (i + v) * 3;
            cx += pos[p];
            cz += pos[p + 2];
        }
        const bx = Math.floor(cx / stride + anchorX);
        const bz = Math.floor(cz / stride + anchorZ);

        const dx = (hashToFloat(bx, bz, 123984) - 0.5) * 0.75;
        const dz = (hashToFloat(bx, bz, 345542) - 0.5) * 0.75;

        for (let v = 0; v < stride; v++) {
            const p = (i + v) * 3;
            pos[p] += dx;
            pos[p + 2] += dz;
        }
        modified = true;
    }

    if (modified) {
        sunlightAttr.needsUpdate = true;
        positionAttr.needsUpdate = true;
    }
}

export class TileLoader {

    /**
     * @param tilePath {string}
     * @param material {Material | Material[]}
     * @param tileSettings {{
     *      tileSize: {x: number, z: number},
     *	    scale: {x: number, z: number},
     *      translate: {x: number, z: number}
     * }}
     * @param loadBlocker {function: Promise}
     * @param revalidatedUrls {Set<string> | undefined}
     * @param clientDecompression {boolean}
     */
    constructor(tilePath, material, tileSettings, loadBlocker = () => Promise.resolve(), revalidatedUrls, clientDecompression) {
        Object.defineProperty( this, 'isTileLoader', { value: true } );

        this.tilePath = tilePath;
        this.material = material;
        this.tileSettings = tileSettings;

        this.revalidatedUrls = revalidatedUrls;

        this.loadBlocker = loadBlocker;

        this.fileLoader = new RevalidatingFileLoader();
        this.fileLoader.setResponseType('arraybuffer');
        this.fileLoader.setRevalidatedUrls(this.revalidatedUrls);
        this.fileLoader.setClientDecompression(clientDecompression);
        this.clientDecompression = clientDecompression;

        this.hiresFormat = (tileSettings && tileSettings.format) ? tileSettings.format : "prbm";
        this.bufferGeometryLoader = this.hiresFormat === "bmt" ? new BMTLoader() : new PRBMLoader();
    }

    load = (tileX, tileZ, cancelCheck = () => false, force = false) => {
        let ext = this.hiresFormat === "bmt" ? ".bmt" : ".prbm";
        let tileUrl = this.tilePath + pathFromCoords(tileX, tileZ) + ext;
        if (this.clientDecompression) {
            tileUrl += '.gz';
        }

        return new Promise((resolve, reject) => {
            let revalidatedUrls = this.revalidatedUrls;
            if (force) {
                // always revalidate forced loads, even if no revalidation is active (revalidatedUrls is undefined)
                revalidatedUrls ??= new Set();
                revalidatedUrls.delete(tileUrl);
            }
            this.fileLoader.setRevalidatedUrls(revalidatedUrls);
            this.fileLoader.load(tileUrl,
                async data => {
                    try {
                        await this.loadBlocker();
                        if (cancelCheck()){
                            reject({status: "cancelled"});
                            return;
                        }

                        let tileSize = this.tileSettings.tileSize;
                        let translate = this.tileSettings.translate;
                        let scale = this.tileSettings.scale;
                        let anchorX = tileX * tileSize.x + translate.x;
                        let anchorZ = tileZ * tileSize.z + translate.z;

                        let geometry = this.hiresFormat === "bmt"
                            ? await this.bufferGeometryLoader.parseAsync(data, 0, anchorX, anchorZ, tileSize.x, tileSize.z)
                            : this.bufferGeometryLoader.parse(data);
                        if (cancelCheck()){
                            geometry.dispose();
                            reject({status: "cancelled"});
                            return;
                        }

                        let object = new Mesh(geometry, this.material);
                        object.position.set(anchorX, 0, anchorZ);
                        object.scale.set(scale.x, 1, scale.z);

                        object.userData.tileUrl = tileUrl;
                        object.userData.tileType = "hires";

                        object.updateMatrixWorld(true);

                        resolve(object);
                    } catch (error) {
                        console.warn(`Failed to load hires tile '${tileUrl}':`, error);
                        reject(error);
                    }
                },
                () => {},
                reject
            );
        });
    }

}
