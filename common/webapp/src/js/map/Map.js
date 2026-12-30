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
	ClampToEdgeWrapping,
	Color,
	FrontSide,
	NearestFilter,
	NearestMipMapLinearFilter,
	Raycaster,
	ShaderMaterial,
	Texture,
	Vector3
} from "three";
import {RevalidatingFileLoader} from "../util/RevalidatingFileLoader";
import {alert, dispatchEvent, getPixel, hashTile, stringToImage, vecArrToObj} from "../util/Utils";
import {TileManager} from "./TileManager";
import {TileLoader} from "./TileLoader";
import {LowresTileLoader} from "./LowresTileLoader";
import {reactive} from "vue";
import {TextureAnimation} from "@/js/map/TextureAnimation";

export class Map {

	/**
	 * @param id {string}
	 * @param mapDataRoot {string}
	 * @param liveDataRoot {string}
	 * @param loadBlocker {function: Promise<void>}
	 * @param events {EventTarget}
	 * @param clientDecompression {boolean}
	 */
	constructor(id, mapDataRoot, liveDataRoot, loadBlocker, events = null, clientDecompression) {
		Object.defineProperty( this, 'isMap', { value: true } );

		this.loadBlocker = loadBlocker;
		this.events = events;

		this.data = reactive({
			id: id,
			sorting: 1000000,
			mapDataRoot: mapDataRoot,
			liveDataRoot: liveDataRoot,
			settingsUrl: mapDataRoot + "/settings.json",
			texturesUrl: mapDataRoot + (clientDecompression ? "/textures.json.gz" : "/textures.json"),
			name: id,
			startPos: {x: 0, z: 0},
			skyColor: new Color(),
			voidColor: new Color(0, 0, 0),
			ambientLight: 0,
			skyLight: 1,
			hires: {
				tileSize: {x: 32, z: 32},
				scale: {x: 1, z: 1},
				translate: {x: 2, z: 2}
			},
			lowres: {
				tileSize: {x: 32, z: 32},
				lodFactor: 5,
				lodCount: 3,
				format: "png"
			},
			perspectiveView: false,
			flatView: false,
			freeFlightView: false,
			views: ["perspective", "flat", "free"],
			clientDecompression: clientDecompression
		});

		this.raycaster = new Raycaster();

		/** @type {ShaderMaterial[]} */
		this.hiresMaterial = null;
		/** @type {ShaderMaterial} */
		this.lowresMaterial = null;
		/** @type {Texture[]} */
		this.loadedTextures = [];

		/** @type {TextureAnimation[]} */
		this.animations = [];

		/** @type {TileManager} */
		this.hiresTileManager = null;
		/** @type {TileManager[]} */
		this.lowresTileManager = null;

		this.hiresLoaded = false;
		this.hiresLoadingPromise = null;
		this._pendingHiresArea = null;
		this._hiresParams = null;
		this._unloadGeneration = 0;
	}

	/**
	 * Loads settings and lowres tile managers immediately; defers textures.json until hires (<1000) is entered.
	 * @param hiresVertexShader {string}
	 * @param hiresFragmentShader {string}
	 * @param lowresVertexShader {string}
	 * @param lowresFragmentShader {string}
	 * @param uniforms {object}
	 * @param revalidatedUrls {Set<string> | undefined}
	 * @returns {Promise<void>}
	 */
	load(hiresVertexShader, hiresFragmentShader, lowresVertexShader, lowresFragmentShader, uniforms, revalidatedUrls) {
		this.unload();

		this._hiresParams = { hiresVertexShader, hiresFragmentShader, uniforms, revalidatedUrls };
		this.lowresMaterial = this.createLowresMaterial(lowresVertexShader, lowresFragmentShader, uniforms);

		return this.loadSettings(revalidatedUrls)
			.then(() => {
				this.hiresMaterial = [];
				this.hiresTileManager = new TileManager(new TileLoader(
					`${this.data.mapDataRoot}/tiles/0/`,
					this.hiresMaterial,
					this.data.hires,
					this.loadBlocker,
					revalidatedUrls,
					this.data.clientDecompression
				), this.onTileLoad("hires"), this.onTileUnload("hires"), this.events);

				this.lowresTileManager = [];
				for (let i = 0; i < this.data.lowres.lodCount; i++) {
					this.lowresTileManager[i] = new TileManager(new LowresTileLoader(
						`${this.data.mapDataRoot}/tiles/`,
						this.data.lowres,
						i + 1,
						lowresVertexShader,
						lowresFragmentShader,
						uniforms,
						async () => {},
						revalidatedUrls
					), this.onTileLoad("lowres"), this.onTileUnload("lowres"), this.events);
				}

				alert(this.events, `Map '${this.data.id}' is loaded.`, "fine");
			});
	}

