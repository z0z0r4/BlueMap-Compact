/*
 * This file is part of BlueMap, licensed under the MIT License (MIT).
 *
 * Copyright (c) Blue (Lukas Rieger) <https://bluecolored.de>
 * Copyright (c) Kevin Chapelier <https://github.com/kchapelier>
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
 *
 * Adapted version of PRWM by Kevin Chapelier
 * See https://github.com/kchapelier/PRWM for more informations about this file format
 */

import {
    DefaultLoadingManager,
    BufferGeometry,
    BufferAttribute,
    FloatType
} from "three"

"use strict";

let bigEndianPlatform = null;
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

/**
 * Check if the endianness of the platform is big-endian (most significant bit first)
 * @returns {boolean} True if big-endian, false if little-endian
 */
function isBigEndianPlatform() {
    if ( bigEndianPlatform === null ) {
        let buffer = new ArrayBuffer( 2 ),
            uint8Array = new Uint8Array( buffer ),
            uint16Array = new Uint16Array( buffer );

        uint8Array[ 0 ] = 0xAA; // set first byte
        uint8Array[ 1 ] = 0xBB; // set second byte
        bigEndianPlatform = ( uint16Array[ 0 ] === 0xAABB );
    }

    return bigEndianPlatform;
}

// match the values defined in the spec to the TypedArray types
let InvertedEncodingTypes = [
    null,
    Float32Array,
    null,
    Int8Array,
    Int16Array,
    null,
    Int32Array,
    Uint8Array,
    Uint16Array,
    null,
    Uint32Array
];

// define the method to use on a DataView, corresponding the TypedArray type
let getMethods = {
    Uint16Array: 'getUint16',
    Uint32Array: 'getUint32',
    Int16Array: 'getInt16',
    Int32Array: 'getInt32',
    Float32Array: 'getFloat32',
    Float64Array: 'getFloat64'
};

function copyFromBuffer( sourceArrayBuffer, viewType, position, length, fromBigEndian ) {
    let bytesPerElement = viewType.BYTES_PER_ELEMENT,
        result;

    if ( fromBigEndian === isBigEndianPlatform() || bytesPerElement === 1 ) {
        result = new viewType( sourceArrayBuffer, position, length );
    } else {
        console.debug("PRWM file has opposite encoding, loading will be slow...");

        let readView = new DataView( sourceArrayBuffer, position, length * bytesPerElement ),
            getMethod = getMethods[ viewType.name ],
            littleEndian = ! fromBigEndian,
            i = 0;

        result = new viewType( length );

        for ( ; i < length; i ++ ) {
            result[ i ] = readView[ getMethod ]( i * bytesPerElement, littleEndian );
        }
    }

    return result;
}

/**
 * @param buffer {ArrayBuffer}
 * @param offset {number}
 */
