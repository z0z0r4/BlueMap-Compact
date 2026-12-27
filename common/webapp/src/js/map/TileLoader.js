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
import {RevalidatingFileLoader} from "../util/RevalidatingFileLoader";

const RANDOM_OFFSET_FLAG = 0x10;
const SUNLIGHT_MASK = 0x0f;

function hashToFloat(bx, bz, seed) {
    const x = BigInt(bx);
    const z = BigInt(bz);
    const s = BigInt(seed);
    const hash = BigInt.asIntN(64, (x * 73428767n) ^ (z * 4382893n) ^ (s * 457n));
    const mixed = BigInt.asIntN(64, hash * BigInt.asIntN(64, hash + 456149n));
    return Number(mixed & 0x00ffffffn) / 0x01000000;
}

function applyRandomOffsets(geometry, anchorX, anchorZ) {
    const sunlightAttr = geometry.getAttribute('sunlight');
    const positionAttr = geometry.getAttribute('position');
    if (!sunlightAttr || !positionAttr || geometry.index) return;

    const sl = sunlightAttr.array;
    const pos = positionAttr.array;
    let modified = false;

    for (let i = 0; i + 2 < sl.length; i += 3) {
        if ((sl[i] & RANDOM_OFFSET_FLAG) === 0 &&
            (sl[i + 1] & RANDOM_OFFSET_FLAG) === 0 &&
            (sl[i + 2] & RANDOM_OFFSET_FLAG) === 0) {
            continue;
        }

        sl[i] &= SUNLIGHT_MASK;
        sl[i + 1] &= SUNLIGHT_MASK;
        sl[i + 2] &= SUNLIGHT_MASK;

        const p0 = i * 3, p1 = (i + 1) * 3, p2 = (i + 2) * 3;
        const cx = (pos[p0] + pos[p1] + pos[p2]) / 3;
        const cz = (pos[p0 + 2] + pos[p1 + 2] + pos[p2 + 2]) / 3;
        const bx = Math.floor(cx + anchorX);
        const bz = Math.floor(cz + anchorZ);

        const dx = (hashToFloat(bx, bz, 123984) - 0.5) * 0.75;
        const dz = (hashToFloat(bx, bz, 345542) - 0.5) * 0.75;

        pos[p0] += dx; pos[p0 + 2] += dz;
        pos[p1] += dx; pos[p1 + 2] += dz;
        pos[p2] += dx; pos[p2 + 2] += dz;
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

        this.bufferGeometryLoader = new PRBMLoader();
    }

    load = (tileX, tileZ, cancelCheck = () => false, force = false) => {
        let tileUrl = this.tilePath + pathFromCoords(tileX, tileZ) + '.prbm';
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

                        let geometry = this.bufferGeometryLoader.parse(data);

                        let tileSize = this.tileSettings.tileSize;
                        let translate = this.tileSettings.translate;
                        let scale = this.tileSettings.scale;
                        let anchorX = tileX * tileSize.x + translate.x;
                        let anchorZ = tileZ * tileSize.z + translate.z;
                        applyRandomOffsets(geometry, anchorX, anchorZ);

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