	/**
	 * Lazily downloads and decodes textures.json on first entry into 3D hires view distance.
	 * @returns {Promise<boolean>}
	 */
	ensureHiresLoaded() {
		if (this.hiresLoaded) return Promise.resolve(true);
		if (this.hiresLoadingPromise) return this.hiresLoadingPromise;
		if (!this._hiresParams || !this.hiresTileManager) return Promise.resolve(false);

		const gen = this._unloadGeneration;
		const { hiresVertexShader, hiresFragmentShader, uniforms } = this._hiresParams;
		const revalidatedUrls = this.hiresTileManager.tileLoader.revalidatedUrls;

		this.hiresLoadingPromise = this.loadTexturesFile(revalidatedUrls)
			.then(textures => {
				if (gen !== this._unloadGeneration || !this.hiresTileManager) return false;
				if (textures === null) throw new Error("Failed to parse textures.json!");

				this.hiresMaterial = this.createHiresMaterial(hiresVertexShader, hiresFragmentShader, uniforms, textures);
				this.hiresTileManager.tileLoader.material = this.hiresMaterial;
				this.hiresLoaded = true;

				dispatchEvent(this.events, "bluemapHiresTexturesLoaded", {
					map: this,
					textures: this.loadedTextures
				});

				if (this._pendingHiresArea) {
					const p = this._pendingHiresArea;
					this._pendingHiresArea = null;
					this.hiresTileManager.loadAroundTile(p.x, p.z, p.vx, p.vz);
				}
				return true;
			})
			.catch(err => {
				this.hiresLoadingPromise = null;
				alert(this.events, `Failed to load 3D textures for '${this.data.id}': ${err}`, "warning");
				return false;
			});

		return this.hiresLoadingPromise;
	}

