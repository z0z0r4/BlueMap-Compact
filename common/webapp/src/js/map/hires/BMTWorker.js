import { decodeBmtArrays } from "./BMTDecode";

self.onmessage = ( event ) => {
    const { id, buffer, offset, anchorX, anchorZ, tileSizeX, tileSizeZ } = event.data;
    try {
        const arrays = decodeBmtArrays( buffer, offset, anchorX, anchorZ, tileSizeX, tileSizeZ );
        const transfer = [
            arrays.posOut.buffer,
            arrays.nrmOut.buffer,
            arrays.colOut.buffer,
            arrays.uvOut.buffer,
            arrays.aoOut.buffer,
            arrays.blOut.buffer,
            arrays.slOut.buffer,
            arrays.heightMap.buffer,
        ];
        self.postMessage( { id, ok: true, arrays }, transfer );
    } catch ( err ) {
        self.postMessage( { id, ok: false, error: err && err.message ? err.message : String( err ) } );
    }
};
