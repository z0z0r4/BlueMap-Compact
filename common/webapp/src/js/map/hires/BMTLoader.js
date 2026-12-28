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

import {
    DefaultLoadingManager,
    FileLoader,
    BufferGeometry,
    BufferAttribute,
    FloatType
} from "three";
import BMTWorker from "./BMTWorker?worker&inline";
import { decodeBmtArrays } from "./BMTDecode";
export { decodeBmtArrays };

"use strict";

// Shared Web Worker pool for off-main-thread BMT decoding (Step 1).
let bmtWorkerPool = null;
let bmtWorkerPoolFailed = false;
let bmtNextJobId = 1;

function getBmtWorkerPool() {
    if ( bmtWorkerPoolFailed ) return null;
    if ( bmtWorkerPool !== null ) return bmtWorkerPool;
    if ( typeof Worker === "undefined" ) {
        bmtWorkerPoolFailed = true;
        return null;
    }
    try {
        const hc = ( typeof navigator !== "undefined" && navigator.hardwareConcurrency ) ? navigator.hardwareConcurrency : 0;
        const poolSize = Math.min( 4, Math.max( 2, hc ? ( hc >> 1 ) : 4 ) );
        const pool = [];
        for ( let i = 0; i < poolSize; i ++ ) {
            const worker = new BMTWorker();
            const slot = { worker, inFlight: 0, pending: new Map() };
            worker.onmessage = ( event ) => {
                const msg = event.data;
                const job = slot.pending.get( msg.id );
                if ( ! job ) return;
                slot.pending.delete( msg.id );
                slot.inFlight --;
                if ( msg.ok ) {
                    job.resolve( msg.arrays );
                } else {
                    job.reject( new Error( msg.error || "BMT worker decode failed" ) );
                }
            };
            worker.onerror = ( err ) => {
                const failure = err instanceof Error ? err : new Error( err && err.message ? err.message : "BMT worker error" );
                for ( const job of slot.pending.values() ) {
                    job.reject( failure );
                }
                slot.pending.clear();
                slot.inFlight = 0;
            };
            pool.push( slot );
        }
        bmtWorkerPool = pool;
        return pool;
    } catch ( _err ) {
        bmtWorkerPoolFailed = true;
        return null;
    }
}

function buildGeometryFromArrays( arrays ) {
    const geometry = new BufferGeometry();
    const attrs = [
        ['position',   arrays.posOut, 3, false],
        ['normal',     arrays.nrmOut, 3, true],
        ['color',      arrays.colOut, 3, true],
        ['uv',         arrays.uvOut,  2, false],
        ['ao',         arrays.aoOut,  1, true],
        ['blocklight', arrays.blOut,  1, false],
        ['sunlight',   arrays.slOut,  1, false],
    ];
    for ( const [name, arr, card, norm] of attrs ) {
        const ba = new BufferAttribute( arr, card, norm );
        ba.gpuType = FloatType;
        geometry.setAttribute( name, ba );
    }
    if ( arrays.totalQuads > 0 ) {
        geometry.setIndex( new BufferAttribute( getImplicitQuadIndices( arrays.totalQuads, arrays.vertCount > 65535 ), 1 ) );
    }
    geometry.groups = arrays.groups;
    if ( arrays.heightMap ) {
        geometry.userData = geometry.userData || {};
        geometry.userData.heightMap = {
            data: arrays.heightMap,
            width: arrays.heightMapWidth,
            height: arrays.heightMapHeight,
        };
    }
    return geometry;
}

let sharedQuadIndices16 = new Uint16Array(0);
let sharedQuadIndices32 = new Uint32Array(0);

export function getImplicitQuadIndices( quadCount, use32Bit ) {
    const needed = quadCount * 6;
    if ( use32Bit ) {
        if ( sharedQuadIndices32.length < needed ) {
            const newQuads = Math.max( quadCount, Math.ceil( sharedQuadIndices32.length / 6 ) * 2, 1024 );
            sharedQuadIndices32 = new Uint32Array( newQuads * 6 );
            for ( let q = 0, v = 0, o = 0; q < newQuads; q ++, v += 4, o += 6 ) {
                sharedQuadIndices32[ o ]     = v;
                sharedQuadIndices32[ o + 1 ] = v + 1;
                sharedQuadIndices32[ o + 2 ] = v + 2;
                sharedQuadIndices32[ o + 3 ] = v;
                sharedQuadIndices32[ o + 4 ] = v + 2;
                sharedQuadIndices32[ o + 5 ] = v + 3;
            }
        }
        return sharedQuadIndices32.subarray( 0, needed );
    } else {
        if ( sharedQuadIndices16.length < needed ) {
            const newQuads = Math.min( 16384, Math.max( quadCount, Math.ceil( sharedQuadIndices16.length / 6 ) * 2, 1024 ) );
            sharedQuadIndices16 = new Uint16Array( newQuads * 6 );
            for ( let q = 0, v = 0, o = 0; q < newQuads; q ++, v += 4, o += 6 ) {
                sharedQuadIndices16[ o ]     = v;
                sharedQuadIndices16[ o + 1 ] = v + 1;
                sharedQuadIndices16[ o + 2 ] = v + 2;
                sharedQuadIndices16[ o + 3 ] = v;
                sharedQuadIndices16[ o + 4 ] = v + 2;
                sharedQuadIndices16[ o + 5 ] = v + 3;
            }
        }
        return sharedQuadIndices16.subarray( 0, needed );
    }
}

export class BMTLoader {

    constructor ( manager ) {
        this.manager = ( manager !== undefined ) ? manager : DefaultLoadingManager;
    }

    load ( url, onLoad, onProgress, onError ) {
        const loader = new FileLoader( this.manager );
        loader.setPath( this.path );
        loader.setResponseType( 'arraybuffer' );
        loader.load( url, ( arrayBuffer ) => {
            onLoad( this.parse( arrayBuffer ) );
        }, onProgress, onError );
    }

    setPath ( value ) {
        this.path = value;
        return this;
    }

    parse ( arrayBuffer, offset, anchorX, anchorZ, tileSizeX, tileSizeZ ) {
        const arrays = decodeBmtArrays( arrayBuffer, offset || 0, anchorX, anchorZ, tileSizeX, tileSizeZ );
        return buildGeometryFromArrays( arrays );
    }

    parseAsync ( arrayBuffer, offset, anchorX, anchorZ, tileSizeX, tileSizeZ ) {
        const pool = getBmtWorkerPool();
        if ( ! pool ) {
            try {
                return Promise.resolve( this.parse( arrayBuffer, offset, anchorX, anchorZ, tileSizeX, tileSizeZ ) );
            } catch ( err ) {
                return Promise.reject( err );
            }
        }
        // Pick worker with fewest in-flight jobs so fast small tiles do not wait behind large ones.
        let chosen = pool[ 0 ];
        for ( let i = 1; i < pool.length; i ++ ) {
            if ( pool[ i ].inFlight < chosen.inFlight ) {
                chosen = pool[ i ];
            }
        }
        const id = bmtNextJobId ++;
        chosen.inFlight ++;
        return new Promise( ( resolve, reject ) => {
            chosen.pending.set( id, { resolve, reject } );
            // Intentionally do NOT transfer input arrayBuffer so THREE.Cache retains it for revisits.
            chosen.worker.postMessage( {
                id,
                buffer: arrayBuffer,
                offset: offset || 0,
                anchorX,
                anchorZ,
                tileSizeX,
                tileSizeZ,
            } );
        } ).then( buildGeometryFromArrays );
    }

}