	/**
	 * Loads the settings of this map
	 * @returns {Promise<void>}
	 */
	loadSettings(revalidatedUrls) {
		return this.loadSettingsFile(revalidatedUrls)
			.then(worldSettings => {
				this.data.name = worldSettings.name ? worldSettings.name : this.data.name;

				this.data.sorting = Number.isInteger(worldSettings.sorting) ? worldSettings.sorting : this.data.sorting;

				this.data.startPos = {...this.data.startPos, ...vecArrToObj(worldSettings.startPos, true)};

				if (worldSettings.skyColor && worldSettings.skyColor.length >= 3) {
					this.data.skyColor.setRGB(
						worldSettings.skyColor[0],
						worldSettings.skyColor[1],
						worldSettings.skyColor[2]
					);
				}

				if (worldSettings.voidColor && worldSettings.voidColor.length >= 3) {
					this.data.voidColor.setRGB(
						worldSettings.voidColor[0],
						worldSettings.voidColor[1],
						worldSettings.voidColor[2]
					);
				}

				this.data.ambientLight = worldSettings.ambientLight ? worldSettings.ambientLight : this.data.ambientLight;
				this.data.skyLight = worldSettings.skyLight ? worldSettings.skyLight : this.data.skyLight;

				if (worldSettings.hires === undefined) worldSettings.hires = {};
				if (worldSettings.lowres === undefined) worldSettings.lowres = {};

				this.data.hires = {
					tileSize: {...this.data.hires.tileSize, ...vecArrToObj(worldSettings.hires.tileSize, true)},
					scale: {...this.data.hires.scale, ...vecArrToObj(worldSettings.hires.scale, true)},
					translate: {...this.data.hires.translate, ...vecArrToObj(worldSettings.hires.translate, true)},
					format: worldSettings.hires.format !== undefined ? worldSettings.hires.format : "prbm"
				};
				this.data.lowres = {
					tileSize: {...this.data.lowres.tileSize, ...vecArrToObj(worldSettings.lowres.tileSize, true)},
					lodFactor: worldSettings.lowres.lodFactor !== undefined ? worldSettings.lowres.lodFactor : this.data.lowres.lodFactor,
					lodCount: worldSettings.lowres.lodCount !== undefined ? worldSettings.lowres.lodCount : this.data.lowres.lodCount,
					format: worldSettings.lowres.format !== undefined ? worldSettings.lowres.format : this.data.lowres.format
				};

				this.data.perspectiveView = worldSettings.perspectiveView !== undefined ? worldSettings.perspectiveView : this.data.perspectiveView;
				this.data.flatView = worldSettings.flatView !== undefined ? worldSettings.flatView : this.data.flatView;
				this.data.freeFlightView = worldSettings.freeFlightView !== undefined ? worldSettings.freeFlightView : this.data.freeFlightView;

				this.data.views = [];
				if (this.data.perspectiveView) this.data.views.push("perspective");
				if (this.data.flatView) this.data.views.push("flat");
				if (this.data.freeFlightView) this.data.views.push("free");

				alert(this.events, `Settings for map '${this.data.id}' loaded.`, "fine");
			});
	}

	onTileLoad = layer => tile => {
		dispatchEvent(this.events, "bluemapMapTileLoaded", {
			tile: tile,
			layer: layer
		});
	}

	onTileUnload = layer => tile => {
		dispatchEvent(this.events, "bluemapMapTileUnloaded", {
			tile: tile,
			layer: layer
		});
	}

	/**
	 * @param x {number}
	 * @param z {number}
	 * @param hiresViewDistance {number}
	 * @param lowresViewDistance {number}
	 * @param cameraDistance {number}
	 */
	loadMapArea(x, z, hiresViewDistance, lowresViewDistance, cameraDistance = 1500) {
		if (!this.isLoaded) return;

		const highestLod = this.lowresTileManager.length - 1;
		const maxGridX = lowresViewDistance <= 0 ? 0 : Math.ceil(lowresViewDistance / this.data.lowres.tileSize.x);
		const maxGridZ = lowresViewDistance <= 0 ? 0 : Math.ceil(lowresViewDistance / this.data.lowres.tileSize.z);
		const worldRadius = Math.max(lowresViewDistance, cameraDistance * 1.5);

		for (let i = highestLod; i >= 0; i--) {
			const lod = i + 1;
			const scale = Math.pow(this.data.lowres.lodFactor, lod - 1);
			const cellX = this.data.lowres.tileSize.x * scale;
			const cellZ = this.data.lowres.tileSize.z * scale;
			const lowresX = Math.floor(x / cellX);
			const lowresZ = Math.floor(z / cellZ);
			const lodHidden = (i < highestLod) && (cameraDistance >= 1000 * Math.pow(this.data.lowres.lodFactor, i + 1));
			const lowresViewX = (lowresViewDistance <= 0 || lodHidden) ? 0 : Math.min(maxGridX, Math.ceil(worldRadius / cellX));
			const lowresViewZ = (lowresViewDistance <= 0 || lodHidden) ? 0 : Math.min(maxGridZ, Math.ceil(worldRadius / cellZ));
			this.lowresTileManager[i].loadAroundTile(lowresX, lowresZ, lowresViewX, lowresViewZ);
		}

		const hiresX = Math.floor((x - this.data.hires.translate.x) / this.data.hires.tileSize.x);
		const hiresZ = Math.floor((z - this.data.hires.translate.z) / this.data.hires.tileSize.z);
		const hiresViewX = hiresViewDistance <= 0 ? 0 : Math.ceil(hiresViewDistance / this.data.hires.tileSize.x);
		const hiresViewZ = hiresViewDistance <= 0 ? 0 : Math.ceil(hiresViewDistance / this.data.hires.tileSize.z);
		if (hiresViewX <= 0 || hiresViewZ <= 0) {
			this._pendingHiresArea = null;
			this.hiresTileManager.loadAroundTile(hiresX, hiresZ, 0, 0);
		} else if (this.hiresLoaded) {
			this.hiresTileManager.loadAroundTile(hiresX, hiresZ, hiresViewX, hiresViewZ);
		} else {
			this._pendingHiresArea = { x: hiresX, z: hiresZ, vx: hiresViewX, vz: hiresViewZ };
			this.ensureHiresLoaded();
		}
	}