function decodePrwm( buffer, offset ) {
    offset = offset || 0;

    let array = new Uint8Array( buffer, offset ),
        version = array[ 0 ],
        flags = array[ 1 ],
        indexedGeometry = !! ( flags >> 7 & 0x01 ),
        indicesType = flags >> 6 & 0x01,
        bigEndian = ( flags >> 5 & 0x01 ) === 1,
        attributesNumber = flags & 0x1F,
        valuesNumber = 0,
        indicesNumber = 0;

    if ( bigEndian ) {
        valuesNumber = ( array[ 2 ] << 16 ) + ( array[ 3 ] << 8 ) + array[ 4 ];
        indicesNumber = ( array[ 5 ] << 16 ) + ( array[ 6 ] << 8 ) + array[ 7 ];
    } else {
        valuesNumber = array[ 2 ] + ( array[ 3 ] << 8 ) + ( array[ 4 ] << 16 );
        indicesNumber = array[ 5 ] + ( array[ 6 ] << 8 ) + ( array[ 7 ] << 16 );
    }

    /** PRELIMINARY CHECKS **/

    if ( offset / 4 % 1 !== 0 ) {
        throw new Error( 'PRWM decoder: Offset should be a multiple of 4, received ' + offset );
    }

    if ( version === 0 ) {
        throw new Error( 'PRWM decoder: Invalid format version: 0' );
    } else if ( version !== 1 && version !== 2 ) {
        throw new Error( 'PRWM decoder: Unsupported format version: ' + version );
    }

    if ( ! indexedGeometry ) {
        if ( indicesType !== 0 ) {
            throw new Error( 'PRWM decoder: Indices type must be set to 0 for non-indexed geometries' );
        } else if ( indicesNumber !== 0 ) {
            throw new Error( 'PRWM decoder: Number of indices must be set to 0 for non-indexed geometries' );
        }
    }

    /** PARSING **/

    let pos = 8;

    let attributes = {},
        attributeName,
        char,
        attributeType,
        cardinality,
        encodingType,
        normalized,
        arrayType,
        values,
        indices,
        groups,
        next,
        i;

    for ( i = 0; i < attributesNumber; i ++ ) {
        attributeName = '';

        while ( pos < array.length ) {
            char = array[ pos ];
            pos ++;

            if ( char === 0 ) {
                break;
            } else {
                attributeName += String.fromCharCode( char );
            }
        }

        flags = array[ pos ];

        attributeType = flags >> 7 & 0x01;
        normalized = flags >> 6 & 0x01;
        cardinality = ( flags >> 4 & 0x03 ) + 1;
        encodingType = flags & 0x0F;
        arrayType = InvertedEncodingTypes[ encodingType ];

        pos ++;

        // padding to next multiple of 4
        pos = Math.ceil( pos / 4 ) * 4;

        values = copyFromBuffer( buffer, arrayType, pos + offset, cardinality * valuesNumber, bigEndian );

        pos += arrayType.BYTES_PER_ELEMENT * cardinality * valuesNumber;

        attributes[ attributeName ] = {
            type: attributeType,
            cardinality: cardinality,
            values: values,
            normalized: normalized === 1
        };
    }

    indices = null;
    if ( indexedGeometry ) {
        pos = Math.ceil( pos / 4 ) * 4;
        indices = copyFromBuffer(
            buffer,
            indicesType === 1 ? Uint32Array : Uint16Array,
            pos + offset,
            indicesNumber,
            bigEndian
        );
    }

    // read groups
    groups = [];
    pos = Math.ceil( pos / 4 ) * 4;
    while ( pos < array.length ) {
        next = read4ByteInt(array, pos);
        if (next === -1) {
            pos += 4;
            break;
        }
        groups.push({
            materialIndex:  next,
            start:          read4ByteInt(array, pos + 4),
            count:          read4ByteInt(array, pos + 8)
        });
        pos += 12;
    }

    return {
        version: version,
        attributes: attributes,
        indices: indices,
        groups: groups
    };
}

function read4ByteInt(array, pos) {
    return array[pos] |
        array[pos + 1] << 8 |
        array[pos + 2] << 16 |
        array[pos + 3] << 24;
}

export class PRBMLoader {

    constructor ( manager ) {
        this.manager = ( manager !== undefined ) ? manager : DefaultLoadingManager;
    }

    load ( url, onLoad, onProgress, onError ) {
        let scope = this;

        url = url.replace( /\*/g, isBigEndianPlatform() ? 'be' : 'le' );

        let loader = new FileLoader( scope.manager );
        loader.setPath( scope.path );
        loader.setResponseType( 'arraybuffer' );

        loader.load( url, function ( arrayBuffer ) {
            onLoad( scope.parse( arrayBuffer ) );
        }, onProgress, onError );
    }

    setPath ( value ) {
        this.path = value;
        return this;
    }

    parse ( arrayBuffer, offset, anchorX, anchorZ ) {
        const startOffset = offset || 0;
        const version = new Uint8Array( arrayBuffer, startOffset, 1 )[ 0 ];
        if ( version === 4 ) {
            return decodePrbmV4( arrayBuffer, startOffset, anchorX, anchorZ );
        }
        let data = decodePrwm( arrayBuffer, offset ),
            attributesKey = Object.keys( data.attributes ),
            bufferGeometry = new BufferGeometry(),
            attribute,
            bufferAttribute,
            i;

        for ( i = 0; i < attributesKey.length; i ++ ) {
            attribute = data.attributes[ attributesKey[ i ] ];
            bufferAttribute = new BufferAttribute( attribute.values, attribute.cardinality, attribute.normalized );
            bufferAttribute.gpuType = FloatType;
            bufferGeometry.setAttribute( attributesKey[ i ], bufferAttribute );
        }

        if ( data.indices !== null ) {
            bufferGeometry.setIndex( new BufferAttribute( data.indices, 1 ) );
        } else if ( data.version === 2 ) {
            const posAttr = bufferGeometry.getAttribute( 'position' );
            const vertCount = posAttr ? posAttr.count : 0;
            const quadCount = Math.floor( vertCount / 4 );
            if ( quadCount > 0 ) {
                bufferGeometry.setIndex( new BufferAttribute( getImplicitQuadIndices( quadCount, vertCount > 65535 ), 1 ) );
            }
        }

        bufferGeometry.groups = data.groups;

        return bufferGeometry;
    }

