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
        if ( version === 3 || version === 4 ) {
            return decodePrbmV34( arrayBuffer, startOffset, version, anchorX, anchorZ );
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

function decodePrbmV34( buffer, offset, version, anchorX, anchorZ ) {
    const arrays = decodePrbmV34Arrays( buffer, offset, version, anchorX, anchorZ );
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

export function decodePrbmV34Arrays( buffer, offset, version, anchorX, anchorZ ) {
    const V3_AXIS_MAP = [[0,2,1],[0,2,1],[1,0,2],[1,0,2],[2,0,1],[2,0,1]];
    const V3_DIR_NORMALS = [[127,0,0],[-127,0,0],[0,127,0],[0,-127,0],[0,0,127],[0,0,-127]];
    const V3_DIR_CORNERS = [
        [[0,0],[0,1],[1,1],[1,0]],[[0,0],[1,0],[1,1],[0,1]],
        [[0,0],[0,1],[1,1],[1,0]],[[0,0],[1,0],[1,1],[0,1]],
        [[0,0],[1,0],[1,1],[0,1]],[[0,0],[0,1],[1,1],[1,0]],
    ];
    const V3_UV_MAPS_8 = [
        [[0,0],[0,1],[1,1],[1,0]],[[0,1],[1,1],[1,0],[0,0]],
        [[1,1],[1,0],[0,0],[0,1]],[[1,0],[0,0],[0,1],[1,1]],
        [[0,0],[1,0],[1,1],[0,1]],[[1,0],[1,1],[0,1],[0,0]],
        [[1,1],[0,1],[0,0],[1,0]],[[0,1],[0,0],[1,0],[1,1]],
    ];
    const V3_AO_LEVELS = [63,127,191,255];
    function hashToFloat32( bx, bz, seed ) {
        const h = ( Math.imul( bx | 0, 73428767 ) ^ Math.imul( bz | 0, 4382893 ) ^ Math.imul( seed | 0, 457 ) ) | 0;
        return ( Math.imul( h, ( h + 456149 ) | 0 ) & 0x00ffffff ) / 16777216.0;
    }
    const applyOffsets = ( anchorX !== undefined && anchorZ !== undefined );
    const u8 = new Uint8Array( buffer, offset );
    const dv = new DataView( buffer, offset );
    let p = 0;
    p ++; // version (3 or 4)
    p ++; // HEADER_BITS
    p += 3; // totalVerts (derived below as totalQuads * 4)
    p += 3; // indicesNumber (0)
    const caGroupCount = dv.getUint32( p, true ); p += 4;
    const caCount = dv.getUint32( p, true ); p += 4;

    // Color palette
    const palCount = dv.getUint16( p, true ); p += 2;
    const palR = new Uint8Array( palCount );
    const palG = new Uint8Array( palCount );
    const palB = new Uint8Array( palCount );
    palR[ 0 ] = 255; palG[ 0 ] = 255; palB[ 0 ] = 255;
    for ( let i = 1; i < palCount; i ++ ) {
        palR[ i ] = u8[ p ++ ];
        palG[ i ] = u8[ p ++ ];
        palB[ i ] = u8[ p ++ ];
    }

    // Class A group headers
    const caGroups = new Array( caGroupCount );
    for ( let i = 0; i < caGroupCount; i ++ ) {
        const dir = u8[ p ++ ];
        const mat = dv.getInt32( p, true ); p += 4;
        const count = dv.getUint32( p, true ); p += 4;
        caGroups[ i ] = { dir, mat, count };
    }

    // Class A SoA streams
    const coordsLen = dv.getUint32( p, true ); p += 4;
    const coordsStart = p; p += coordsLen;
    const aoArr = u8.subarray( p, p + caCount ); p += caCount;
    const lightArr = u8.subarray( p, p + caCount ); p += caCount;
    const flagsArr = u8.subarray( p, p + caCount ); p += caCount;
    const tintLen = dv.getUint32( p, true ); p += 4;
    const tintArr = u8.subarray( p, p + tintLen ); p += tintLen;

    // Escape headers (v3: raw quads; v4: template instanced)
    let escCount = 0;
    let escGroupCount = 0;
    let escGroups = null;
    let tmplCount = 0;
    let tmplPos = null, tmplUv = null, tmplNrm = null, tmplMat = null;
    let instGroups = null, instCoordsStart = 0, instAo = null, instBl = null, instSl = null, instCol = null;

    if ( version === 3 ) {
        escCount = dv.getUint32( p, true ); p += 4;
        escGroupCount = dv.getUint32( p, true ); p += 4;
        escGroups = new Array( escGroupCount );
        for ( let i = 0; i < escGroupCount; i ++ ) {
            const mat = dv.getInt32( p, true ); p += 4;
            const count = dv.getUint32( p, true ); p += 4;
            escGroups[ i ] = { mat, count };
        }
    } else {
        tmplCount = dv.getUint32( p, true ); p += 4;
        escCount = dv.getUint32( p, true ); p += 4;
        if ( tmplCount > 0 ) {
            tmplPos = new Float32Array( buffer.slice( offset + p, offset + p + tmplCount * 48 ) ); p += tmplCount * 48;
            tmplUv  = new Float32Array( buffer.slice( offset + p, offset + p + tmplCount * 32 ) ); p += tmplCount * 32;
            tmplNrm = new Int8Array( buffer, offset + p, tmplCount * 3 ); p += tmplCount * 3;
            tmplMat = new Int32Array( buffer.slice( offset + p, offset + p + tmplCount * 4 ) ); p += tmplCount * 4;
            escGroupCount = dv.getUint32( p, true ); p += 4;
            instGroups = new Array( escGroupCount );
            for ( let i = 0; i < escGroupCount; i ++ ) {
                const tid = dv.getUint32( p, true ); p += 4;
                const count = dv.getUint32( p, true ); p += 4;
                instGroups[ i ] = { tid, count };
            }
            const instCoordsLen = dv.getUint32( p, true ); p += 4;
            instCoordsStart = p; p += instCoordsLen;
            instAo  = u8.subarray( p, p + escCount * 4 ); p += escCount * 4;
            instBl  = new Int8Array( buffer, offset + p, escCount ); p += escCount;
            instSl  = new Int8Array( buffer, offset + p, escCount ); p += escCount;
            instCol = u8.subarray( p, p + escCount * 3 ); p += escCount * 3;
        }
    }

    // Pass 1: Counting-sort tally per distinct materialIndex (ascending order matches ArrayTileModel.sort())
    const matCounts = new Map();
    for ( let g = 0; g < caGroupCount; g ++ ) {
        const { mat, count } = caGroups[ g ];
        if ( count > 0 ) matCounts.set( mat, ( matCounts.get( mat ) || 0 ) + count );
    }
    if ( escCount > 0 && version === 3 ) {
        for ( let g = 0; g < escGroupCount; g ++ ) {
            const { mat, count } = escGroups[ g ];
            if ( count > 0 ) matCounts.set( mat, ( matCounts.get( mat ) || 0 ) + count );
        }
    } else if ( escCount > 0 && version === 4 ) {
        for ( let g = 0; g < escGroupCount; g ++ ) {
            const { tid, count } = instGroups[ g ];
            if ( count > 0 ) {
                const mat = tmplMat[ tid ];
                matCounts.set( mat, ( matCounts.get( mat ) || 0 ) + count );
            }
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

    const totalQuads = caCount + escCount;
    const vertCount = totalQuads * 4;
    const posOut = new Float32Array( vertCount * 3 );
    const nrmOut = new Int8Array( vertCount * 3 );
    const colOut = new Uint8Array( vertCount * 3 );
    const uvOut  = new Float32Array( vertCount * 2 );
    const aoOut  = new Uint8Array( vertCount );
    const blOut  = new Int8Array( vertCount );
    const slOut  = new Int8Array( vertCount );

    let cp = coordsStart;
    let tp = 0;
    let caIdx = 0;

    function readSVarint() {
        let z = 0, shift = 0;
        while ( true ) {
            const b = u8[ cp ++ ];
            z |= ( b & 0x7F ) << shift;
            if ( ( b & 0x80 ) === 0 ) break;
            shift += 7;
        }
        return ( z >>> 1 ) ^ -( z & 1 );
    }

    // Pass 2a: Scatter Class A quads directly into their contiguous materialIndex slot
    for ( let g = 0; g < caGroupCount; g ++ ) {
        const { dir, mat, count } = caGroups[ g ];
        const axes = V3_AXIS_MAP[ dir ];
        const ac = axes[ 0 ], au = axes[ 1 ], av = axes[ 2 ];
        const nrm = V3_DIR_NORMALS[ dir ];
        const baseCorners = V3_DIR_CORNERS[ dir ];
        let dstQ = matCursor.get( mat );

        let plane = 0, vv = 0, uu = 0;
        for ( let k = 0; k < count; k ++ ) {
            plane += readSVarint();
            vv += readSVarint();
            uu += readSVarint();

            const aoB = aoArr[ caIdx ];
            const lightB = lightArr[ caIdx ];
            const flags = flagsArr[ caIdx ];
            caIdx ++;

            const uvId = flags & 0x07;
            const diagFlip = ( flags >> 3 ) & 0x01;
            const hasTint = ( flags >> 4 ) & 0x01;
            const cidx = hasTint ? tintArr[ tp ++ ] : 0;
            const r = palR[ cidx ], gg = palG[ cidx ], b = palB[ cidx ];
            const sl = ( lightB >> 4 ) & 0x0F;
            const bl = lightB & 0x0F;
            const uvm = V3_UV_MAPS_8[ uvId ];

            const baseV = dstQ * 4;
            for ( let m = 0; m < 4; m ++ ) {
                const vi = baseV + m;
                const corner = baseCorners[ ( m + diagFlip ) & 3 ];
                const po = vi * 3;
                posOut[ po + ac ] = plane;
                posOut[ po + au ] = uu + corner[ 0 ];
                posOut[ po + av ] = vv + corner[ 1 ];
                nrmOut[ po ]     = nrm[ 0 ];
                nrmOut[ po + 1 ] = nrm[ 1 ];
                nrmOut[ po + 2 ] = nrm[ 2 ];
                colOut[ po ]     = r;
                colOut[ po + 1 ] = gg;
                colOut[ po + 2 ] = b;
                const uo = vi * 2;
                uvOut[ uo ]     = uvm[ m ][ 0 ];
                uvOut[ uo + 1 ] = uvm[ m ][ 1 ];
                aoOut[ vi ] = V3_AO_LEVELS[ ( aoB >> ( m * 2 ) ) & 0x03 ];
                blOut[ vi ] = bl;
                slOut[ vi ] = sl;
            }
            dstQ ++;
        }
        matCursor.set( mat, dstQ );
    }

    // Pass 2b: Scatter Escape stream quads (v3 raw or v4 template instanced)
    if ( escCount > 0 && version === 3 ) {
        const ePos = new Float32Array( buffer.slice( offset + p, offset + p + escCount * 48 ) ); p += escCount * 48;
        const eNrm = new Int8Array( buffer, offset + p, escCount * 12 ); p += escCount * 12;
        const eCol = new Uint8Array( buffer, offset + p, escCount * 12 ); p += escCount * 12;
        const eUv  = new Float32Array( buffer.slice( offset + p, offset + p + escCount * 32 ) ); p += escCount * 32;
        const eAo  = new Uint8Array( buffer, offset + p, escCount * 4 ); p += escCount * 4;
        const eBl  = new Int8Array( buffer, offset + p, escCount * 4 ); p += escCount * 4;
        const eSl  = new Int8Array( buffer, offset + p, escCount * 4 ); p += escCount * 4;

        let srcQ = 0;
        for ( let g = 0; g < escGroupCount; g ++ ) {
            const { mat, count } = escGroups[ g ];
            const dstQ = matCursor.get( mat );
            const dstBaseV = dstQ * 4;
            const srcBaseV = srcQ * 4;
            posOut.set( ePos.subarray( srcBaseV * 3, ( srcBaseV + count * 4 ) * 3 ), dstBaseV * 3 );
            nrmOut.set( eNrm.subarray( srcBaseV * 3, ( srcBaseV + count * 4 ) * 3 ), dstBaseV * 3 );
            colOut.set( eCol.subarray( srcBaseV * 3, ( srcBaseV + count * 4 ) * 3 ), dstBaseV * 3 );
            uvOut.set(  eUv.subarray(  srcBaseV * 2, ( srcBaseV + count * 4 ) * 2 ), dstBaseV * 2 );
            aoOut.set(  eAo.subarray(  srcBaseV, srcBaseV + count * 4 ), dstBaseV );
            blOut.set(  eBl.subarray(  srcBaseV, srcBaseV + count * 4 ), dstBaseV );
            slOut.set(  eSl.subarray(  srcBaseV, srcBaseV + count * 4 ), dstBaseV );
            if ( applyOffsets ) {
                for ( let q = 0; q < count; q ++ ) {
                    const bv = dstBaseV + q * 4;
                    if ( ( slOut[ bv ] & 0x10 ) === 0 && ( slOut[ bv + 1 ] & 0x10 ) === 0 && ( slOut[ bv + 2 ] & 0x10 ) === 0 && ( slOut[ bv + 3 ] & 0x10 ) === 0 ) continue;
                    const p0 = bv * 3;
                    const cx = ( posOut[ p0 ] + posOut[ p0 + 3 ] + posOut[ p0 + 6 ] + posOut[ p0 + 9 ] ) * 0.25;
                    const cz = ( posOut[ p0 + 2 ] + posOut[ p0 + 5 ] + posOut[ p0 + 8 ] + posOut[ p0 + 11 ] ) * 0.25;
                    const bx = Math.floor( cx + anchorX );
                    const bz = Math.floor( cz + anchorZ );
                    const dx = ( hashToFloat32( bx, bz, 123984 ) - 0.5 ) * 0.75;
                    const dz = ( hashToFloat32( bx, bz, 345542 ) - 0.5 ) * 0.75;
                    for ( let v = 0; v < 4; v ++ ) {
                        slOut[ bv + v ] &= 0x0F;
                        posOut[ p0 + v * 3 ] += dx;
                        posOut[ p0 + v * 3 + 2 ] += dz;
                    }
                }
            }
            srcQ += count;
            matCursor.set( mat, dstQ + count );
        }
    } else if ( escCount > 0 && version === 4 ) {
        cp = instCoordsStart;
        let ii = 0;
        for ( let g = 0; g < escGroupCount; g ++ ) {
            const { tid, count } = instGroups[ g ];
            const mat = tmplMat[ tid ];
            const nx = tmplNrm[ tid * 3 ], ny = tmplNrm[ tid * 3 + 1 ], nz = tmplNrm[ tid * 3 + 2 ];
            const tp0 = tid * 12;
            const tu0 = tid * 8;
            let dstQ = matCursor.get( mat );

            let by = 0, bz = 0, bx = 0;
            for ( let k = 0; k < count; k ++ ) {
                by += readSVarint();
                bz += readSVarint();
                bx += readSVarint();
                const blv = instBl[ ii ];
                let slv = instSl[ ii ];
                const cr = instCol[ ii * 3 ], cg = instCol[ ii * 3 + 1 ], cb = instCol[ ii * 3 + 2 ];
                const ao0 = ii * 4;
                ii ++;

                let offX = 0, offZ = 0;
                if ( applyOffsets && ( slv & 0x10 ) !== 0 ) {
                    slv &= 0x0F;
                    const cx = ( tmplPos[ tp0 ] + tmplPos[ tp0 + 3 ] + tmplPos[ tp0 + 6 ] + tmplPos[ tp0 + 9 ] ) * 0.25 + bx;
                    const cz = ( tmplPos[ tp0 + 2 ] + tmplPos[ tp0 + 5 ] + tmplPos[ tp0 + 8 ] + tmplPos[ tp0 + 11 ] ) * 0.25 + bz;
                    const wbx = Math.floor( cx + anchorX );
                    const wbz = Math.floor( cz + anchorZ );
                    offX = ( hashToFloat32( wbx, wbz, 123984 ) - 0.5 ) * 0.75;
                    offZ = ( hashToFloat32( wbx, wbz, 345542 ) - 0.5 ) * 0.75;
                }

                const baseV = dstQ * 4;
                for ( let v = 0; v < 4; v ++ ) {
                    const vi = baseV + v;
                    const po = vi * 3;
                    posOut[ po ]     = tmplPos[ tp0 + v * 3 ]     + bx + offX;
                    posOut[ po + 1 ] = tmplPos[ tp0 + v * 3 + 1 ] + by;
                    posOut[ po + 2 ] = tmplPos[ tp0 + v * 3 + 2 ] + bz + offZ;
                    nrmOut[ po ]     = nx;
                    nrmOut[ po + 1 ] = ny;
                    nrmOut[ po + 2 ] = nz;
                    colOut[ po ]     = cr;
                    colOut[ po + 1 ] = cg;
                    colOut[ po + 2 ] = cb;
                    const uo = vi * 2;
                    uvOut[ uo ]     = tmplUv[ tu0 + v * 2 ];
                    uvOut[ uo + 1 ] = tmplUv[ tu0 + v * 2 + 1 ];
                    aoOut[ vi ] = instAo[ ao0 + v ];
                    blOut[ vi ] = blv;
                    slOut[ vi ] = slv;
                }
                dstQ ++;
            }
            matCursor.set( mat, dstQ );
        }
    }

    return { totalQuads, vertCount, posOut, nrmOut, colOut, uvOut, aoOut, blOut, slOut, groups, offsetsApplied: applyOffsets };
}