    /**
     * Loads the settings.json file for this map
     * @returns {Promise<Object>}
     */
    loadSettingsFile(revalidatedUrls) {
        return new Promise((resolve, reject) => {
            alert(this.events, `Loading settings for map '${this.data.id}'...`, "fine");

            let loader = new RevalidatingFileLoader();
			loader.setRevalidatedUrls(revalidatedUrls);
            loader.setResponseType("json");
            loader.load(this.data.settingsUrl,
                resolve,
                () => {},
                () => reject(`Failed to load the settings.json for map: ${this.data.id}`)
            )
        });
    }

	/**
	 * Loads the textures.json file for this map
	 * @returns {Promise<Object>}
	 */
	loadTexturesFile(revalidatedUrls) {
		return new Promise((resolve, reject) => {
			alert(this.events, `Loading textures for map '${this.data.id}'...`, "fine");

			let loader = new RevalidatingFileLoader();
			loader.setRevalidatedUrls(revalidatedUrls);
			loader.setResponseType("json");
			loader.setClientDecompression(this.data.clientDecompression);
			loader.load(this.data.texturesUrl,
				resolve,
				() => {},
				() => reject(`Failed to load the textures.json for map: ${this.data.id}`)
			)
		});
	}

	/**
	 * Creates a hires Material with the given textures
	 * @param vertexShader {string}
	 * @param fragmentShader {string}
	 * @param uniforms {object}
	 * @param textures {{
	 *     resourcePath: string,
	 *     color: number[],
	 *     halfTransparent: boolean,
	 *     texture: string,
	 *     animation: any | undefined
	 * }[]} the textures-data
	 * @returns {ShaderMaterial[]} the hires Material (array because its a multi-material)
	 */
	createHiresMaterial(vertexShader, fragmentShader, uniforms, textures) {
		let materials = [];
		if (!Array.isArray(textures)) throw new Error("Invalid texture.json: 'textures' is not an array!")
		for (let i = 0; i < textures.length; i++) {
			let textureSettings = textures[i];

			let color = textureSettings.color;
			if (!Array.isArray(color) || color.length < 4){
				color = [0, 0, 0, 0];
			}

			let opaque = color[3] === 1;
			let transparent = !!textureSettings.halfTransparent;

			let texture = new Texture();
			texture.image = stringToImage(textureSettings.texture);

			texture.anisotropy = 1;
			texture.generateMipmaps = opaque || transparent;
			texture.magFilter = NearestFilter;
			texture.minFilter = texture.generateMipmaps ? NearestMipMapLinearFilter : NearestFilter;
			texture.wrapS = ClampToEdgeWrapping;
			texture.wrapT = ClampToEdgeWrapping;
			texture.flipY = false;
			texture.flatShading = true;

			let animationUniforms = {
				animationFrameHeight: { value: 1 },
				animationFrameIndex: { value: 0 },
				animationInterpolationFrameIndex: { value: 0 },
				animationInterpolation: { value: 0 }
			};

			let animation = null;
			if (textureSettings.animation) {
				animation = new TextureAnimation(animationUniforms, textureSettings.animation);
				this.animations.push(animation);
			}

			texture.image.addEventListener("load", () => {
				texture.needsUpdate = true
				if (animation) animation.init(texture.image.naturalWidth, texture.image.naturalHeight)
			});

			this.loadedTextures.push(texture);

			let material = new ShaderMaterial({
				uniforms: {
					...uniforms,
					textureImage: {
						type: 't',
						value: texture
					},
					...animationUniforms
				},
				vertexShader: vertexShader,
				fragmentShader: fragmentShader,
				transparent: transparent,
				depthWrite: true,
				depthTest: true,
				vertexColors: true,
				side: FrontSide,
				wireframe: false,
			});

			material.needsUpdate = true;
			materials[i] = material;
		}

		return materials;
	}