    isBigEndianPlatform () {
        return isBigEndianPlatform();
    }

}
const V3_AXIS_MAP = [
    [0, 2, 1], // +X
    [0, 2, 1], // -X
    [1, 0, 2], // +Y
    [1, 0, 2], // -Y
    [2, 0, 1], // +Z
    [2, 0, 1], // -Z
];

const V3_DIR_NORMALS = [
    [127, 0, 0],
    [-127, 0, 0],
    [0, 127, 0],
    [0, -127, 0],
    [0, 0, 127],
    [0, 0, -127],
];

const V3_DIR_CORNERS = [
    [[0, 0], [0, 1], [1, 1], [1, 0]],
    [[0, 0], [1, 0], [1, 1], [0, 1]],
    [[0, 0], [0, 1], [1, 1], [1, 0]],
    [[0, 0], [1, 0], [1, 1], [0, 1]],
    [[0, 0], [1, 0], [1, 1], [0, 1]],
    [[0, 0], [0, 1], [1, 1], [1, 0]],
];

const V3_UV_MAPS_8 = [
    [[0, 0], [0, 1], [1, 1], [1, 0]],
    [[0, 1], [1, 1], [1, 0], [0, 0]],
    [[1, 1], [1, 0], [0, 0], [0, 1]],
    [[1, 0], [0, 0], [0, 1], [1, 1]],
    [[0, 0], [1, 0], [1, 1], [0, 1]],
    [[1, 0], [1, 1], [0, 1], [0, 0]],
    [[1, 1], [0, 1], [0, 0], [1, 0]],
    [[0, 1], [0, 0], [1, 0], [1, 1]],
];

const V3_AO_LEVELS = [63, 127, 191, 255];

function hashToFloat32( bx, bz, seed ) {
    const h = ( Math.imul( bx | 0, 73428767 ) ^ Math.imul( bz | 0, 4382893 ) ^ Math.imul( seed | 0, 457 ) ) | 0;
    return ( Math.imul( h, ( h + 456149 ) | 0 ) & 0x00ffffff ) / 16777216.0;
}

const V4_LIGHT_LUT = [ 0, 2, 4, 6, 8, 10, 12, 15 ];

function variantYRotStep( wx, wy, wz ) {
    const h = ( Math.imul( wx | 0, 73438747 ) ^ Math.imul( wy | 0, 9357269 ) ^ Math.imul( wz | 0, 4335792 ) ) | 0;
    const f = ( Math.imul( h, ( h + 456149 ) | 0 ) & 0x00ffffff ) / 16777216.0;
    let sel = f * 4.0;
    for ( let i = 0; i < 4; i ++ ) {
        sel -= 1.0;
        if ( sel <= 0.0 ) return i;
    }
    return 3;
}

function decodePrbmV4( buffer, offset, anchorX, anchorZ ) {
    const arrays = decodePrbmV4Arrays( buffer, offset, anchorX, anchorZ );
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
    return geometry;
}