	/**
	 * Creates a lowres Material
	 * @param vertexShader {string}
	 * @param fragmentShader {string}
	 * @param uniforms {object}
	 * @returns {ShaderMaterial} the hires Material
	 */
	createLowresMaterial(vertexShader, fragmentShader, uniforms) {
		return new ShaderMaterial({
			uniforms: uniforms,
			vertexShader: vertexShader,
			fragmentShader: fragmentShader,
			transparent: false,
			depthWrite: true,
			depthTest: true,
			vertexColors: true,
			side: FrontSide,
			wireframe: false
		});
	}

	unload() {
		this._unloadGeneration = (this._unloadGeneration || 0) + 1;
		this.hiresLoaded = false;
		this.hiresLoadingPromise = null;
		this._pendingHiresArea = null;
		this._hiresParams = null;

		if (this.hiresTileManager) this.hiresTileManager.unload();
		this.hiresTileManager = null;

		if (this.lowresTileManager) {
			for (let i = 0; i < this.lowresTileManager.length; i++) {
				this.lowresTileManager[i].unload();
			}
			this.lowresTileManager = null;
		}

		if (this.hiresMaterial) this.hiresMaterial.forEach(material => material.dispose());
		this.hiresMaterial = null;

		if (this.lowresMaterial) this.lowresMaterial.dispose();
		this.lowresMaterial = null;

		this.loadedTextures.forEach(texture => texture.dispose());
		this.loadedTextures = [];

		this.animations = [];
	}

	/**
	 * Ray-traces and returns the terrain-height at a specific location, returns <code>false</code> if there is no map-tile loaded at that location
	 * @param x {number}
	 * @param z {number}
	 * @returns {boolean|number}
	 */
	terrainHeightAt(x, z) {
		if (!this.isLoaded) return false;

		const tsx = this.data.hires.tileSize.x | 0;
		const tsz = this.data.hires.tileSize.z | 0;
		const hTileX = Math.floor((x - this.data.hires.translate.x) / tsx);
		const hTileZ = Math.floor((z - this.data.hires.translate.z) / tsz);
		let hiresTileHash = hashTile(hTileX, hTileZ);
		let tile = this.hiresTileManager.tiles.get(hiresTileHash);

		if (tile?.model?.geometry) {
			const geom = tile.model.geometry;
			let hm = geom.userData?.heightMap;
			if (!hm) {
				// Lazy one-time heightMap build for upstream PRBM tiles (avoids brute-force Raycaster).
				const data = new Float32Array(tsx * tsz);
				data.fill(-Infinity);
				const posAttr = geom.attributes?.position;
				if (posAttr?.array) {
					const pos = posAttr.array;
					for (let i = 0; i + 8 < pos.length; i += 9) {
						const x0 = pos[i],     y0 = pos[i + 1], z0 = pos[i + 2];
						const x1 = pos[i + 3], y1 = pos[i + 4], z1 = pos[i + 5];
						const x2 = pos[i + 6], y2 = pos[i + 7], z2 = pos[i + 8];
						const maxY = Math.max(y0, y1, y2);
						const ix0 = Math.max(0, Math.floor(Math.min(x0, x1, x2)));
						const ix1 = Math.min(tsx - 1, Math.floor(Math.max(x0, x1, x2)));
						const iz0 = Math.max(0, Math.floor(Math.min(z0, z1, z2)));
						const iz1 = Math.min(tsz - 1, Math.floor(Math.max(z0, z1, z2)));
						for (let hz = iz0; hz <= iz1; hz++) {
							const row = hz * tsx;
							for (let hx = ix0; hx <= ix1; hx++) {
								if (maxY > data[row + hx]) data[row + hx] = maxY;
							}
						}
					}
				}
				hm = { data, width: tsx, height: tsz };
				geom.userData = geom.userData || {};
				geom.userData.heightMap = hm;
			}
			const lx = Math.floor(x - this.data.hires.translate.x - hTileX * tsx);
			const lz = Math.floor(z - this.data.hires.translate.z - hTileZ * tsz);
			if (lx >= 0 && lx < hm.width && lz >= 0 && lz < hm.height) {
				const h = hm.data[lz * hm.width + lx];
				if (Number.isFinite(h)) return h;
			}
		}

		for (let i = 0; i < this.lowresTileManager.length; i++) {
			const lod = i + 1;
			const scale = Math.pow(this.data.lowres.lodFactor, lod - 1);
			const scaledTileSize = {
				x: this.data.lowres.tileSize.x * scale,
				z: this.data.lowres.tileSize.z * scale
			};
			const tileX = Math.floor(x / scaledTileSize.x);
			const tileZ = Math.floor(z / scaledTileSize.z);
			let lowresTileHash = hashTile(tileX, tileZ);
			tile = this.lowresTileManager[i].tiles.get(lowresTileHash);

			if (!tile || !tile.model) continue;

			const texture = tile.model.material.uniforms?.textureImage?.value?.image;
			if (texture == null) continue;

			const lrW = this.data.lowres.tileSize.x + 1;
			const lrH = this.data.lowres.tileSize.z + 1;
			const px = Math.floor(x - tileX * scaledTileSize.x);
			const py = Math.floor(z - tileZ * scaledTileSize.z);
			if (px >= 0 && px < lrW && py >= 0 && py < lrH) {
				tile.model.userData = tile.model.userData || {};
				let cache = tile.model.userData.heightCache;
				if (!cache) {
					cache = new Int32Array(lrW * lrH);
					cache.fill(-32768);
					tile.model.userData.heightCache = cache;
				}
				const cIdx = py * lrW + px;
				const cached = cache[cIdx];
				if (cached !== -32768) return cached;

				const color = getPixel(texture, px, py + lrH);
				let heightUnsigned = color[1] * 256.0 + color[2];
				const h = heightUnsigned >= 32768.0 ? -(65535.0 - heightUnsigned) : heightUnsigned;
				cache[cIdx] = h | 0;
				return h;
			}

			const color = getPixel(texture, x - tileX * scaledTileSize.x, z - tileZ * scaledTileSize.z + lrH);
			let heightUnsigned = color[1] * 256.0 + color[2];
			if (heightUnsigned >= 32768.0) {
				return -(65535.0 - heightUnsigned);
			} else {
				return heightUnsigned;
			}
		}

		return false;
	}

	hasView(view) {
		return this.data.views.some(v => v === view)
	}

	dispose() {
		this.unload();
	}

	/**
	 * @returns {boolean}
	 */
	get isLoaded() {
		return !!(this.hiresMaterial && this.lowresMaterial);
	}

}