export function decodePrbmV4Arrays( buffer, offset, anchorX, anchorZ ) {
    const applyOffsets = ( anchorX !== undefined && anchorZ !== undefined );
    const u8 = new Uint8Array( buffer, offset );
    const dv = new DataView( buffer, offset );
    let p = 0;

    function readUVarint() {
        let v = 0, shift = 0;
        while ( true ) {
            const b = u8[ p ++ ];
            v |= ( b & 0x7F ) << shift;
            if ( ( b & 0x80 ) === 0 ) return v >>> 0;
            shift += 7;
        }
    }

    // --- Header (16 bytes) ---
    p ++; // version = 4
    const modeFlags = u8[ p ++ ];
    const clientAO = ( modeFlags & 0x01 ) !== 0;
    const compactLC = ( modeFlags & 0x02 ) !== 0;
    const compactTmpl = ( modeFlags & 0x04 ) !== 0;
    const palCount = dv.getUint16( p, true ); p += 2;
    const totalQuads = dv.getUint32( p, true ); p += 4;
    const voxelCount = dv.getUint32( p, true ); p += 4;
    const sigCount = dv.getUint32( p, true ); p += 4;

    // --- Palette ---
    const palR = new Uint8Array( palCount );
    const palG = new Uint8Array( palCount );
    const palB = new Uint8Array( palCount );
    palR[ 0 ] = 255; palG[ 0 ] = 255; palB[ 0 ] = 255;
    for ( let i = 1; i < palCount; i ++ ) {
        palR[ i ] = u8[ p ++ ];
        palG[ i ] = u8[ p ++ ];
        palB[ i ] = u8[ p ++ ];
    }

    // --- Escape Templates ---
    const tmplCount = dv.getUint32( p, true ); p += 4;
    let tFlags = null, tMat = null, tmplPos = null, tmplUv = null, tmplNrm = null;
    if ( tmplCount > 0 ) {
        tFlags = u8.subarray( p, p + tmplCount ); p += tmplCount;
        tMat = new Int32Array( buffer.slice( offset + p, offset + p + tmplCount * 4 ) ); p += tmplCount * 4;
        if ( compactTmpl ) {
            const tpQ = new Int16Array( buffer.slice( offset + p, offset + p + tmplCount * 24 ) ); p += tmplCount * 24;
            tmplPos = new Float32Array( tmplCount * 12 );
            for ( let i = 0; i < tpQ.length; i ++ ) tmplPos[ i ] = tpQ[ i ] * ( 1.0 / 256.0 );
            const tuQ = new Int16Array( buffer.slice( offset + p, offset + p + tmplCount * 16 ) ); p += tmplCount * 16;
            tmplUv = new Float32Array( tmplCount * 8 );
            for ( let i = 0; i < tuQ.length; i ++ ) tmplUv[ i ] = tuQ[ i ] * ( 1.0 / 4096.0 );
        } else {
            tmplPos = new Float32Array( buffer.slice( offset + p, offset + p + tmplCount * 48 ) ); p += tmplCount * 48;
            tmplUv = new Float32Array( buffer.slice( offset + p, offset + p + tmplCount * 32 ) ); p += tmplCount * 32;
        }
        const expNrmCount = dv.getUint32( p, true ); p += 4;
        const expNrm = expNrmCount > 0 ? new Int8Array( buffer, offset + p, expNrmCount * 3 ) : null;
        p += expNrmCount * 3;

        tmplNrm = new Int8Array( tmplCount * 3 );
        let enIdx = 0;
        for ( let t = 0; t < tmplCount; t ++ ) {
            const no = t * 3;
            if ( ( tFlags[ t ] & 0x01 ) !== 0 ) {
                tmplNrm[ no ]     = expNrm[ enIdx * 3 ];
                tmplNrm[ no + 1 ] = expNrm[ enIdx * 3 + 1 ];
                tmplNrm[ no + 2 ] = expNrm[ enIdx * 3 + 2 ];
                enIdx ++;
            } else {
                const po = t * 12;
                const ax = tmplPos[ po + 3 ] - tmplPos[ po ];
                const ay = tmplPos[ po + 4 ] - tmplPos[ po + 1 ];
                const az = tmplPos[ po + 5 ] - tmplPos[ po + 2 ];
                const bx = tmplPos[ po + 6 ] - tmplPos[ po ];
                const by = tmplPos[ po + 7 ] - tmplPos[ po + 1 ];
                const bz = tmplPos[ po + 8 ] - tmplPos[ po + 2 ];
                let nx = ay * bz - az * by;
                let ny = az * bx - ax * bz;
                let nz = ax * by - ay * bx;
                const len = Math.hypot( nx, ny, nz );
                if ( len > 1e-12 ) { nx /= len; ny /= len; nz /= len; }
                let qx = Math.trunc( nx * 128 - 0.5 );
                let qy = Math.trunc( ny * 128 - 0.5 );
                let qz = Math.trunc( nz * 128 - 0.5 );
                tmplNrm[ no ]     = qx < -128 ? -128 : ( qx > 127 ? 127 : qx );
                tmplNrm[ no + 1 ] = qy < -128 ? -128 : ( qy > 127 ? 127 : qy );
                tmplNrm[ no + 2 ] = qz < -128 ? -128 : ( qz > 127 ? 127 : qz );
            }
        }
    }

    // --- sig_dict ---
    const sigDictLen = dv.getUint32( p, true ); p += 4;
    const sigDictEnd = p + sigDictLen;
    const sigs = new Array( sigCount );
    for ( let s = 0; s < sigCount; s ++ ) {
        const hdr = u8[ p ++ ];
        let caLen = hdr & 0x0F;
        if ( caLen === 15 ) caLen = readUVarint();
        const hasEsc = ( hdr & 0x10 ) !== 0;
        const isOcc = ( hdr & 0x20 ) !== 0;
        const escLen = hasEsc ? readUVarint() : 0;

        const caDF = caLen > 0 ? new Uint8Array( caLen ) : null;
        const caMatT = caLen > 0 ? new Int32Array( caLen ) : null;
        for ( let i = 0; i < caLen; i ++ ) {
            caDF[ i ] = u8[ p ++ ];
            caMatT[ i ] = readUVarint();
        }
        const escTidT = escLen > 0 ? new Int32Array( escLen ) : null;
        for ( let i = 0; i < escLen; i ++ ) {
            escTidT[ i ] = readUVarint();
        }
        sigs[ s ] = { occluder: isOcc, caLen, escLen, caDF, caMatT, escTidT };
    }
    p = sigDictEnd;

    // --- Voxel streams ---
    const colCoordsLen = dv.getUint32( p, true ); p += 4;
    const colCoordsStart = p; p += colCoordsLen;
    const sigIdsLen = dv.getUint32( p, true ); p += 4;
    const sigIdsStart = p; p += sigIdsLen;
    const lightArr = u8.subarray( p, p + totalQuads ); p += totalQuads;
    const tintLen = dv.getUint32( p, true ); p += 4;
    const tintArr = u8.subarray( p, p + tintLen ); p += tintLen;

    let caAoArr = null, escAoArr = null;
    if ( ! clientAO ) {
        const caAoLen = dv.getUint32( p, true ); p += 4;
        caAoArr = u8.subarray( p, p + caAoLen ); p += caAoLen;
        const escAoLen = dv.getUint32( p, true ); p += 4;
        escAoArr = u8.subarray( p, p + escAoLen * 4 ); p += escAoLen * 4;
    }

    // --- Pass 1: Counting-sort tally per materialIndex + build flat voxel occluder set ---
    let occTable = null;
    let occMask = 0;
    function occPack( bx, by, bz ) {
        const rx = bx + 128;
        const rz = bz + 128;
        const ry = by + 2048;
        if ( ( rx | rz ) < 0 || rx >= 512 || rz >= 512 || ry < 0 || ry >= 4096 ) return -1;
        return rx | ( rz << 9 ) | ( ry << 18 );
    }
    function occAdd( bx, by, bz ) {
        const key = occPack( bx, by, bz );
        if ( key < 0 ) return;
        let slot = ( Math.imul( key, 0x9E3779B1 ) >>> 0 ) & occMask;
        while ( true ) {
            const cur = occTable[ slot ];
            if ( cur === key ) return;
            if ( cur === -1 ) { occTable[ slot ] = key; return; }
            slot = ( slot + 1 ) & occMask;
        }
    }
    function occHas( bx, by, bz ) {
        const key = occPack( bx, by, bz );
        if ( key < 0 ) return 0;
        let slot = ( Math.imul( key, 0x9E3779B1 ) >>> 0 ) & occMask;
        while ( true ) {
            const cur = occTable[ slot ];
            if ( cur === key ) return 1;
            if ( cur === -1 ) return 0;
            slot = ( slot + 1 ) & occMask;
        }
    }

    if ( clientAO && voxelCount > 0 ) {
        let cap = 1024;
        const target = Math.max( 1024, Math.min( voxelCount * 2, 1 << 20 ) );
        while ( cap < target ) cap <<= 1;
        occTable = new Int32Array( cap );
        occTable.fill( -1 );
        occMask = cap - 1;
    }

    const matCounts = new Map();
    const sigIds = new Int32Array( voxelCount );
    let sp = sigIdsStart;
    let cp = colCoordsStart;
    let bz = 0, bx = 0, by = 0;

    function readSVarintAtC() {
        let z = 0, shift = 0;
        while ( true ) {
            const b = u8[ cp ++ ];
            z |= ( b & 0x7F ) << shift;
            if ( ( b & 0x80 ) === 0 ) break;
            shift += 7;
        }
        return ( z >>> 1 ) ^ -( z & 1 );
    }
    function readUVarintAtS() {
        let v = 0, shift = 0;
        while ( true ) {
            const b = u8[ sp ++ ];
            v |= ( b & 0x7F ) << shift;
            if ( ( b & 0x80 ) === 0 ) return v >>> 0;
            shift += 7;
        }
    }

    for ( let vi = 0; vi < voxelCount; vi ++ ) {
        const sid = readUVarintAtS();
        sigIds[ vi ] = sid;
        const sig = sigs[ sid ];

        bz += readSVarintAtC();
        bx += readSVarintAtC();
        by += readSVarintAtC();
        if ( clientAO && sig.occluder ) occAdd( bx, by, bz );

        for ( let i = 0; i < sig.caLen; i ++ ) {
            const mat = sig.caMatT[ i ] >>> 1;
            matCounts.set( mat, ( matCounts.get( mat ) || 0 ) + 1 );
        }
        for ( let i = 0; i < sig.escLen; i ++ ) {
            const tid = sig.escTidT[ i ] >>> 1;
            const mat = tMat[ tid ];
            matCounts.set( mat, ( matCounts.get( mat ) || 0 ) + 1 );
        }
    }

    const sortedMats = Array.from( matCounts.keys() ).sort( ( a, b ) => a - b );
    const matCursor = new Map();
    const groups = new Array( sortedMats.length );
    let prefixQ = 0;
    for ( let i = 0; i < sortedMats.length; i ++ ) {
        const mat = sortedMats[ i ];
        const cnt = matCounts.get( mat );
        matCursor.set( mat, prefixQ );
        groups[ i ] = { materialIndex: mat, start: prefixQ * 6, count: cnt * 6 };
        prefixQ += cnt;
    }

    // --- Pass 2: Scatter voxels directly into contiguous materialIndex slots ---
    const vertCount = totalQuads * 4;
    const posOut = new Float32Array( vertCount * 3 );
    const nrmOut = new Int8Array( vertCount * 3 );
    const colOut = new Uint8Array( vertCount * 3 );
    const uvOut  = new Float32Array( vertCount * 2 );
    const aoOut  = new Uint8Array( vertCount );
    const blOut  = new Int8Array( vertCount );
    const slOut  = new Int8Array( vertCount );

    cp = colCoordsStart;
    bz = 0; bx = 0; by = 0;
    let li = 0, tp = 0, cai = 0, eai = 0;
    const nbr = [ 0, 0, 0 ];
    const s1 = [ 0, 0, 0 ];
    const s2 = [ 0, 0, 0 ];
    const cc = [ 0, 0, 0 ];

    for ( let vi = 0; vi < voxelCount; vi ++ ) {
        bz += readSVarintAtC();
        bx += readSVarintAtC();
        by += readSVarintAtC();
        const sig = sigs[ sigIds[ vi ] ];

        // Class A faces
        for ( let i = 0; i < sig.caLen; i ++ ) {
            const df = sig.caDF[ i ];
            const matT = sig.caMatT[ i ];
            const dir = df & 0x07;
            let uvId = ( df >> 3 ) & 0x07;
            let diagFlip = ( df >> 6 ) & 0x01;
            const hasRandYRot4 = ( df & 0x80 ) !== 0;
            const hasTint = ( matT & 1 ) !== 0;
            const mat = matT >>> 1;

            if ( hasRandYRot4 && applyOffsets && ( dir === 2 || dir === 3 ) ) {
                const rot = variantYRotStep( anchorX + bx, by, anchorZ + bz );
                const uvRot = ( dir === 2 ) ? ( ( uvId + rot ) & 3 ) : ( ( uvId - rot ) & 3 );
                uvId = ( uvId & 4 ) | uvRot;
            }

            const lightB = lightArr[ li ++ ];
            const cidx = hasTint ? tintArr[ tp ++ ] : 0;
            const r = palR[ cidx ], gg = palG[ cidx ], b = palB[ cidx ];
            const sl = compactLC ? V4_LIGHT_LUT[ ( lightB >> 4 ) & 0x07 ] : ( ( lightB >> 4 ) & 0x0F );
            const bl = compactLC ? V4_LIGHT_LUT[ lightB & 0x07 ] : ( lightB & 0x0F );
            const aoB = clientAO ? 0 : caAoArr[ cai ++ ];

            const axes = V3_AXIS_MAP[ dir ];
            const ac = axes[ 0 ], au = axes[ 1 ], av = axes[ 2 ];
            const nrm = V3_DIR_NORMALS[ dir ];
            const baseCorners = V3_DIR_CORNERS[ dir ];
            const uvm = V3_UV_MAPS_8[ uvId ];
            const posShift = ( dir & 1 ) === 0 ? 1 : 0;
            const plane = ( ac === 0 ? bx : ( ac === 1 ? by : bz ) ) + posShift;
            const uu = ( au === 0 ? bx : ( au === 1 ? by : bz ) );
            const vv = ( av === 0 ? bx : ( av === 1 ? by : bz ) );

            let ao0 = 255, ao1 = 255, ao2 = 255, ao3 = 255;
            if ( clientAO ) {
                const nShift = ( dir & 1 ) === 0 ? 0 : -1;
                nbr[ ac ] = plane + nShift;
                nbr[ au ] = uu;
                nbr[ av ] = vv;
                for ( let cIdx = 0; cIdx < 4; cIdx ++ ) {
                    const corner = baseCorners[ cIdx ];
                    const su = corner[ 0 ] === 1 ? 1 : -1;
                    const sv = corner[ 1 ] === 1 ? 1 : -1;
                    s1[ ac ] = nbr[ ac ]; s1[ au ] = nbr[ au ] + su; s1[ av ] = nbr[ av ];
                    s2[ ac ] = nbr[ ac ]; s2[ au ] = nbr[ au ];      s2[ av ] = nbr[ av ] + sv;
                    cc[ ac ] = nbr[ ac ]; cc[ au ] = nbr[ au ] + su; cc[ av ] = nbr[ av ] + sv;
                    let occ = occHas( s1[ 0 ], s1[ 1 ], s1[ 2 ] )
                            + occHas( s2[ 0 ], s2[ 1 ], s2[ 2 ] )
                            + occHas( cc[ 0 ], cc[ 1 ], cc[ 2 ] );
                    if ( occ > 3 ) occ = 3;
                    const avVal = V3_AO_LEVELS[ 3 - occ ];
                    if ( cIdx === 0 ) ao0 = avVal;
                    else if ( cIdx === 1 ) ao1 = avVal;
                    else if ( cIdx === 2 ) ao2 = avVal;
                    else ao3 = avVal;
                }
                diagFlip = ( ao0 + ao2 < ao1 + ao3 ) ? 1 : 0;
            }

            const dstQ = matCursor.get( mat );
            matCursor.set( mat, dstQ + 1 );
            const baseV = dstQ * 4;
            for ( let m = 0; m < 4; m ++ ) {
                const vOut = baseV + m;
                const sIdx = ( m + diagFlip ) & 3;
                const corner = baseCorners[ sIdx ];
                const po = vOut * 3;
                posOut[ po + ac ] = plane;
                posOut[ po + au ] = uu + corner[ 0 ];
                posOut[ po + av ] = vv + corner[ 1 ];
                nrmOut[ po ]     = nrm[ 0 ];
                nrmOut[ po + 1 ] = nrm[ 1 ];
                nrmOut[ po + 2 ] = nrm[ 2 ];
                colOut[ po ]     = r;
                colOut[ po + 1 ] = gg;
                colOut[ po + 2 ] = b;
                const uo = vOut * 2;
                const uvIdx = clientAO ? sIdx : m;
                uvOut[ uo ]     = uvm[ uvIdx ][ 0 ];
                uvOut[ uo + 1 ] = uvm[ uvIdx ][ 1 ];
                aoOut[ vOut ] = clientAO
                    ? ( sIdx === 0 ? ao0 : sIdx === 1 ? ao1 : sIdx === 2 ? ao2 : ao3 )
                    : V3_AO_LEVELS[ ( aoB >> ( m * 2 ) ) & 0x03 ];
                blOut[ vOut ] = bl;
                slOut[ vOut ] = sl;
            }
        }

        // Escape instances
        for ( let i = 0; i < sig.escLen; i ++ ) {
            const tidT = sig.escTidT[ i ];
            const hasTint = ( tidT & 1 ) !== 0;
            const tid = tidT >>> 1;
            const mat = tMat[ tid ];
            const isRandOff = ( tFlags[ tid ] & 0x04 ) !== 0;
            const lightB = lightArr[ li ++ ];
            const cidx = hasTint ? tintArr[ tp ++ ] : 0;
            const cr = palR[ cidx ], cg = palG[ cidx ], cb = palB[ cidx ];
            let slv = compactLC ? V4_LIGHT_LUT[ ( lightB >> 4 ) & 0x07 ] : ( ( lightB >> 4 ) & 0x0F );
            const blv = compactLC ? V4_LIGHT_LUT[ lightB & 0x07 ] : ( lightB & 0x0F );
            const ao0 = clientAO ? 0 : eai * 4;
            if ( ! clientAO ) eai ++;

            const tp0 = tid * 12;
            const tu0 = tid * 8;
            const nx = tmplNrm[ tid * 3 ], ny = tmplNrm[ tid * 3 + 1 ], nz = tmplNrm[ tid * 3 + 2 ];

            let offX = 0, offZ = 0;
            if ( isRandOff ) {
                if ( applyOffsets ) {
                    const cx = ( tmplPos[ tp0 ] + tmplPos[ tp0 + 3 ] + tmplPos[ tp0 + 6 ] + tmplPos[ tp0 + 9 ] ) * 0.25 + bx;
                    const cz = ( tmplPos[ tp0 + 2 ] + tmplPos[ tp0 + 5 ] + tmplPos[ tp0 + 8 ] + tmplPos[ tp0 + 11 ] ) * 0.25 + bz;
                    const wbx = Math.floor( cx + anchorX );
                    const wbz = Math.floor( cz + anchorZ );
                    offX = ( hashToFloat32( wbx, wbz, 123984 ) - 0.5 ) * 0.75;
                    offZ = ( hashToFloat32( wbx, wbz, 345542 ) - 0.5 ) * 0.75;
                } else {
                    slv |= 0x10;
                }
            }

            const dstQ = matCursor.get( mat );
            matCursor.set( mat, dstQ + 1 );
            const baseV = dstQ * 4;
            for ( let v = 0; v < 4; v ++ ) {
                const vOut = baseV + v;
                const po = vOut * 3;
                posOut[ po ]     = tmplPos[ tp0 + v * 3 ]     + bx + offX;
                posOut[ po + 1 ] = tmplPos[ tp0 + v * 3 + 1 ] + by;
                posOut[ po + 2 ] = tmplPos[ tp0 + v * 3 + 2 ] + bz + offZ;
                nrmOut[ po ]     = nx;
                nrmOut[ po + 1 ] = ny;
                nrmOut[ po + 2 ] = nz;
                colOut[ po ]     = cr;
                colOut[ po + 1 ] = cg;
                colOut[ po + 2 ] = cb;
                const uo = vOut * 2;
                uvOut[ uo ]     = tmplUv[ tu0 + v * 2 ];
                uvOut[ uo + 1 ] = tmplUv[ tu0 + v * 2 + 1 ];
                aoOut[ vOut ] = clientAO ? 255 : escAoArr[ ao0 + v ];
                blOut[ vOut ] = blv;
                slOut[ vOut ] = slv;
            }
        }
    }

    return { totalQuads, vertCount, posOut, nrmOut, colOut, uvOut, aoOut, blOut, slOut, groups, offsetsApplied: applyOffsets };
}
